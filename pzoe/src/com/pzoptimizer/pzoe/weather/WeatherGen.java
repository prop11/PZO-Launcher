package com.pzoptimizer.pzoe.weather;

import com.pzoptimizer.PZOLogger;

import java.util.ArrayList;
import java.util.List;

/**
 * PZOE Living Weather: the weather generator that replaces vanilla's (sandbox PZOEWeather.Generator, needs Sim).
 *
 * The weather is a function of world age, the world's climate seed and the map position, so a reload, the server
 * and every MP client get the same weather without sending it, and the radio can forecast days ahead from the same
 * function. What it models, Kentucky-style:
 * - Lows on storm tracks (one per slot of a few days, more often with the sandbox rain setting up). Passing north of
 *   the map they bring the warm front (cirrus, thickening cloud, steady rain), the warm sector (mild, humid, S wind)
 *   and the cold front (a short squall, wind shift to NW, a sharp drop in temperature). Passing south of the map the
 *   map sits on the cold side: a long shield of rain or snow, sleet and freezing rain near the track, NE winds.
 * - Highs between lows: clear skies, light winds, cold nights; winter highs trap grey low cloud.
 * - Blocking spells: a summer heat dome or a winter cold snap that holds for days and pushes the lows away.
 * - Temperature: vanilla's seasonal mean (so the sandbox temperature setting still counts) plus the air mass, with a
 *   day/night range that cloud, wind and wet ground shrink. Dew point per air mass; fog where the air reaches it.
 * - Convection from heat and moisture: afternoon storms, the squall line, hail from the strongest cells.
 * - Local detail: each low's fronts sweep across the map along its motion (the rain line reaches the west of the map
 *   first) and storm cells and shower bands drift with the steering wind, so it can pour in one town and stay dry
 *   in the next. Every reader asks for the weather at its own square.
 *
 * Where it goes: the generator writes vanilla's base layer (ClimateFloat/ClimateBool internalValue, hooked at
 * calculate), so another mod's modded layer, Unseasonal Weather's override layer, the admin panel and the sandbox
 * climate cycle still apply on top, and MP clients get the result through vanilla's own climate packets. Vanilla's
 * own natural front is skipped while this runs; mods and admins can still start vanilla weather periods.
 *
 * No GL in here: this class loads on dedicated servers.
 */
public final class WeatherGen {
    static final int RAIN = 0, SNOW = 1, SLEET = 2, FREEZING = 3;
    static final String[] TYPES = {"rain", "snow", "sleet", "freezing"};
    static final String[] PHASES = {"high", "warmFrontAhead", "warmFront", "warmSector", "coldFront", "behindFront", "coldSide", "heatDome", "coldSnap"};

    /** One evaluation of the weather at a point and time. */
    static final class Wx {
        float temp, dew, rh, pressure;
        float rate, precip;
        int type;
        float high, mid, low, conv, cloud, dark;
        float windKph, windFrom, gust, steerX, steerY;
        float fog, cape, hail, thunder, nose;
        float anom, block;
        int phase;

        void copy(Wx o) {
            temp = o.temp; dew = o.dew; rh = o.rh; pressure = o.pressure; rate = o.rate; precip = o.precip; type = o.type;
            high = o.high; mid = o.mid; low = o.low; conv = o.conv; cloud = o.cloud; dark = o.dark;
            windKph = o.windKph; windFrom = o.windFrom; gust = o.gust; steerX = o.steerX; steerY = o.steerY;
            fog = o.fog; cape = o.cape; hail = o.hail; thunder = o.thunder; nose = o.nose; anom = o.anom; block = o.block; phase = o.phase;
        }

        boolean snow() {
            return type == SNOW;
        }
    }

    static final class Low {
        double t;
        float y0, depth, speed, heading, moist, occl, squall;
        boolean forced;
    }

    static final class Block {
        double start, dur;
        float sign, amp;
        boolean forced;
    }

    // World x runs east, y south. Fronts reach this point at the low's own times; elsewhere earlier or later.
    private static final double REF_X = 10000, REF_Y = 10000;

    // Seed and sandbox rain setting: SP/server read them, an MP client gets them with the server's state
    static volatile double seed = Double.NaN;
    static volatile int rainSetting = 3;
    // Server: the players' centre, eased; SP: the player
    static volatile double refX = REF_X, refY = REF_Y;
    // Dev menu: forced lows and spells (sent to clients, saved)
    static volatile List<Low> forcedLows = List.of();
    static volatile List<Block> forcedBlocks = List.of();
    // MP client: the server runs this generator
    static volatile boolean serverGen;

    // Calendar anchor, refreshed once a frame: day of year and vanilla's seasonal mean now
    private static double anchorHours = Double.NaN, anchorDoy;
    private static float anchorMean = 15f, anchorDawn = 6.5f;
    private static float snowCover;

    // The reference evaluation, once per frame
    private static final Wx REF = new Wx();
    private static double refAt = Double.NaN;
    private static boolean refValid;

    private WeatherGen() {}

    // ------------------------------------------------------------------ on / off

    /** Sandbox: the generator replaces vanilla's (needs Sim). */
    static boolean wanted() {
        return WeatherCore.sandboxBool("PZOEWeather.Generator", true);
    }

    private static volatile boolean onCache;
    private static long onCheckedMs;

    // All of ClimateFloat.calculate, ClimateBool.calculate and vanilla's natural front patched; otherwise never on
    static volatile boolean floatReady, boolReady, frontReady;

    static boolean ready() {
        return floatReady && boolReady && frontReady;
    }

    /** True where the generator drives the climate here: SP/server with Sim and Generator on, or a client of such a server. */
    public static boolean on() {
        if (zombie.network.GameClient.client) return serverGen && WeatherCore.serverEngine && WeatherCore.sim;
        if (!ready()) return false;
        long now = System.currentTimeMillis();
        if (now - onCheckedMs > 1000) {
            onCheckedMs = now;
            onCache = WeatherCore.sim && wanted();
        }
        return onCache && !Double.isNaN(seed);
    }

    // ------------------------------------------------------------------ vanilla hooks

    /** ClimateManager.updateValues reads disableWeatherGeneration through here: vanilla's natural front waits while the generator runs. */
    public static boolean disableNatural(boolean v) {
        return v || (!zombie.network.GameClient.client && on());
    }

    // Vanilla only works out internalValue once a game minute; on the frames between, calculate gets my own last
    // value back. The floats I scale (light, ambient, daylight, desaturation) keep vanilla's fresh value here, so the
    // scaling never compounds frame after frame.
    private static final float[] vanillaBase = new float[16], lastOut = new float[16];
    private static final boolean[] haveOut = new boolean[16];

    /** Entry of ClimateFloat.calculate: the base value (internalValue) for this float. */
    public static float base(int id, float v) {
        try {
            if (zombie.network.GameClient.client || !on() || id < 0 || id >= 16) {
                if (id >= 0 && id < 16) haveOut[id] = false;
                return v;
            }
            Wx w = ref();
            if (w == null) return v;
            if (!haveOut[id] || v != lastOut[id]) vanillaBase[id] = v;
            float b = vanillaBase[id];
            float out = switch (id) {
                case 0 -> Math.max(b * 0.7f, clamp(0.12f + 0.28f * w.dark + 0.25f * w.fog, 0f, 0.65f));
                case 1 -> b * (1f - 0.3f * w.dark);
                case 3 -> w.precip;
                case 4 -> w.temp;
                case 5 -> w.fog;
                case 6 -> clamp(w.windKph / 120f, 0f, 1f);
                case 7 -> WeatherLook.angleValue(vanillaDegrees(w.windFrom));
                case 8 -> w.cloud;
                case 9 -> b * (1f - 0.45f * w.dark);
                case 11 -> b * (1f - 0.5f * w.dark);
                case 12 -> w.rh;
                default -> v;
            };
            lastOut[id] = out;
            haveOut[id] = true;
            return out;
        } catch (Throwable t) {
            fail(t);
            return v;
        }
    }

    /** Entry of ClimateBool.calculate: the base snow flag. */
    public static boolean baseBool(int id, boolean v) {
        try {
            if (id != 0 || zombie.network.GameClient.client || !on()) return v;
            Wx w = ref();
            return w == null ? v : w.snow();
        } catch (Throwable t) {
            fail(t);
            return v;
        }
    }

    /** ClimateValues.getCloudyT: vanilla's overcast colour palette follows the generator's cloud. */
    public static float cloudyT(float v) {
        if (zombie.network.GameClient.client || !on()) return v;
        Wx w = ref();
        return w == null ? v : clamp(0.15f + 0.85f * Math.max(w.cloud, w.fog), 0f, 1f);
    }

    private static boolean failed;

    private static void fail(Throwable t) {
        if (!failed) {
            failed = true;
            PZOLogger.warn("[PZOE weather] generator failed, vanilla base values kept: " + t);
        }
    }

    // Compass "wind from" degrees to vanilla's wind angle degrees (its 0 is a wind from the SE, see windAngleStr)
    static float vanillaDegrees(float fromCompass) {
        return (float) (((fromCompass - 135.0) % 360.0 + 360.0) % 360.0);
    }

    static float compassFromVanilla(float vanillaDeg) {
        return (float) (((vanillaDeg + 135.0) % 360.0 + 360.0) % 360.0);
    }

    // ------------------------------------------------------------------ per climate tick (SP/server)

    private static double thunderUntil = -1;
    private static double lastLogHours = -1;

    /** Climate tick where the sim runs: seed, reference point, thunder clouds for storm cells near players. */
    static void climateTick(zombie.iso.weather.ClimateManager cm, double hours) {
        if (zombie.network.GameClient.client) return;
        double s = cm.getSimplexOffsetA();
        if (s != seed) seed = s;
        rainSetting = zombie.SandboxOptions.instance.getRainModifier();
        updateRef();
        if (!on()) return;
        Wx w = ref();
        if (w == null) return;
        // A storm cell overhead or close by brings vanilla's own thunder cloud (lightning, thunder, its own strikes)
        if (w.thunder > 0.3f && hours > thunderUntil && cm.getThunderStorm() != null
            && !WeatherAuthority.drives(WeatherAuthority.PRECIP)) {
            float str = clamp(0.35f + 0.65f * w.thunder, 0f, 1f);
            double dur = 0.5 + 0.6 * w.thunder;
            thunderUntil = hours + dur * 0.8;
            try {
                cm.getThunderStorm().startThunderCloud(str, vanillaDegrees(steerFrom(w)), 3500f + 4000f * str, str, 0.45f + 0.45f * str, dur, true, 0f);
            } catch (Throwable ignored) {
            }
        }
        if (hours - lastLogHours > 3.0 || hours < lastLogHours) {
            lastLogHours = hours;
            PZOLogger.info("[PZOE weather] generator " + stateText());
        }
    }

    private static float steerFrom(Wx w) {
        // steer is where cells move to; "from" is the opposite way
        return (float) ((Math.toDegrees(Math.atan2(-w.steerX, -w.steerY)) + 360.0) % 360.0);
    }

    // SP: the player; server: the players' centre, eased so a join far away doesn't jump the weather
    private static void updateRef() {
        double sx = 0, sy = 0;
        int n = 0;
        if (zombie.network.GameServer.server) {
            for (zombie.characters.IsoPlayer p : zombie.network.GameServer.getPlayers()) {
                if (p == null) continue;
                sx += p.getX();
                sy += p.getY();
                n++;
            }
        } else {
            zombie.characters.IsoPlayer p = zombie.characters.IsoPlayer.getInstance();
            if (p != null) {
                refX = p.getX();
                refY = p.getY();
                return;
            }
        }
        if (n == 0) return;
        double tx = sx / n, ty = sy / n;
        if (Math.hypot(tx - refX, ty - refY) > 6000) {
            refX += (tx - refX) * 0.05;
            refY += (ty - refY) * 0.05;
        } else {
            refX += (tx - refX) * 0.25;
            refY += (ty - refY) * 0.25;
        }
    }

    // ------------------------------------------------------------------ evaluations

    /** The weather at the reference point now, worked out once a frame (null before a world is loaded). */
    static Wx ref() {
        zombie.GameTime gt = zombie.GameTime.getInstance();
        if (gt == null || Double.isNaN(seed)) return null;
        double h = gt.getWorldAgeHours();
        if (h != refAt || !refValid) {
            refAt = h;
            anchor(gt);
            double x = refX, y = refY;
            if (!zombie.network.GameServer.server && !zombie.network.GameClient.client) {
                zombie.characters.IsoPlayer p = zombie.characters.IsoPlayer.getInstance();
                if (p != null) {
                    x = p.getX();
                    y = p.getY();
                }
            }
            eval(x, y, h, REF);
            refValid = true;
        }
        return REF;
    }

    /** The weather at a square now (any role; null before a world is loaded). */
    static Wx at(double x, double y, Wx out) {
        zombie.GameTime gt = zombie.GameTime.getInstance();
        if (gt == null || Double.isNaN(seed)) return null;
        double h = gt.getWorldAgeHours();
        anchor(gt);
        eval(x, y, h, out);
        return out;
    }

    // Re-read once a game minute: the calendar, vanilla's seasonal mean and dawn, the snow lying
    private static void anchor(zombie.GameTime gt) {
        double h = gt.getWorldAgeHours();
        if (!Double.isNaN(anchorHours) && h >= anchorHours && h - anchorHours < 1.0 / 60.0) return;
        anchorHours = h;
        try {
            java.time.LocalDate d = java.time.LocalDate.of(gt.getYear(), gt.getMonth() + 1, Math.max(1, gt.getDayPlusOne()));
            anchorDoy = d.getDayOfYear() + gt.getTimeOfDay() / 24.0;
        } catch (Throwable t) {
            anchorDoy = 180;
        }
        anchorTod = gt.getTimeOfDay();
        zombie.iso.weather.ClimateManager cm = zombie.iso.weather.ClimateManager.getInstance();
        if (cm != null && cm.getSeason() != null) {
            anchorMean = cm.getSeason().getDayMeanTemperature();
            anchorDawn = cm.getSeason().getDawn();
            snowCover = clamp(com.pzoptimizer.pzoe.GroundSnow.depthNow() * 3f + cm.getSnowFracNow(), 0f, 1f);
        }
    }

    private static double anchorTod = 12.0;

    // Day of year at a world hour, from the anchor
    private static double doyAt(double h) {
        return anchorDoy + (h - anchorHours) / 24.0;
    }

    // 1 in mid January, -1 in mid July
    private static double winterness(double doy) {
        return Math.cos(2.0 * Math.PI * (doy - 18.0) / 365.25);
    }

    private static double hodAt(double h) {
        return ((anchorTod + (h - anchorHours)) % 24.0 + 24.0) % 24.0;
    }

    // Hours between lows for the sandbox rain setting
    private static double spacing() {
        return switch (rainSetting) {
            case 1 -> 150.0;
            case 2 -> 112.0;
            case 4 -> 68.0;
            case 5 -> 54.0;
            default -> 84.0;
        };
    }

    private static final double BLOCK_SLOT = 16 * 24.0;

    // Storm cells and showers drift this far a game hour (squares), heading 70 degrees
    private static final double CELL_DRIFT = 1500.0;
    // Game hours for a storm cell, a shower and a rain band to grow and fade. Players said rain came and went too
    // fast: about one spell a day now, a couple of hours long, building over 20 game minutes (same rain in total)
    private static final double CELL_LIFE = 3.0, SHOWER_LIFE = 2.5, BAND_LIFE = 6.0;
    private static final double CELL_DRIFT_X = Math.sin(Math.toRadians(70)) * CELL_DRIFT;
    private static final double CELL_DRIFT_Y = Math.cos(Math.toRadians(70)) * CELL_DRIFT;

    private static Low lowFor(long k, double sp, Low out) {
        double t = (k + 0.5 + 0.38 * (2.0 * rnd(k, 1) - 1.0)) * sp;
        double w = winterness(doyAt(t));
        float cold = (float) (0.5 + 0.5 * w), warm = 1f - cold;
        float block = Math.abs(blockAt(t, null));
        out.t = t;
        out.depth = (float) ((5.0 + 23.0 * Math.pow(rnd(k, 2), 1.4)) * (0.55 + 0.45 * cold)) * (1f - 0.85f * block);
        // Most lows pass north of Kentucky; in winter more of them run south of it (the snow makers)
        out.y0 = (float) (-420.0 + 1150.0 * rnd(k, 3) - 140.0 * cold + 120.0 * warm);
        out.speed = (float) (32.0 + 26.0 * rnd(k, 4) + 10.0 * cold);
        out.heading = (float) (62.0 + 30.0 * (rnd(k, 5) - 0.5));
        out.moist = (float) ((0.45 + 0.55 * rnd(k, 6)) * (0.75 + 0.25 * warm));
        out.occl = (float) rnd(k, 7);
        out.squall = (float) rnd(k, 8);
        out.forced = false;
        return out;
    }

    /** -1..1: a winter cold snap (negative) or a summer heat dome (positive) holding now, 0 none. */
    private static float blockAt(double h, Block[] which) {
        long k = (long) Math.floor(h / BLOCK_SLOT);
        float best = 0f;
        for (long j = k - 1; j <= k; j++) {
            if (rnd(j, 41) > 0.35) continue;
            double start = j * BLOCK_SLOT + rnd(j, 42) * 6 * 24.0;
            double dur = (3.0 + 4.0 * rnd(j, 43)) * 24.0;
            double w = winterness(doyAt(start + dur * 0.5));
            float sign = w > 0.5 ? -1f : w < -0.5 ? 1f : 0f;
            if (sign == 0f) continue;
            float amp = (float) (0.6 + 0.4 * rnd(j, 44));
            float e = envelope(h, start, dur, 18.0) * amp * sign;
            if (Math.abs(e) > Math.abs(best)) best = e;
        }
        for (Block b : forcedBlocks) {
            float e = envelope(h, b.start, b.dur, 6.0) * b.amp * b.sign;
            if (Math.abs(e) > Math.abs(best)) best = e;
        }
        return best;
    }

    private static float envelope(double h, double start, double dur, double edge) {
        if (h < start || h > start + dur) return 0f;
        double e = Math.min(h - start, start + dur - h);
        return (float) Math.min(1.0, e / edge);
    }

    private static final Low TMP = new Low();

    /** The whole model at one point and time. */
    static void eval(double x, double y, double h, Wx o) {
        double sp = spacing();
        double w = winterness(doyAt(h));
        float cold = (float) (0.5 + 0.5 * w), warm = 1f - cold;
        float hod = (float) hodAt(h);

        float press = 1016f, anom = 0f, dd = 6f, rate = 0f, high = 0f, mid = 0f, low = 0f;
        float nose = 0f, frontCape = 0f, showers = 0f, gustAdd = 0f, sub = 0f;
        double wx = 0, wy = 0; // surface wind vector, compass frame (east, north), kph
        int phase = 0;
        float phaseW = 0f;

        // Lows: the slots around now and any forced ones
        long k0 = (long) Math.floor(h / sp);
        int count = 0;
        for (long k = k0 - 3; k <= k0 + 3 + forcedLows.size(); k++) {
            Low L;
            if (k <= k0 + 3) L = lowFor(k, sp, TMP);
            else L = forcedLows.get((int) (k - k0 - 4));
            count++;
            double hr = Math.toRadians(L.heading);
            double ax = Math.sin(hr), ay = Math.cos(hr);
            // This point meets the system earlier or later than the map's reference
            double along = (x - REF_X) * ax - (y - REF_Y) * ay;
            double tau = h - along / (L.speed * 1000.0) - L.t;
            if (Math.abs(tau) > 80) continue;
            double oxk = -L.speed * tau, oyk = -L.y0;
            double r = Math.hypot(oxk, oyk);
            float D = L.depth;
            press -= (float) (D * Math.exp(-(r / 900.0) * (r / 900.0)));
            // Cyclonic wind from the pressure gradient, turned in by friction
            double g = D * 2.0 * r / (900.0 * 900.0) * Math.exp(-(r / 900.0) * (r / 900.0));
            double geo = 946.0 * g * 3.6; // kph
            if (r > 1) {
                double ex = (oxk * ax + oyk * -ay) / r, ny = (oxk * ay + oyk * ax) / r;
                double a = Math.toRadians(115.0);
                double vx = ex * Math.cos(a) - ny * Math.sin(a), vy = ex * Math.sin(a) + ny * Math.cos(a);
                wx += vx * geo;
                wy += vy * geo;
            }
            float fs = D / 18f;
            if (L.y0 >= 0f) {
                fs *= 1f - smooth(600f, 1000f, L.y0);
                if (fs <= 0.01f) continue;
                double occR = 80.0 + 220.0 * L.occl;
                double tw, tc;
                if (L.y0 < occR) {
                    tw = -2.0 / 1.0;
                    tc = 0.15 * L.y0 / L.speed;
                } else {
                    tw = -(2.0 * L.y0 + 120.0) / L.speed;
                    tc = (0.9 * L.y0 + 60.0) / L.speed;
                }
                double dW = tau - tw, dC = tau - tc;
                // Ahead of the warm front: cirrus, then thickening cloud, then steady rain
                high = Math.max(high, fs * (float) (bump(dW, -22, -10, 0) ));
                mid = Math.max(mid, fs * (float) bump(dW, -12, -4, 0.5));
                low = Math.max(low, fs * 0.85f * (float) bump(dW, -6, -2, 1.0));
                rate += fs * L.moist * 2.2f * (float) bump(dW, -7, -1.5, 0.5);
                // Winter: warm air rides over the cold air at the surface ahead of the front (sleet, freezing rain)
                nose = Math.max(nose, cold * fs * (float) bump(dW, -9, -2, 0.3));
                anom -= 1.5f * fs * cold * (float) bump(dW, -12, -3, 0.5);
                // Warm sector between the fronts
                float ws = smooth(-1f, 1f, (float) dW) * (1f - smooth(-0.5f, 0.5f, (float) dC));
                anom += (2f + 5f * cold) * L.moist * fs * ws;
                dd = lerp(Math.min(1f, ws * fs * 1.5f), dd, 2.5f - 1.5f * L.moist);
                low = Math.max(low, ws * fs * (0.25f + 0.35f * L.moist) * (0.5f + 0.5f * cold));
                frontCape = Math.max(frontCape, ws * fs * L.moist * 0.45f * warm);
                // The cold front: a short squall, then light rain clearing behind
                float sq = (float) Math.exp(-(dC / 0.6) * (dC / 0.6));
                rate += fs * (3f + 9f * L.squall * L.moist) * sq;
                rate += fs * 1.0f * L.moist * (1f - 0.5f * L.squall) * (float) bump(dC, 0, 0.5, 2.5);
                low = Math.max(low, fs * (float) bump(dC, -2, 0, 3));
                mid = Math.max(mid, fs * (float) bump(dC, -3, 0, 2));
                frontCape = Math.max(frontCape, sq * fs * L.moist * L.squall * (0.3f + 0.7f * warm));
                gustAdd += 28f * fs * sq;
                // Behind it: colder, drier air, gusty, showers or flurries for a few hours, then clear
                float pf = smooth(0f, 5f, (float) dC) * (float) Math.exp(-Math.max(0.0, dC - 8.0) / 22.0);
                anom -= (1.5f + 3.5f * cold) * fs * Math.min(1.3f, D / 16f) * pf;
                dd = lerp(Math.min(1f, pf * fs * 1.5f), dd, 9f + 4f * cold);
                showers = Math.max(showers, fs * smooth(0.5f, 2f, (float) dC) * (1f - smooth(6f, 14f, (float) dC)) * (0.4f + 0.6f * cold));
                low = Math.max(low, fs * 0.6f * smooth(0.5f, 2f, (float) dC) * (1f - smooth(8f, 16f, (float) dC)));
                // Which part of the system is here, for the forecast and the log
                float[] pw = {fs * (float) bump(dW, -14, -4, 0), fs * (float) bump(dW, -2, 0, 1.5), fs * ws, fs * sq * 1.3f, fs * pf * 0.8f};
                int[] pn = {1, 2, 3, 4, 5};
                for (int i = 0; i < pw.length; i++) if (pw[i] > phaseW) {
                    phaseW = pw[i];
                    phase = pn[i];
                }
            } else {
                // The low passes south: the cold side, one long shield of rain or snow
                float d = -L.y0;
                float sf = fs * (1f - smooth(150f, 450f, d));
                if (sf <= 0.01f) continue;
                double lead = 300.0 / L.speed, lag = 250.0 / L.speed;
                float shield = (float) bump(tau, -lead, -50.0 / L.speed, lag);
                rate += L.moist * sf * 2.4f * shield;
                high = Math.max(high, sf * (float) bump(tau, -lead - 12, -lead, lag));
                mid = Math.max(mid, sf * (float) bump(tau, -lead - 6, -lead * 0.5, lag + 2));
                low = Math.max(low, sf * shield);
                nose = Math.max(nose, cold * shield * (1f - smooth(60f, 220f, d)));
                anom -= (1f + 3f * cold) * sf * (float) bump(tau, -lead, 0, lag + 24);
                dd = lerp(shield * sf, dd, 1f);
                if (sf * shield > phaseW) {
                    phaseW = sf * shield;
                    phase = 6;
                }
            }
        }

        // Highs half way between lows: clear, light winds, cold nights; grey low cloud in winter
        for (long k = k0 - 2; k <= k0 + 2; k++) {
            double th = (k + 1.0) * sp + 0.25 * sp * (rnd(k, 21) - 0.5);
            double tau = h - th;
            if (Math.abs(tau) > 70) continue;
            float H = (float) (4.0 + 12.0 * rnd(k, 22));
            double yh = -600.0 + 1000.0 * rnd(k, 23);
            double oxk = -35.0 * tau, oyk = -yh;
            double r = Math.hypot(oxk, oyk);
            float e = (float) Math.exp(-(r / 1200.0) * (r / 1200.0));
            press += H * e;
            sub = Math.max(sub, (float) Math.exp(-(r / 800.0) * (r / 800.0)) * H / 12f);
            double g = H * 2.0 * r / (1200.0 * 1200.0) * Math.exp(-(r / 1200.0) * (r / 1200.0));
            double geo = 946.0 * g * 3.6;
            if (r > 1) {
                double ax = Math.sin(Math.toRadians(80)), ay = Math.cos(Math.toRadians(80));
                double ex = (oxk * ax + oyk * -ay) / r, ny = (oxk * ay + oyk * ax) / r;
                double a = Math.toRadians(-65.0);
                wx += (ex * Math.cos(a) - ny * Math.sin(a)) * geo;
                wy += (ex * Math.sin(a) + ny * Math.cos(a)) * geo;
            }
        }
        sub = clamp(sub, 0f, 1f);
        if (phaseW < 0.25f && sub > 0.4f) phase = 0;

        // Blocking spells
        float block = blockAt(h, null);
        if (block > 0.05f) {
            anom += 6f * block;
            sub = Math.max(sub, 0.85f * block);
            dd = lerp(block, dd, 4.5f);
            if (block > 0.4f) phase = 7;
        } else if (block < -0.05f) {
            anom += 8f * block;
            sub = Math.max(sub, -0.8f * block);
            dd = lerp(-block, dd, 7f);
            if (block < -0.4f) phase = 8;
        }

        // Background westerlies, stronger in winter
        double bgk = 8.0 + 8.0 * cold, bgh = Math.toRadians(70);
        wx += Math.sin(bgh) * bgk;
        wy += Math.cos(bgh) * bgk;
        // Storm cells move with the wind higher up: the westerlies plus a share of the low's flow
        double stx = Math.sin(bgh) * (22.0 + 14.0 * cold) + wx * 0.35, sty = Math.cos(bgh) * (22.0 + 14.0 * cold) + wy * 0.35;

        // Cloud between the systems: stratocumulus decks (more in the cold half), cirrus, fair-weather cumulus
        float hodBg = (float) hodAt(h);
        float bgLow = smooth(-0.3f, 0.5f, (float) noise3(h / 14.0, 5.5, 2.1)) * (0.5f + 0.35f * cold);
        float bgHigh = smooth(-0.1f, 0.7f, (float) noise3(h / 20.0, 9.1, 4.7)) * 0.85f;
        float cu = smooth(10f, 14f, hodBg) * (1f - smooth(18f, 20.5f, hodBg)) * 0.5f * warm;
        low = Math.max(low, Math.max(bgLow, cu));
        high = Math.max(high, bgHigh);

        // Clouds thin out under a high, except winter's trapped grey layer
        high *= 1f - 0.7f * sub;
        mid *= 1f - 0.8f * sub;
        float greyDay = sub * cold * 0.75f * (float) smooth(0.55f, 0.9f, (float) noise3(h / 30.0, seed * 0.01, 3.3) * 0.5f + 0.5f);
        low = Math.max(low * (1f - 0.75f * sub), greyDay);
        rate *= 1f - 0.85f * sub;

        // Temperature: vanilla's seasonal mean, the air mass, the day/night range
        float vanillaMean = anchorMean + (float) (12.5 * (winterness(anchorDoy) - w));
        float dayMean = vanillaMean - 4f + anom;
        float windKph0 = (float) Math.hypot(wx, wy);
        float cloud0 = 1f - (1f - 0.35f * high) * (1f - 0.75f * mid) * (1f - low);
        float clear = 1f - 0.85f * cloud0;
        float windy = smooth(10f, 35f, windKph0);
        float wet = clamp(rate / 4f, 0f, 1f);
        float amp = (1.2f + 5.3f * clear * (1f - 0.45f * windy)) * (1f - 0.6f * wet);
        if (block > 0f) amp += 1.5f * block;
        float shape = diurnal(hod, anchorDawn);
        float t = dayMean + amp * shape;
        // Snow on the ground chills clear nights
        if (shape < 0f) t -= 2.5f * snowCover * clear * -shape;
        // Rain cools the air toward its dew point
        t -= 1.2f * wet * Math.min(4f, dd) / 4f;

        float dew = dayMean - dd;
        if (dew > t) dew = t;
        // Rain saturates the air
        dew = lerp(wet * 0.8f, dew, t - 0.5f);

        // Convection: heat and moisture, strongest late afternoon, killed by a high's sinking air
        float heating = smooth(11f, 15f, hod) * (1f - smooth(19f, 22f, hod));
        float instab = smooth(13f, 21f, dew) * smooth(21f, 31f, t) * heating * (1f - 0.8f * sub);
        // Most summer days stay capped: storms fire on about one afternoon in three
        instab *= smooth(0.56f, 0.72f, (float) noise3(h / 22.0, 17.3, 8.8) * 0.5f + 0.5f);
        // A heat dome's edge fires storms, its middle stays capped
        if (block > 0f) instab *= 0.35f + 0.65f * (1f - block);
        float cape = clamp(Math.max(instab, frontCape * (0.6f + 0.4f * heating)), 0f, 1f);

        // Local detail. A game hour is a couple of real minutes, so cells are drawn bigger and slower than real ones.
        // The drift is a fixed speed on the westerlies' heading: offset = velocity * world hours, so a velocity that
        // follows the wind or the season moved the whole field by hundreds of km whenever the wind shifted, and
        // rain switched on and off every game minute or two.
        double nx = x - CELL_DRIFT_X * h, ny = y + CELL_DRIFT_Y * h;
        // The sandbox rain setting scales storm cells and showers too, not only how often lows come
        float rainMul = switch (rainSetting) {
            case 1 -> 0.45f;
            case 2 -> 0.7f;
            case 4 -> 1.25f;
            case 5 -> 1.5f;
            default -> 1f;
        };
        float convCov = clamp(cape * 0.35f * rainMul, 0f, 0.45f);
        float core = 0f;
        if (convCov > 0.02f) {
            double n = 0.7 * noise3(nx / 9000.0, ny / 9000.0, h / CELL_LIFE) + 0.3 * noise3(nx / 3500.0, ny / 3500.0, h / (CELL_LIFE * 0.65) + 7.1);
            float th = 0.42f - 1.05f * convCov;
            core = smooth(th, th + 0.22f, (float) n);
            rate += core * (5f + 22f * cape);
        }
        float shower = 0f;
        if (showers > 0.02f) {
            double n = noise3(nx / 5000.0, ny / 5000.0, h / SHOWER_LIFE + 13.7);
            float th = 0.35f - 0.8f * clamp(showers * 0.7f * rainMul, 0f, 0.6f);
            shower = smooth(th, th + 0.2f, (float) n);
            rate += shower * (0.6f + 2.4f * showers);
            low = Math.max(low, 0.35f + 0.5f * shower);
        }
        // Bands in the steady rain
        if (rate > 0.05f) {
            double n = noise3(nx / 14000.0, ny / 5000.0, h / BAND_LIFE + 31.0);
            rate *= (float) (0.7 + 0.6 * (0.5 + 0.5 * n));
        }

        // Cloud: layers combined, towers where cells are
        float conv = Math.max(core, cape * 0.35f * heating);
        float cloud = 1f - (1f - 0.35f * high) * (1f - 0.75f * mid) * (1f - low) * (1f - conv);
        float precip = rate <= 0.02f ? 0f : clamp(rate / (rate + 6f) * 1.25f, 0f, 1f);
        float dark = clamp(0.15f * mid + 0.45f * low * low + 0.45f * precip + 0.5f * core, 0f, 1f);

        // Wind: the surface wind is a share of the gradient, calmer on still nights; gusts in storms and fronts
        float mix = 0.42f + 0.22f * heating - 0.18f * (1f - windy) * (shape < 0f ? -shape : 0f);
        float windKph = Math.max(0f, windKph0 * mix + gustAdd + 25f * core * cape);
        float windFrom = (float) ((Math.toDegrees(Math.atan2(-wx, -wy)) + 360.0) % 360.0);
        float gust = clamp(0.2f + 0.5f * core + 0.3f * smooth(25f, 60f, windKph) + 0.2f * heating * clear, 0f, 1f);

        // Precipitation type: surface temperature, the wet bulb and the warm layer aloft
        float spread = Math.max(0f, t - dew);
        float tw = t - spread / 3f;
        int type = RAIN;
        if (rate > 0.02f) {
            if (nose >= 0.3f && t <= -0.3f) type = t > -4.5f ? FREEZING : SLEET;
            else if (nose >= 0.3f && t < 1.5f) type = SLEET;
            else if (tw <= 0.6f || (t < 2f && rate > 4f)) type = SNOW;
        }
        float hail = core > 0.75f && cape > 0.55f && t > 12f ? clamp((core - 0.75f) / 0.2f, 0f, 1f) * cape : 0f;
        float thunder = clamp(core * cape * 1.4f, 0f, 1f);

        // Fog: the air at its dew point. Radiation fog on still clear nights (it burns off after sunrise), warm air
        // over snow, low cloud on the ground in steady rain
        float night = hod < anchorDawn + 2.5f || hod > 21f ? 1f : 0f;
        float burn = hod >= anchorDawn && hod < anchorDawn + 4f ? 1f - smooth(anchorDawn + 1f, anchorDawn + 3.5f + 1.5f * cold, hod) : night;
        float rad = smooth(1.2f, 0.2f, spread) * (1f - smooth(4f, 10f, windKph)) * Math.max(night, burn) * (1f - 0.7f * cloud0);
        float adv = snowCover * smooth(0f, 3f, t) * smooth(2f, 0.5f, spread);
        float frontal = 0.35f * smooth(0.05f, 0.3f, precip) * smooth(1.2f, 0.3f, spread) * (1f - smooth(0.6f, 0.9f, precip));
        float fog = clamp(Math.max(Math.max(rad * 0.9f, adv * 0.8f), frontal), 0f, 1f);

        o.temp = t;
        o.dew = dew;
        o.rh = clamp(rh(t, dew), 0f, 1f);
        o.pressure = press;
        o.rate = rate;
        o.precip = precip;
        o.type = type;
        o.high = high;
        o.mid = mid;
        o.low = low;
        o.conv = core;
        o.cloud = clamp(Math.max(cloud, fog * 0.5f), 0f, 1f);
        o.dark = dark;
        o.windKph = windKph;
        o.windFrom = windFrom;
        o.gust = gust;
        o.steerX = (float) stx;
        o.steerY = (float) sty;
        o.fog = fog;
        o.cape = cape;
        o.hail = hail;
        o.thunder = thunder;
        o.nose = nose;
        o.anom = anom;
        o.block = block;
        o.phase = phase;
    }

    // -1 at dawn, +1 at 15:00
    static float diurnal(float hod, float dawn) {
        if (hod >= dawn && hod <= 15f) return (float) -Math.cos(Math.PI * (hod - dawn) / (15f - dawn));
        double since = ((hod - 15f) % 24f + 24f) % 24f;
        double len = 24.0 - 15.0 + dawn;
        return (float) Math.cos(Math.PI * Math.min(1.0, since / len));
    }

    static float rh(float t, float td) {
        return (float) (Math.exp(17.62 * td / (243.12 + td)) / Math.exp(17.62 * t / (243.12 + t)));
    }

    // 0 before a, rising to 1 at b, back to 0 at c (smooth)
    private static double bump(double x, double a, double b, double c) {
        if (x <= a || x >= c) return 0.0;
        if (x < b) return smooth((float) a, (float) b, (float) x);
        return 1.0 - smooth((float) b, (float) c, (float) x);
    }

    // ------------------------------------------------------------------ readers at their own square

    // A small cache so thousands of barrels don't each run the model: 256-square cells, one game minute
    private static final java.util.HashMap<Long, Float> PRECIP_CACHE = new java.util.HashMap<>();
    private static long cacheMinute = Long.MIN_VALUE;
    private static final Wx Q = new Wx();

    /** Precipitation at a square: the climate's value moved by how much wetter or drier it is here than at the reference. */
    static float precipAt(zombie.iso.weather.ClimateManager cm, double x, double y) {
        float p = cm.getPrecipitationIntensity();
        try {
            if (!on() || WeatherAuthority.drives(WeatherAuthority.PRECIP)) return p;
            Wx r = ref();
            if (r == null) return p;
            zombie.GameTime gt = zombie.GameTime.getInstance();
            long minute = (long) Math.floor(gt.getWorldAgeHours() * 60.0);
            if (minute != cacheMinute) {
                cacheMinute = minute;
                PRECIP_CACHE.clear();
            }
            long key = (((long) Math.floor(x / 256.0)) << 32) ^ (((long) Math.floor(y / 256.0)) & 0xffffffffL);
            Float c = PRECIP_CACHE.get(key);
            if (c == null) {
                at(Math.floor(x / 256.0) * 256.0 + 128.0, Math.floor(y / 256.0) * 256.0 + 128.0, Q);
                c = Q.precip;
                PRECIP_CACHE.put(key, c);
            }
            return clamp(p + c - r.precip, 0f, 1f);
        } catch (Throwable t) {
            return p;
        }
    }

    /** Lua (crops): rain at a square, -1 while the generator is off or the precipitation is snow. */
    public static double precipAtApi(double x, double y) {
        zombie.iso.weather.ClimateManager cm = zombie.iso.weather.ClimateManager.getInstance();
        if (cm == null || !on()) return -1.0;
        if (cm.getPrecipitationIsSnow()) return 0.0;
        return precipAt(cm, x, y);
    }

    /** FluidContainerUpdateSystem.updateEntity: the climate's precipitation, at this container's square. */
    public static float precipFor(zombie.iso.weather.ClimateManager cm, zombie.entity.GameEntity e) {
        if (e == null) return cm.getPrecipitationIntensity();
        return precipAt(cm, e.getX(), e.getY());
    }

    /** IsoFire: RainManager.isRaining() at this fire's square. */
    public static Boolean rainingAt(zombie.iso.IsoObject o) {
        zombie.iso.weather.ClimateManager cm = zombie.iso.weather.ClimateManager.getInstance();
        if (!on() || o == null || o.getSquare() == null) return zombie.iso.objects.RainManager.isRaining();
        boolean snow = cm.getPrecipitationIsSnow();
        return !snow && precipAt(cm, o.getX(), o.getY()) > 0.02f;
    }

    // ------------------------------------------------------------------ MP client: its own player's weather

    private static final Wx LOC = new Wx(), SREF = new Wx();
    private static int locFrame;
    static volatile float locPrecip, locTemp, locCloud, locFog, locWind, locRh, locDark;
    static volatile boolean locSnow;
    static volatile boolean locValid;

    /** Per frame (client with a generator server): the player's weather minus the server's reference weather. */
    static void clientFrame() {
        locValid = false;
        if (!zombie.network.GameClient.client || !on()) return;
        zombie.characters.IsoPlayer pl = zombie.characters.IsoPlayer.getInstance();
        if (pl == null || Double.isNaN(seed)) return;
        if ((locFrame++ & 3) != 0 && locValid) return;
        if (at(pl.getX(), pl.getY(), LOC) == null) return;
        at(refX, refY, SREF);
        locPrecip = LOC.precip - SREF.precip;
        locTemp = LOC.temp - SREF.temp;
        locCloud = LOC.cloud - SREF.cloud;
        locFog = LOC.fog - SREF.fog;
        locWind = (LOC.windKph - SREF.windKph) / 120f;
        locRh = LOC.rh - SREF.rh;
        locDark = LOC.dark - SREF.dark;
        locSnow = LOC.snow();
        locValid = true;
    }

    // ------------------------------------------------------------------ looks: local field across the screen

    private static final Wx SCR = new Wx();
    private static final float[] screen = new float[4];
    private static int screenFrame;

    /** Rain at the four corners of a box round the camera (+-60 squares), for the rain pass; 1 where it isn't varied. */
    public static float[] screenField() {
        if (!on()) {
            screen[0] = screen[1] = screen[2] = screen[3] = 1f;
            return screen;
        }
        if ((screenFrame++ & 7) != 0) return screen;
        try {
            zombie.characters.IsoPlayer pl = zombie.characters.IsoPlayer.getInstance();
            if (pl == null) return screen;
            double cx = pl.getX(), cy = pl.getY();
            at(cx, cy, SCR);
            float here = Math.max(0.02f, SCR.precip);
            // Screen corners: left, right (x - y across), top, bottom ((x + y) / 2 down)
            double[][] c = {{-60, 60}, {60, -60}, {-60, -60}, {60, 60}};
            for (int i = 0; i < 4; i++) {
                at(cx + c[i][0], cy + c[i][1], SCR);
                screen[i] = clamp(SCR.precip / here, 0f, 2f);
            }
        } catch (Throwable ignored) {
        }
        return screen;
    }

    // Looks, worked out once a frame on the main thread (WeatherFronts.post), read by the render passes
    private static final float[] lookExtras = new float[3];
    private static volatile float hazeNow;

    static void lookFrame() {
        float wind = WeatherLook.wind();
        float sleet = 0f, glint = 0f, sheet, haze;
        Wx w = null;
        if (on()) w = zombie.network.GameClient.client ? (locValid ? LOC : null) : ref();
        if (w != null) {
            sleet = w.type == SLEET ? 1f : 0f;
            glint = w.type == FREEZING ? 1f : 0f;
            sheet = clamp(w.gust * 0.6f + wind * 0.8f - 0.3f, 0f, 1f);
            // Muggy summer air and the heat dome's haze; rain and fog wash it out (fog has its own look)
            haze = smooth(0.55f, 0.9f, w.rh) * smooth(16f, 28f, w.temp) * (1f - w.precip) * (1f - w.fog);
            haze = Math.max(haze, 0.8f * Math.max(0f, w.block));
        } else {
            glint = WeatherEvents.freezing > 0.5f ? 1f : 0f;
            sheet = clamp(wind * 1.2f - 0.35f, 0f, 1f);
            haze = 0.6f * WeatherEvents.heat();
        }
        lookExtras[0] = sleet;
        lookExtras[1] = glint;
        lookExtras[2] = sheet;
        hazeNow = clamp(haze, 0f, 1f);
    }

    /** {sleet share, freezing-rain glint, gust sheets} for the rain pass. */
    public static float[] lookExtras() {
        return lookExtras;
    }

    /** 0..1 humid haze for the screen grade. */
    public static float haze() {
        return hazeNow;
    }

    // ------------------------------------------------------------------ forecast for the radio

    private static final Wx FC = new Wx();

    /**
     * A day's forecast at the reference point (0 today, 1 tomorrow, 2 the day after), the shape vanilla's DayForecast
     * gives the weather radio: "tmean=..;tmin=..;tmax=..;hum=..;wmean=..;wmin=..;wmax=..;wdir=SW;cmean=..;cmax=..;
     * fog=..;start=-1|h;end=h;overlap=0|1;heavy=0|1;storm=0|1;tropical=0;blizzard=0|1;snow=0|1".
     */
    public static String forecast(int day) {
        zombie.GameTime gt = zombie.GameTime.getInstance();
        if (gt == null || Double.isNaN(seed) || !on()) return null;
        anchor(gt);
        double now = gt.getWorldAgeHours();
        double midnight = now - gt.getTimeOfDay() + day * 24.0;
        double x = refX, y = refY;
        zombie.characters.IsoPlayer pl = zombie.characters.IsoPlayer.getInstance();
        if (pl != null && !zombie.network.GameServer.server) {
            x = pl.getX();
            y = pl.getY();
        }
        float tSum = 0, tMin = 99, tMax = -99, hSum = 0, wSum = 0, wMin = 9, wMax = 0, cSum = 0, cMax = 0, fog = 0;
        double vx = 0, vy = 0;
        float start = -1, end = -1;
        boolean heavy = false, storm = false, blizzard = false, snow = false, overlap = false;
        int n = 0;
        for (int hr = 0; hr < 24; hr++) {
            eval(x, y, midnight + hr + 0.5, FC);
            n++;
            tSum += FC.temp;
            tMin = Math.min(tMin, FC.temp);
            tMax = Math.max(tMax, FC.temp);
            hSum += FC.rh;
            float wi = FC.windKph / 120f;
            wSum += wi;
            wMin = Math.min(wMin, wi);
            wMax = Math.max(wMax, wi);
            double a = Math.toRadians(FC.windFrom);
            vx += Math.sin(a) * wi;
            vy += Math.cos(a) * wi;
            cSum += FC.cloud;
            cMax = Math.max(cMax, FC.cloud);
            fog = Math.max(fog, FC.fog);
            boolean wet = FC.precip > 0.08f;
            if (wet) {
                if (start < 0) start = hr;
                end = hr + 1;
                if (hr == 0) overlap = true;
                if (FC.precip > 0.55f) heavy = true;
                if (FC.thunder > 0.3f) storm = true;
                if (FC.type == SNOW) snow = true;
                if (FC.type == SNOW && FC.windKph > 45f && FC.precip > 0.4f) blizzard = true;
            }
        }
        if (overlap && start == 0) start = -1;
        String dir = compassName((float) ((Math.toDegrees(Math.atan2(vx, vy)) + 360.0) % 360.0));
        return "tmean=" + f2(tSum / n) + ";tmin=" + f2(tMin) + ";tmax=" + f2(tMax) + ";hum=" + f2(hSum / n)
            + ";wmean=" + f2(wSum / n) + ";wmin=" + f2(wMin) + ";wmax=" + f2(wMax) + ";wdir=" + dir
            + ";cmean=" + f2(cSum / n) + ";cmax=" + f2(cMax) + ";fog=" + f2(fog)
            + ";start=" + f2(start) + ";end=" + f2(end) + ";overlap=" + (overlap ? 1 : 0)
            + ";heavy=" + (heavy ? 1 : 0) + ";storm=" + (storm ? 1 : 0) + ";tropical=0;blizzard=" + (blizzard ? 1 : 0)
            + ";snow=" + (snow ? 1 : 0);
    }

    private static String compassName(float deg) {
        String[] n = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return n[(int) Math.floor(((deg + 22.5f) % 360f) / 45f) % 8];
    }

    // ------------------------------------------------------------------ dev menu

    /** Dev menu (SP/server): "ColdFront", "WarmFront", "Snowstorm", "HeatDome", "ColdSnap", "GenClear". */
    static String force(String name, double hoursFor) {
        zombie.GameTime gt = zombie.GameTime.getInstance();
        if (gt == null) return "No world loaded";
        double now = gt.getWorldAgeHours();
        if (!on()) return "PZOE Living Weather is off (sandbox: PZOE weather drives gameplay and Living Weather generator)";
        switch (name) {
            case "GenClear" -> {
                forcedLows = List.of();
                forcedBlocks = List.of();
                return "Forced fronts and spells cleared";
            }
            case "ColdFront", "WarmFront", "Snowstorm" -> {
                Low L = new Low();
                L.forced = true;
                L.depth = 20f;
                L.speed = 40f;
                L.heading = 65f;
                L.moist = 0.95f;
                L.occl = 0f;
                L.squall = 0.9f;
                if (name.equals("ColdFront")) {
                    L.y0 = 220f;
                    // tc = T + (0.9 y0 + 60) / v: the cold front an hour from now
                    L.t = now + 1.0 - (0.9 * L.y0 + 60.0) / L.speed;
                } else if (name.equals("WarmFront")) {
                    L.y0 = 260f;
                    // tw = T - (2 y0 + 120) / v: the warm front's rain from about now
                    L.t = now + 5.0 + (2.0 * L.y0 + 120.0) / L.speed;
                } else {
                    L.y0 = -160f;
                    L.t = now + 2.0;
                    Block b = new Block();
                    b.forced = true;
                    b.start = now - 6.0;
                    b.dur = 30.0;
                    b.sign = -1f;
                    b.amp = 0.9f;
                    List<Block> bl = new ArrayList<>(forcedBlocks);
                    bl.add(b);
                    forcedBlocks = List.copyOf(bl);
                }
                List<Low> l = new ArrayList<>(forcedLows);
                l.removeIf(o -> Math.abs(o.t - now) > 120);
                l.add(L);
                forcedLows = List.copyOf(l);
                return switch (name) {
                    case "ColdFront" -> "A cold front arrives in about an hour (squall, wind shift, colder behind it)";
                    case "WarmFront" -> "A warm front's rain is on its way (thickening cloud, steady rain)";
                    default -> "A low passes south of the map on a cold air mass: snow, sleet near its track";
                };
            }
            case "HeatDome", "ColdSnap" -> {
                Block b = new Block();
                b.forced = true;
                b.start = now - 6.0;
                b.dur = Math.max(12.0, hoursFor);
                b.sign = name.equals("HeatDome") ? 1f : -1f;
                b.amp = 1f;
                List<Block> bl = new ArrayList<>(forcedBlocks);
                bl.add(b);
                forcedBlocks = List.copyOf(bl);
                return (name.equals("HeatDome") ? "A heat dome" : "A cold snap") + " for " + Math.round(b.dur) + " game hours";
            }
            default -> {
                return null;
            }
        }
    }

    // ------------------------------------------------------------------ save and sync

    static String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append("gen=").append(on() ? 1 : 0).append(";gs=").append(Double.isNaN(seed) ? "nan" : Double.toString(seed))
            .append(";grs=").append(rainSetting).append(";grx=").append(f1(refX)).append(";gry=").append(f1(refY));
        sb.append(";gfl=");
        boolean first = true;
        for (Low L : forcedLows) {
            if (!first) sb.append('|');
            first = false;
            sb.append(f2(L.t)).append(':').append(f1(L.y0)).append(':').append(f1(L.depth)).append(':').append(f1(L.speed))
                .append(':').append(f1(L.heading)).append(':').append(f2(L.moist)).append(':').append(f2(L.occl)).append(':').append(f2(L.squall));
        }
        sb.append(";gfb=");
        first = true;
        for (Block b : forcedBlocks) {
            if (!first) sb.append('|');
            first = false;
            sb.append(f2(b.start)).append(':').append(f2(b.dur)).append(':').append(f1(b.sign)).append(':').append(f2(b.amp));
        }
        return sb.toString();
    }

    /** Only the forced fronts and spells are saved; the rest follows from world age and the climate seed. */
    static String saveText() {
        String s = encode();
        int i = s.indexOf(";gfl=");
        return i < 0 ? "" : s.substring(i + 1);
    }

    static boolean apply(String k, String v) {
        try {
            switch (k) {
                case "gen" -> {
                    if (zombie.network.GameClient.client) serverGen = "1".equals(v);
                }
                case "gs" -> {
                    if (zombie.network.GameClient.client) seed = v.equals("nan") ? Double.NaN : Double.parseDouble(v);
                }
                case "grs" -> {
                    if (zombie.network.GameClient.client) rainSetting = Integer.parseInt(v.trim());
                }
                case "grx" -> {
                    if (zombie.network.GameClient.client) refX = Double.parseDouble(v);
                }
                case "gry" -> {
                    if (zombie.network.GameClient.client) refY = Double.parseDouble(v);
                }
                case "gfl" -> {
                    List<Low> l = new ArrayList<>();
                    if (!v.isEmpty()) for (String part : v.split("\\|")) {
                        String[] f = part.split(":");
                        if (f.length != 8) continue;
                        Low L = new Low();
                        L.forced = true;
                        L.t = Double.parseDouble(f[0]);
                        L.y0 = Float.parseFloat(f[1]);
                        L.depth = Float.parseFloat(f[2]);
                        L.speed = Math.max(5f, Float.parseFloat(f[3]));
                        L.heading = Float.parseFloat(f[4]);
                        L.moist = Float.parseFloat(f[5]);
                        L.occl = Float.parseFloat(f[6]);
                        L.squall = Float.parseFloat(f[7]);
                        l.add(L);
                    }
                    forcedLows = List.copyOf(l);
                }
                case "gfb" -> {
                    List<Block> l = new ArrayList<>();
                    if (!v.isEmpty()) for (String part : v.split("\\|")) {
                        String[] f = part.split(":");
                        if (f.length != 4) continue;
                        Block b = new Block();
                        b.forced = true;
                        b.start = Double.parseDouble(f[0]);
                        b.dur = Double.parseDouble(f[1]);
                        b.sign = Float.parseFloat(f[2]);
                        b.amp = Float.parseFloat(f[3]);
                        l.add(b);
                    }
                    forcedBlocks = List.copyOf(l);
                }
                default -> {
                    return false;
                }
            }
        } catch (NumberFormatException ignored) {
        }
        return true;
    }

    static void clearRemote() {
        serverGen = false;
        locValid = false;
        if (zombie.network.GameClient.client) {
            seed = Double.NaN;
            forcedLows = List.of();
            forcedBlocks = List.of();
        }
    }

    static String stateText() {
        if (!on()) return "weatherGen=0";
        Wx w = ref();
        if (w == null) return "weatherGen=0";
        return "weatherGen=1;genPhase=" + PHASES[Math.max(0, Math.min(PHASES.length - 1, w.phase))] + ";genT=" + f1(w.temp) + ";genDew=" + f1(w.dew)
            + ";genRh=" + Math.round(w.rh * 100) + ";genP=" + f1(w.pressure) + ";genRate=" + f2(w.rate) + ";genType=" + TYPES[w.type]
            + ";genCloud=" + Math.round(w.cloud * 100) + ";genWind=" + Math.round(w.windKph) + ";genFrom=" + compassName(w.windFrom)
            + ";genFog=" + Math.round(w.fog * 100) + ";genCape=" + Math.round(w.cape * 100) + ";genCell=" + Math.round(w.conv * 100)
            + ";genBlock=" + Math.round(w.block * 100) + ";genAnom=" + f1(w.anom);
    }

    // ------------------------------------------------------------------ ASM

    public static final String VALUES_CLASS = "zombie/iso/weather/ClimateValues";
    public static final String FLOAT_CLASS = WeatherAuthority.FLOAT_CLASS, BOOL_CLASS = WeatherAuthority.BOOL_CLASS;
    public static final String FLUIDS_CLASS = "zombie/entity/components/fluids/FluidContainerUpdateSystem";
    public static final String FIRE_CLASS = "zombie/iso/objects/IsoFire";
    private static final String SELF = "com/pzoptimizer/pzoe/weather/WeatherGen";

    /** ClimateFloat.calculate entry: this.internalValue = WeatherGen.base(this.id, this.internalValue). */
    public static boolean patchFloatCalc(com.pzoptimizer.shaded.asm.tree.ClassNode node) {
        return floatReady = calcEntry(node, FLOAT_CLASS, "F", "base", "(IF)F");
    }

    /** ClimateBool.calculate entry: this.internalValue = WeatherGen.baseBool(this.id, this.internalValue). */
    public static boolean patchBoolCalc(com.pzoptimizer.shaded.asm.tree.ClassNode node) {
        return boolReady = calcEntry(node, BOOL_CLASS, "Z", "baseBool", "(IZ)Z");
    }

    private static boolean calcEntry(com.pzoptimizer.shaded.asm.tree.ClassNode node, String owner, String desc, String hook, String hookDesc) {
        boolean hasId = false, hasValue = false;
        for (com.pzoptimizer.shaded.asm.tree.FieldNode f : node.fields) {
            if (f.name.equals("id") && f.desc.equals("I")) hasId = true;
            if (f.name.equals("internalValue") && f.desc.equals(desc)) hasValue = true;
        }
        if (!hasId || !hasValue) {
            PZOLogger.warn("[PZOE weather] " + owner + " has no id/internalValue: generator left off");
            return false;
        }
        for (com.pzoptimizer.shaded.asm.tree.MethodNode m : node.methods) {
            if (!m.name.equals("calculate") || !m.desc.equals("()V")) continue;
            com.pzoptimizer.shaded.asm.tree.InsnList l = new com.pzoptimizer.shaded.asm.tree.InsnList();
            l.add(new com.pzoptimizer.shaded.asm.tree.VarInsnNode(com.pzoptimizer.shaded.asm.Opcodes.ALOAD, 0));
            l.add(new com.pzoptimizer.shaded.asm.tree.VarInsnNode(com.pzoptimizer.shaded.asm.Opcodes.ALOAD, 0));
            l.add(new com.pzoptimizer.shaded.asm.tree.FieldInsnNode(com.pzoptimizer.shaded.asm.Opcodes.GETFIELD, owner, "id", "I"));
            l.add(new com.pzoptimizer.shaded.asm.tree.VarInsnNode(com.pzoptimizer.shaded.asm.Opcodes.ALOAD, 0));
            l.add(new com.pzoptimizer.shaded.asm.tree.FieldInsnNode(com.pzoptimizer.shaded.asm.Opcodes.GETFIELD, owner, "internalValue", desc));
            l.add(new com.pzoptimizer.shaded.asm.tree.MethodInsnNode(com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC, SELF, hook, hookDesc, false));
            l.add(new com.pzoptimizer.shaded.asm.tree.FieldInsnNode(com.pzoptimizer.shaded.asm.Opcodes.PUTFIELD, owner, "internalValue", desc));
            m.instructions.insert(l);
            return true;
        }
        PZOLogger.warn("[PZOE weather] " + owner + ".calculate not found: generator left off");
        return false;
    }

    /**
     * ClimateManager.updateValues: each read of this.disableWeatherGeneration goes through disableNatural, which holds
     * back vanilla's natural front (the hourly air-mass flip). Returns 1 when the front's own check was found.
     */
    static int patchNaturalFront(com.pzoptimizer.shaded.asm.tree.MethodNode m) {
        int reads = 0;
        boolean init = false;
        for (com.pzoptimizer.shaded.asm.tree.AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode mi && mi.owner.equals("zombie/iso/weather/WeatherPeriod") && mi.name.equals("init")) init = true;
            if (insn.getOpcode() == com.pzoptimizer.shaded.asm.Opcodes.GETFIELD && insn instanceof com.pzoptimizer.shaded.asm.tree.FieldInsnNode fi
                && fi.owner.equals(WeatherCore.CLIMATE_CLASS) && fi.name.equals("disableWeatherGeneration") && fi.desc.equals("Z")) {
                com.pzoptimizer.shaded.asm.tree.MethodInsnNode call = new com.pzoptimizer.shaded.asm.tree.MethodInsnNode(
                    com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC, SELF, "disableNatural", "(Z)Z", false);
                m.instructions.insert(insn, call);
                insn = call;
                reads++;
            }
        }
        return init && reads > 0 ? 1 : 0;
    }

    /** ClimateValues.getCloudyT: the return value goes through cloudyT. */
    public static boolean patchValues(com.pzoptimizer.shaded.asm.tree.ClassNode node) {
        for (com.pzoptimizer.shaded.asm.tree.MethodNode m : node.methods) {
            if (!m.name.equals("getCloudyT") || !m.desc.equals("()F")) continue;
            int n = 0;
            for (com.pzoptimizer.shaded.asm.tree.AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() != com.pzoptimizer.shaded.asm.Opcodes.FRETURN) continue;
                m.instructions.insertBefore(insn, new com.pzoptimizer.shaded.asm.tree.MethodInsnNode(com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC, SELF, "cloudyT", "(F)F", false));
                n++;
            }
            return n > 0;
        }
        return false;
    }

    /** FluidContainerUpdateSystem.updateEntity: each cm.getPrecipitationIntensity() becomes precipFor(cm, entity). */
    public static boolean patchFluids(com.pzoptimizer.shaded.asm.tree.ClassNode node) {
        int n = 0;
        for (com.pzoptimizer.shaded.asm.tree.MethodNode m : node.methods) {
            if (!m.name.equals("updateEntity") || !m.desc.startsWith("(Lzombie/entity/GameEntity;")) continue;
            for (com.pzoptimizer.shaded.asm.tree.AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == com.pzoptimizer.shaded.asm.Opcodes.INVOKEVIRTUAL && insn instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode mi
                    && mi.owner.equals(WeatherCore.CLIMATE_CLASS) && mi.name.equals("getPrecipitationIntensity") && mi.desc.equals("()F")) {
                    com.pzoptimizer.shaded.asm.tree.InsnList l = new com.pzoptimizer.shaded.asm.tree.InsnList();
                    l.add(new com.pzoptimizer.shaded.asm.tree.VarInsnNode(com.pzoptimizer.shaded.asm.Opcodes.ALOAD, 1));
                    com.pzoptimizer.shaded.asm.tree.MethodInsnNode call = new com.pzoptimizer.shaded.asm.tree.MethodInsnNode(
                        com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC, SELF, "precipFor",
                        "(L" + WeatherCore.CLIMATE_CLASS + ";Lzombie/entity/GameEntity;)F", false);
                    l.add(call);
                    m.instructions.insertBefore(mi, l);
                    m.instructions.remove(mi);
                    insn = call;
                    n++;
                }
            }
        }
        return n > 0;
    }

    /** IsoFire: RainManager.isRaining() in its instance methods becomes rainingAt(this). */
    public static boolean patchFire(com.pzoptimizer.shaded.asm.tree.ClassNode node) {
        int n = 0;
        for (com.pzoptimizer.shaded.asm.tree.MethodNode m : node.methods) {
            if ((m.access & com.pzoptimizer.shaded.asm.Opcodes.ACC_STATIC) != 0) continue;
            for (com.pzoptimizer.shaded.asm.tree.AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC && insn instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode mi
                    && mi.owner.equals("zombie/iso/objects/RainManager") && mi.name.equals("isRaining") && mi.desc.equals("()Ljava/lang/Boolean;")) {
                    com.pzoptimizer.shaded.asm.tree.InsnList l = new com.pzoptimizer.shaded.asm.tree.InsnList();
                    l.add(new com.pzoptimizer.shaded.asm.tree.VarInsnNode(com.pzoptimizer.shaded.asm.Opcodes.ALOAD, 0));
                    com.pzoptimizer.shaded.asm.tree.MethodInsnNode call = new com.pzoptimizer.shaded.asm.tree.MethodInsnNode(
                        com.pzoptimizer.shaded.asm.Opcodes.INVOKESTATIC, SELF, "rainingAt", "(Lzombie/iso/IsoObject;)Ljava/lang/Boolean;", false);
                    l.add(call);
                    m.instructions.insertBefore(mi, l);
                    m.instructions.remove(mi);
                    insn = call;
                    n++;
                }
            }
        }
        return n > 0;
    }

    // ------------------------------------------------------------------ helpers

    private static double rnd(long k, int salt) {
        long z = Double.doubleToLongBits(Double.isNaN(seed) ? 0.0 : seed) * 0x9E3779B97F4A7C15L + k * 0xBF58476D1CE4E5B9L + salt * 0x94D049BB133111EBL;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (z >>> 11) * 0x1.0p-53;
    }

    // Value noise in 3D, -1..1, quintic fade
    static double noise3(double x, double y, double z) {
        long xi = (long) Math.floor(x), yi = (long) Math.floor(y), zi = (long) Math.floor(z);
        double fx = x - xi, fy = y - yi, fz = z - zi;
        double ux = fx * fx * fx * (fx * (fx * 6 - 15) + 10), uy = fy * fy * fy * (fy * (fy * 6 - 15) + 10), uz = fz * fz * fz * (fz * (fz * 6 - 15) + 10);
        double c000 = lat(xi, yi, zi), c100 = lat(xi + 1, yi, zi), c010 = lat(xi, yi + 1, zi), c110 = lat(xi + 1, yi + 1, zi);
        double c001 = lat(xi, yi, zi + 1), c101 = lat(xi + 1, yi, zi + 1), c011 = lat(xi, yi + 1, zi + 1), c111 = lat(xi + 1, yi + 1, zi + 1);
        double x00 = c000 + (c100 - c000) * ux, x10 = c010 + (c110 - c010) * ux, x01 = c001 + (c101 - c001) * ux, x11 = c011 + (c111 - c011) * ux;
        double y0 = x00 + (x10 - x00) * uy, y1 = x01 + (x11 - x01) * uy;
        return y0 + (y1 - y0) * uz;
    }

    private static double lat(long x, long y, long z) {
        long h = x * 0x8DA6B343L ^ y * 0xD8163841L ^ z * 0xCB1AB31FL ^ Double.doubleToLongBits(Double.isNaN(seed) ? 0.0 : seed);
        h = (h ^ (h >>> 33)) * 0xFF51AFD7ED558CCDL;
        h = (h ^ (h >>> 33)) * 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return ((h >>> 11) * 0x1.0p-53) * 2.0 - 1.0;
    }

    static float smooth(float a, float b, float x) {
        float t = (x - a) / (b - a);
        t = t < 0f ? 0f : t > 1f ? 1f : t;
        return t * t * (3f - 2f * t);
    }

    private static float lerp(float k, float a, float b) {
        return a + (b - a) * k;
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    private static String f1(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static String f2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }
}
