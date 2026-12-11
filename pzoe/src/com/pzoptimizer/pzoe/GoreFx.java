package com.pzoptimizer.pzoe;

import com.pzoptimizer.GameCompat;
import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.pzoe.gore.GoreAtlas;
import com.pzoptimizer.pzoe.gore.GoreCore;
import com.pzoptimizer.pzoe.gore.GoreImpact;
import com.pzoptimizer.pzoe.gore.GoreListener;
import com.pzoptimizer.pzoe.gore.GoreState;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.SpriteRenderer;
import zombie.core.textures.ColorInfo;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoDepthHelper;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.iso.objects.IsoDeadBody;
import zombie.vehicles.BaseVehicle;

/**
 * PZOE Gore's moving parts on the client: blood sprays, mist, gibs, severed limbs, flies, arterial spurts, pools that
 * spread under bodies, bloody footprints, drag and crawl smears, red tyre tracks, dripping weapons, blood on windscreens,
 * player wounds from their own body damage, and the single-player feel effects (hit-stop, kill cam, lens blood).
 *
 * Particles: one fixed pool in plain arrays (no object per gib or drop), moved once a frame, drawn at the end of the
 * game's rain splash pass for each level with the game's depth (walls in front hide them) and its sprite batching
 * (same texture, one draw). What lands goes into GoreMap: drops become stains, gibs leave a mark, spray that meets a
 * wall marks the wall. Far from player 0 or off screen nothing is spawned but the stain.
 *
 * Main thread only. Every card's switch comes in through PZOApi ("gore"); with every card off it does nothing.
 */
public final class GoreFx implements GoreListener {
    static final GoreFx INSTANCE = new GoreFx();

    // Cards
    static volatile boolean sprayOn, gibsOn, poolsOn, tracksOn, weaponOn, vehicleOn, decayOn, fliesOn, playerWoundsOn, ragdollBreaks,
        hitStopOn, squashOn, killCamOn, lensOn, detailedGibsOn;
    // Phase 8: far spatter, spatter shapes, runs on walls, trickles from pools, pool and smear variety
    static volatile boolean flingOn, patternsOn, wallRunsOn, rivuletsOn, varietyOn;
    private static volatile boolean active;
    static volatile float amount = 1f;
    static volatile int quality = 2, palette;

    static boolean anyOn() {
        return active;
    }

    // Particle kinds
    private static final int DROP = 0, MIST = 1, GIB = 2, BONE = 3, ARM = 4, LEG = 5, HEAD = 6, FLY = 7, BRAIN = 8, WEAPON_DROP = 9;
    private static final int MAX = 4096;
    private static final float GRAVITY = 4.2f, RANGE = 30f;
    private static final float[] px = new float[MAX], py = new float[MAX], pz = new float[MAX], vx = new float[MAX], vy = new float[MAX],
        vz = new float[MAX], age = new float[MAX], life = new float[MAX], size = new float[MAX], ground = new float[MAX];
    private static final byte[] kind = new byte[MAX], resting = new byte[MAX];
    private static int count;

    private static final int MAX_PARTS = 24, MAX_DETAILED_PARTS = 12;
    private static final byte[] partSlot = new byte[MAX];
    private static final int[] partParticle = new int[MAX_PARTS], partChunkId = new int[MAX_PARTS];
    private static final IsoChunk[] partChunk = new IsoChunk[MAX_PARTS];
    private static final short[] partTile = new short[MAX_PARTS];
    private static final GoreDetached.Part[] partCapture = new GoreDetached.Part[MAX_PARTS];
    private static final byte[] partAngle = new byte[MAX_PARTS];
    private static final boolean[] partFlipped = new boolean[MAX_PARTS], partDetailed = new boolean[MAX_PARTS];
    private static final byte[] partBounces = new byte[MAX_PARTS];
    private static final float[] partKickAt = new float[MAX_PARTS];
    private static final int PART_BOUNCES = 3;
    private static float frameDt;
    private static int activeParts, detailedParts;
    private static IsoCell partCell;
    private static long nextPartCleanup;

    private static int combatGibletFrame = Integer.MIN_VALUE, combatGiblets;

    private static final Texture[] tex = new Texture[13];
    private static final String[] TEX = {"gore_drop", "gore_mist", "gore_gib_0", "gore_bone", "gore_limb_arm", "gore_limb_leg",
        "gore_limb_head", "gore_fly", "gore_gib_1", "gore_gib_2", "gore_gib_3", "gore_brain", "gore_px"};

    private static int lastFrame = Integer.MIN_VALUE;
    private static long lastNs;
    private static float clock, trackTimer, slowTimer, pollTimer;
    private static String problem;

    // Palette: fresh blood colour per choice (red, dark, green, black)
    private static final float[][] PAL = {{0.56f, 0.068f, 0.048f}, {0.15f, 0.031f, 0.026f}, {0.12f, 0.32f, 0.05f}, {0.06f, 0.05f, 0.05f}};

    private GoreFx() {}

    static void install() {
        GoreCore.fx = INSTANCE;
    }

    /** "spray=1;gibs=1;..." from the cards (PZOE_Settings.lua). */
    static void configure(String s) {
        if (s == null) return;
        int oldAtlasLook = GoreAtlas.look();
        for (String kv : s.split(";")) {
            int e = kv.indexOf('=');
            if (e < 0) continue;
            String k = kv.substring(0, e), v = kv.substring(e + 1);
            boolean on = "1".equals(v) || "true".equals(v);
            float f;
            try {
                f = Float.parseFloat(v);
            } catch (NumberFormatException ex) {
                f = on ? 1f : 0f;
            }
            switch (k) {
                case "spray" -> sprayOn = on;
                case "wounds" -> GoreCore.woundsLook = on;
                case "runoff" -> GoreCore.runoffLook = on;
                case "detailedGibs" -> detailedGibsOn = on;
                case "gibs" -> {
                    if (on && !gibsOn) {
                        GoreParts.warm();
                        texture(GIB, 0);
                        texture(GIB, 1);
                        texture(GIB, 2);
                        texture(GIB, 3);
                        texture(BONE, 0);
                        texture(BRAIN, 0);
                        texture(ARM, 0);
                        texture(LEG, 0);
                        texture(HEAD, 0);
                    }
                    if (!on && activeParts != 0) clearParts();
                    gibsOn = on;
                    GoreCore.giblets = on;
                }
                case "pools" -> poolsOn = on;
                case "fling" -> flingOn = on;
                case "patterns" -> patternsOn = on;
                case "wallRuns" -> wallRunsOn = on;
                case "rivulets" -> rivuletsOn = on;
                case "variety" -> varietyOn = on;
                case "tracks" -> tracksOn = on;
                case "weapon" -> weaponOn = on;
                case "vehicle" -> vehicleOn = on;
                case "decay" -> {
                    decayOn = on;
                    GoreAtlas.decayOn = on;
                }
                case "flies" -> fliesOn = on;
                case "playerWounds" -> playerWoundsOn = on;
                case "dismember" -> GoreCore.dismemberLook = on;
                case "ragdoll" -> ragdollBreaks = on;
                case "hitStop" -> hitStopOn = on;
                case "squash" -> squashOn = on;
                case "flinch" -> GoreCore.flinchLook = on;
                case "char" -> GoreCore.charLook = on;
                case "killCam" -> {
                    killCamOn = on;
                    if (!on && GoreKillCam.active()) GoreKillCam.cancel();
                }
                case "lens" -> lensOn = on;
                case "amount" -> amount = Math.max(0.25f, Math.min(3f, f / 100f));
                case "quality" -> quality = Math.max(1, Math.min(3, (int) f));
                case "woundQuality" -> GoreModel.configure((int) f);
                case "palette" -> palette = Math.max(0, Math.min(3, (int) f));
                default -> {
                }
            }
        }
        boolean single = (hitStopOn || squashOn || killCamOn) && singlePlayer();
        GoreCore.hitLook = GoreCore.woundsLook || GoreCore.dismemberLook || sprayOn || gibsOn || weaponOn || (single && killCamOn)
            || (single && (hitStopOn || squashOn)) || GoreCore.flinchLook || patternsOn;
        GoreCore.deathLook = GoreCore.dismemberLook || poolsOn || lensOn || (single && killCamOn) || flingOn;
        GoreCore.vehicleLook = sprayOn || vehicleOn || GoreCore.dismemberLook;
        if (oldAtlasLook != GoreAtlas.look()) {
            for (IsoDeadBody body : GoreAtlas.seen.keySet()) GoreAtlas.refreshTexture(body);
        }
        if (!sprayOn) spurts.clear();
        if (!poolsOn) pools.clear();
        if (!poolsOn || !rivuletsOn) rivulets.clear();
        if (!vehicleOn) glass.clear();
        if (!tracksOn) {
            walkers.clear();
            tyres.clear();
        }
        if (!lensOn) lens = 0f;
        if (!hitStopOn) stopUntil = -1f;
        if (!fliesOn) flies.clear();
        for (int i = count - 1; i >= 0; i--) {
            int k = kind[i];
            boolean on = switch (k) {
                case DROP, MIST -> sprayOn;
                case WEAPON_DROP -> weaponOn;
                case FLY -> fliesOn;
                default -> gibsOn;
            };
            if (!on) remove(i);
        }
        active = GoreCore.hitLook || GoreCore.deathLook || GoreCore.vehicleLook || tracksOn || decayOn
            || fliesOn || playerWoundsOn || ragdollBreaks || varietyOn;
        if (!active) lastNs = 0L;
    }

    static float rainNow() {
        try {
            zombie.iso.weather.ClimateManager cm = zombie.iso.weather.ClimateManager.getInstance();
            return Math.max(cm.getPrecipitationIntensity(), com.pzoptimizer.pzoe.weather.WeatherLook.precipitation());
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static boolean singlePlayer() {
        return !zombie.network.GameClient.client && !zombie.network.GameServer.server;
    }

    private static IsoPlayer player0() {
        return IsoPlayer.players[0];
    }

    private static boolean near(float x, float y, float r) {
        IsoPlayer p = player0();
        if (p == null) return false;
        float dx = x - p.getX(), dy = y - p.getY();
        return dx * dx + dy * dy < r * r;
    }

    private static int cap() {
        return quality <= 1 ? 1024 : quality == 2 ? 2048 : MAX;
    }

    private static float rnd() {
        return (float) Math.random();
    }

    // Spawning

    private static int add(int k, float x, float y, float z, float ux, float uy, float uz, float lf, float sz) {
        int limit = cap();
        if (count >= limit || (count >= limit * 3 / 4 && (k == MIST || !near(x, y, 9f)))) return -1;
        int i = count++;
        kind[i] = (byte) k;
        px[i] = x;
        py[i] = y;
        pz[i] = z;
        vx[i] = ux;
        vy[i] = uy;
        vz[i] = uz;
        age[i] = 0f;
        life[i] = lf;
        size[i] = sz;
        resting[i] = 0;
        partSlot[i] = 0;
        ground[i] = (float) Math.floor(z + 0.02f);
        return i;
    }

    /** Drops thrown along (dx, dy) in a cone; strength scales count and speed. */
    static void spray(float x, float y, float z, float dx, float dy, float strength, float spread) {
        if (!sprayOn) return;
        float scale = GoreCore.bloodScale() * amount;
        int n = (int) (strength * 4.5f * Math.min(scale, 1.5f) * (quality == 1 ? 0.5f : quality == 3 ? 1.3f : 1f));
        if (!near(x, y, 9f)) n = (n + 1) / 2;
        if (n == 0 || count >= cap()) return;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1e-4f) {
            double a = Math.random() * Math.PI * 2;
            dx = (float) Math.cos(a);
            dy = (float) Math.sin(a);
        } else {
            dx /= len;
            dy /= len;
        }
        double direction = Math.atan2(dy, dx);
        for (int i = 0; i < n; i++) {
            double a = direction + (rnd() - 0.5) * spread;
            float sp = (0.22f + 0.53f * rnd()) * (0.7f + 0.3f * Math.min(strength, 1.5f));
            if (add(DROP, x + (rnd() - 0.5f) * 0.1f, y + (rnd() - 0.5f) * 0.1f, z,
                (float) Math.cos(a) * sp, (float) Math.sin(a) * sp, 0.07f + 0.30f * rnd(), 3f, 0.4f + 0.6f * rnd()) < 0) break;
        }
        // Far Spatter: a few drops leave fast and low, so walls a square or two away get hit; most blood still lands close
        if (flingOn && strength >= 0.8f) {
            int fast = Math.max(1, Math.round(n * 0.18f));
            for (int i = 0; i < fast; i++) {
                double a = direction + (rnd() - 0.5) * spread * 0.6;
                float sp = (1.5f + 1.5f * rnd()) * Math.min(strength, 1.6f) / 1.2f;
                if (add(DROP, x, y, z, (float) Math.cos(a) * sp, (float) Math.sin(a) * sp, 0.05f + 0.15f * rnd(), 3f,
                    0.6f + 0.4f * rnd()) < 0) break;
            }
        }
    }

    static void jet(float x, float y, float z, float dx, float dy, int n, float slow, float fast, float spread, float lift) {
        if (!sprayOn) return;
        n = (int) (n * Math.min(GoreCore.bloodScale() * amount, 1.5f) * (quality == 1 ? 0.6f : quality == 3 ? 1.25f : 1f));
        if (!near(x, y, 9f)) n = (n + 1) / 2;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (n <= 0 || len < 1e-4f) return;
        double direction = Math.atan2(dy, dx);
        if (flingOn) fast *= 1.5f;
        for (int i = 0; i < n; i++) {
            float t = n == 1 ? 0.5f : i / (float) (n - 1);
            double a = direction + (rnd() - 0.5) * spread;
            float sp = slow + (fast - slow) * (0.75f * t + 0.25f * rnd());
            if (add(DROP, x, y, z, (float) Math.cos(a) * sp, (float) Math.sin(a) * sp, lift * (0.6f + 0.4f * rnd()), 3f,
                0.5f + 0.5f * rnd()) < 0) break;
        }
    }

    // Cast-off: the weapon flings a line of drops off its arc as it swings through and away from the victim
    private static void castOff(IsoGameCharacter att, float dx, float dy, int n) {
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1e-3f) return;
        float ux = dx / len, uy = dy / len, side = rnd() < 0.5f ? -1f : 1f;
        float sx = -uy * side, sy = ux * side;
        n += (int) (rnd() * 3f);
        for (int j = 0; j < n; j++) {
            float t = j / (float) Math.max(1, n - 1);
            double th = t * 1.6;
            float c = (float) Math.cos(th), sn = (float) Math.sin(th);
            float rx = ux * c + sx * sn, ry = uy * c + sy * sn;
            float tx = -ux * sn + sx * c, ty = -uy * sn + sy * c;
            float sp = 1.6f + 0.8f * rnd();
            if (add(DROP, att.getX() + rx * 0.7f, att.getY() + ry * 0.7f, att.getZ() + 0.7f - 0.25f * t,
                tx * sp + rx * 0.3f, ty * sp + ry * 0.3f, 0.08f + 0.1f * rnd(), 3f, 0.4f + 0.3f * rnd()) < 0) break;
        }
    }

    // Blunt impact: a burst of small fast drops
    private static void fineSpatter(float x, float y, float z, float dx, float dy) {
        double base = dx == 0f && dy == 0f ? Math.random() * Math.PI * 2 : Math.atan2(dy, dx);
        for (int j = 0; j < 6; j++) {
            double a = base + (rnd() - 0.5) * 2.4;
            float sp = 0.8f + 0.7f * rnd();
            if (add(DROP, x, y, z, (float) Math.cos(a) * sp, (float) Math.sin(a) * sp, 0.1f + 0.2f * rnd(), 3f,
                0.2f + 0.2f * rnd()) < 0) break;
        }
    }

    // Far Spatter on a kill: walls close by in the blow's direction get a spatter straight away, sized by the kill
    private static void killSpatter(float x, float y, float z, float dx, float dy, boolean big, float scale) {
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        if (dx == 0f && dy == 0f) {
            double a = Math.random() * Math.PI * 2;
            dx = (float) Math.cos(a);
            dy = (float) Math.sin(a);
        }
        int lvl = (int) Math.floor(z + 0.02f), hits = 0;
        double base = Math.atan2(dy, dx);
        // Along the blow, to the sides, and a little back toward the attacker
        double[] tries = {0.0, 0.45 * (rnd() < 0.5f ? -1 : 1), -0.6, Math.PI};
        for (double off : tries) {
            if (hits >= 2) break;
            float ux = (float) Math.cos(base + off), uy = (float) Math.sin(base + off);
            float px = x, py = y;
            float reach = off == Math.PI ? 1.2f : 2.5f;
            for (float d = 0.1f; d <= reach; d += 0.1f) {
                float nx = x + ux * d, ny = y + uy * d;
                int sx0 = (int) Math.floor(px), sy0 = (int) Math.floor(py), sx1 = (int) Math.floor(nx), sy1 = (int) Math.floor(ny);
                int face = -1, row = 0;
                float along = 0f;
                if (sy1 != sy0) {
                    row = Math.max(sy0, sy1);
                    IsoGridSquare sq = cell.getGridSquare(sx0, row, lvl);
                    if (sq != null && sq.getWall(true) != null) {
                        face = 0;
                        along = px + (nx - px) * ((row - py) / (ny - py));
                    }
                }
                if (face < 0 && sx1 != sx0) {
                    row = Math.max(sx0, sx1);
                    IsoGridSquare sq = cell.getGridSquare(row, sy0, lvl);
                    if (sq != null && sq.getWall(false) != null) {
                        face = 1;
                        along = py + (ny - py) * ((row - px) / (nx - px));
                    }
                }
                if (face >= 0) {
                    float h = (big ? 0.55f : 0.45f) + (rnd() - 0.5f) * 0.2f - d * 0.08f;
                    float spread = 0.12f + 0.12f * d + (big ? 0.1f : 0f);
                    float amount = Math.max(0.12f, (big ? 0.75f : 0.5f) - d * 0.12f) * (off == 0.0 ? 1f : 0.6f) * scale;
                    float wet = (big ? 0.8f : 0.5f) * (wallRunsOn ? 1f : 0.45f);
                    GoreMap.wallSpatter(along, row, h, lvl, face, face == 0 ? ux : uy, -0.3f, 0.05f, spread, amount, wet,
                        (int) (rnd() * 256f));
                    hits++;
                    break;
                }
                IsoGridSquare next = cell.getGridSquare(sx1, sy1, lvl);
                if (next == null) break;
                px = nx;
                py = ny;
            }
        }
    }

    static void mist(float x, float y, float z, int n) {
        if (!sprayOn || !near(x, y, 12f)) return;
        for (int i = 0; i < n; i++) {
            if (add(MIST, x, y, z, (rnd() - 0.5f) * 0.32f, (rnd() - 0.5f) * 0.32f, 0.1f * rnd(),
                0.6f + 0.4f * rnd(), 0.8f + rnd()) < 0) break;
        }
    }

    static void gibs(float x, float y, float z, int n, float speed) {
        if (!gibsOn) return;
        for (int i = 0; i < n; i++) {
            double a = Math.random() * Math.PI * 2;
            float sp = speed * (0.5f + rnd());
            add(i % 6 == 5 ? BONE : GIB, x, y, z, (float) Math.cos(a) * sp * 0.34f, (float) Math.sin(a) * sp * 0.34f, 0.20f + 0.38f * rnd(), 40f,
                0.7f + 0.5f * rnd());
        }
    }

    /** Bits of brain from a smashed or blown-apart head; they stick where they land. */
    static void brains(float x, float y, float z, int n, float speed) {
        if (!gibsOn) return;
        for (int i = 0; i < n; i++) {
            double a = Math.random() * Math.PI * 2;
            float sp = speed * (0.4f + rnd());
            add(BRAIN, x, y, z, (float) Math.cos(a) * sp * 0.28f, (float) Math.sin(a) * sp * 0.28f, 0.14f + 0.32f * rnd(), 60f, 0.6f + 0.6f * rnd());
        }
    }

    private static void severedParts(IsoGameCharacter victim, int cuts, int cutBefore, float dx, float dy) {
        if (!gibsOn) return;
        int roots = GoreParts.cutRoots(cuts & ~cutBefore);
        if (roots == 0) return;
        float x = victim.getX(), y = victim.getY(), floor = victim.getZ();
        IsoCell cell = victim.getCell();
        if (cell == null) return;
        if (activeParts > 0 && partCell != cell) clearParts();
        var square = victim.getCurrentSquare();
        IsoChunk chunk = square == null ? null : square.getChunk();
        int chunkId = partLoadId(chunk);
        if (chunkId < Short.MIN_VALUE) return;
        boolean close = near(x, y, 12f);
        while (roots != 0) {
            int root = Integer.lowestOneBit(roots);
            roots ^= root;
            if (activeParts >= MAX_PARTS) {
                GoreMap.blob(x, y, (int) Math.floor(floor), 0.10f, 1f, 0.45f);
                break;
            }
            int k = root == GoreState.HEAD ? HEAD : (root & (GoreState.LEGS_L | GoreState.LEGS_R)) != 0 ? LEG : ARM;
            float height = victim.isOnFloor() ? 0.05f : k == HEAD ? 0.58f : k == LEG ? 0.19f : 0.42f;
            float speed = 1.2f + rnd();
            int i = add(k, x, y, floor + height, (dx * speed + rnd() - 0.5f) * 0.28f,
                (dy * speed + rnd() - 0.5f) * 0.28f, 0.18f + 0.32f * rnd(), 150f, 1f);
            if (i < 0) {
                GoreMap.blob(x, y, (int) Math.floor(floor), 0.10f, 1f, 0.45f);
                break;
            }

            boolean shortened = GoreParts.shortened(root, cutBefore);
            int appearance = close && detailedParts < MAX_DETAILED_PARTS ? GoreParts.snapshot(victim, root, shortened) : -1;
            GoreDetached.Part capture = detailedGibsOn && close && quality >= 2 && GoreCore.dismemberLook && GameCompat.chunkRendererEnabled()
                ? GoreDetached.request(victim, root, shortened) : null;
            rememberPart(i, cell, chunk, chunkId, root, shortened, appearance, capture);
        }
    }

    private static void rememberPart(int i, IsoCell cell, IsoChunk chunk, int chunkId, int root, boolean shortened, int appearance,
                                     GoreDetached.Part capture) {
        int slot = 0;
        while (partParticle[slot] != 0) slot++;
        partSlot[i] = (byte) (slot + 1);
        partParticle[slot] = i + 1;
        partCell = cell;
        partChunk[slot] = chunk;
        partChunkId[slot] = chunkId;
        partTile[slot] = (short) (appearance >= 0 ? appearance : GoreParts.neutralTile(root, shortened));
        partCapture[slot] = capture;
        partAngle[slot] = (byte) (rnd() * GoreParts.TUMBLE_STEPS);
        partFlipped[slot] = GoreParts.left(root);
        partBounces[slot] = 0;
        partKickAt[slot] = -100f;
        partDetailed[slot] = appearance >= 0;
        activeParts++;
        if (partDetailed[slot]) detailedParts++;
    }

    private static int partLoadId(IsoChunk chunk) {
        if (chunk == null || chunk.refs.isEmpty()) return Integer.MIN_VALUE;
        try {
            return chunk.getLoadID();
        } catch (IllegalStateException e) {
            return Integer.MIN_VALUE;
        }
    }

    private static void clearParts() {
        for (int slot = 0; slot < MAX_PARTS; slot++) {
            if (partParticle[slot] != 0) remove(partParticle[slot] - 1);
        }
        nextPartCleanup = 0;
    }

    private static void checkParts(IsoCell cell, long now) {
        if (cell != partCell) {
            clearParts();
            return;
        }
        if (now < nextPartCleanup) return;
        nextPartCleanup = now + 250_000_000L;
        for (int slot = 0; slot < MAX_PARTS; slot++) {
            int i = partParticle[slot] - 1;
            if (i < 0) continue;
            IsoChunk chunk = cell.getChunk((int) Math.floor(px[i]) >> 3, (int) Math.floor(py[i]) >> 3);
            if (chunk != partChunk[slot] || partLoadId(chunk) != partChunkId[slot]) remove(i);
        }
    }

    private static float heightOf(IsoGameCharacter c, int part) {
        if (c.isOnFloor() || c.isDead()) return 0.05f;
        return switch (part) {
            case GoreCore.P_HEAD, GoreCore.P_NECK -> 0.6f;
            case GoreCore.P_TORSO_UP, GoreCore.P_BACK, GoreCore.P_UPPERARM_L, GoreCore.P_UPPERARM_R -> 0.48f;
            case GoreCore.P_TORSO_LOW, GoreCore.P_FOREARM_L, GoreCore.P_FOREARM_R, GoreCore.P_HAND_L, GoreCore.P_HAND_R -> 0.38f;
            case GoreCore.P_GROIN, GoreCore.P_THIGH_L, GoreCore.P_THIGH_R -> 0.28f;
            default -> 0.12f;
        };
    }

    // Arterial spurts: pulsing for a few seconds from a stump or an opened neck
    private static final class Spurt {
        IsoGameCharacter chr;
        float until, next, h, dirX, dirY, total;
    }

    private static final ArrayList<Spurt> spurts = new ArrayList<>();

    private static void spurt(IsoGameCharacter c, float h, float seconds) {
        if (!sprayOn || spurts.size() > 24) return;
        Spurt s = new Spurt();
        s.chr = c;
        s.h = h;
        s.until = clock + seconds;
        s.total = seconds;
        s.next = clock;
        double a = Math.random() * Math.PI * 2;
        s.dirX = (float) Math.cos(a);
        s.dirY = (float) Math.sin(a);
        spurts.add(s);
    }

    // Pools spreading under bodies
    private static final class Pool {
        float x, y, start, max, last;
        int lvl, seed;
        boolean done, trickled;
    }

    private static final ArrayList<Pool> pools = new ArrayList<>();

    private static void pool(float x, float y, float z, float max) {
        if (!poolsOn || pools.size() > 40 || GoreCore.bloodScale() <= 0f) return;
        Pool p = new Pool();
        p.x = x;
        p.y = y;
        p.lvl = (int) Math.floor(z + 0.02f);
        p.start = clock;
        p.max = max * Math.min(1.5f, 0.6f + 0.4f * GoreCore.bloodScale());
        p.seed = (int) (rnd() * 256f);
        pools.add(p);
    }

    // Trickles: a big pool sends blood off along the floor in short bending lengths. Each length is planned from its
    // end point, grows while it flows, and is saved once it gets there. Walls stop it; an open edge makes it drip down.
    private static final class Rivulet {
        float x, y, angle, base, left, width, endX, endY, segLen, progress, speed;
        int lvl, seed, segAngle, branches;
        boolean last, drip;
        float dripUntil, dripNext;
    }

    private static final ArrayList<Rivulet> rivulets = new ArrayList<>();
    private static float rivuletTimer;

    private static int mix(int h) {
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        return h ^ (h >>> 16);
    }

    private static void trickles(Pool p) {
        p.trickled = true;
        int sx = (int) Math.floor(p.x), sy = (int) Math.floor(p.y);
        // The floor's lean: the same for a square every time, so blood there always runs the same way
        int h = mix(sx * 73856093 ^ sy * 19349663 ^ p.lvl * 83492791);
        float lean = (h & 1023) / 1024f * 6.2832f;
        int n = p.max >= 0.45f ? 3 : p.max >= 0.3f ? 2 : rnd() < 0.6f ? 1 : 0;
        for (int i = 0; i < n && rivulets.size() < 24; i++) {
            float a = lean + (i == 0 ? 0f : (i == 1 ? 0.7f : -0.8f)) + (rnd() - 0.5f) * 0.4f;
            Rivulet r = new Rivulet();
            r.base = r.angle = a;
            r.x = p.x + (float) Math.cos(a) * p.max * 0.75f;
            r.y = p.y + (float) Math.sin(a) * p.max * 0.75f;
            r.lvl = p.lvl;
            r.left = Math.min(3f, (1f + 2f * rnd()) * Math.min(1f, p.max / 0.45f)) * (i == 0 ? 1f : 0.7f);
            r.width = 0.045f + 0.02f * rnd();
            r.speed = 0.12f + 0.08f * rnd();
            if (plan(r)) rivulets.add(r);
        }
    }

    // Next length: its end, cut short at a wall or the edge of the floor
    private static boolean plan(Rivulet r) {
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null || r.left < 0.15f) return false;
        r.angle += (rnd() - 0.5f) * 0.6f + (r.base - r.angle) * 0.35f;
        r.segAngle = (int) Math.round(r.angle * 128.0 / Math.PI) & 255;
        double ang = r.segAngle * Math.PI / 128.0;
        float ux = (float) Math.cos(ang), uy = (float) Math.sin(ang);
        float want = Math.min(0.75f, r.left), got = want;
        float px = r.x, py = r.y;
        r.last = want >= r.left;
        for (float d = 0.05f; d <= want + 1e-4f; d += 0.05f) {
            float nx = r.x + ux * d, ny = r.y + uy * d;
            int sx0 = (int) Math.floor(px), sy0 = (int) Math.floor(py), sx1 = (int) Math.floor(nx), sy1 = (int) Math.floor(ny);
            boolean blocked = false;
            if (sy1 != sy0) {
                IsoGridSquare sq = cell.getGridSquare(sx0, Math.max(sy0, sy1), r.lvl);
                blocked = sq != null && sq.getWall(true) != null;
            }
            if (!blocked && sx1 != sx0) {
                IsoGridSquare sq = cell.getGridSquare(Math.max(sx0, sx1), sy0, r.lvl);
                blocked = sq != null && sq.getWall(false) != null;
            }
            if (blocked) {
                got = d - 0.05f;
                r.last = true;
                break;
            }
            if (sx1 != sx0 || sy1 != sy0) {
                IsoGridSquare sq = cell.getGridSquare(sx1, sy1, r.lvl);
                if (sq == null || !sq.isSolidFloor()) {
                    got = d - 0.05f;
                    r.last = true;
                    r.drip = r.lvl > 0;
                    break;
                }
            }
            px = nx;
            py = ny;
        }
        if (got < 0.1f) {
            r.segLen = 0f;
            r.dripUntil = clock + 3f;
            return r.drip;
        }
        r.segLen = got;
        r.endX = r.x + ux * got;
        r.endY = r.y + uy * got;
        r.progress = 0f;
        r.seed = (int) (rnd() * 256f);
        return true;
    }

    // 4 Hz
    private static void tickRivulets(float dt) {
        for (int i = rivulets.size() - 1; i >= 0; i--) {
            Rivulet r = rivulets.get(i);
            if (r.segLen <= 0f) {
                if (!dripping(r, dt)) rivulets.remove(i);
                continue;
            }
            r.progress = Math.min(1f, r.progress + dt * r.speed / r.segLen);
            GoreMap.trickleGrowing(r.endX, r.endY, r.lvl, r.segAngle, r.segLen, r.width, r.seed, r.progress);
            if (r.progress < 1f) continue;
            GoreMap.trickle(r.endX, r.endY, r.lvl, (float) Math.cos(r.segAngle * Math.PI / 128.0),
                (float) Math.sin(r.segAngle * Math.PI / 128.0), r.segLen, r.width, r.seed);
            r.left -= r.segLen;
            r.x = r.endX;
            r.y = r.endY;
            r.width = Math.max(0.03f, r.width * 0.92f);
            if (r.last) {
                r.segLen = 0f;
                if (!r.drip) {
                    GoreMap.blob(r.x, r.y, r.lvl, r.width * 1.6f, 1f, 0.55f);
                    rivulets.remove(i);
                } else {
                    r.dripUntil = clock + 3f;
                }
                continue;
            }
            if (r.branches == 0 && r.left > 0.6f && rnd() < 0.15f && rivulets.size() < 24) {
                Rivulet b = new Rivulet();
                b.x = r.x;
                b.y = r.y;
                b.lvl = r.lvl;
                b.base = b.angle = r.angle + (rnd() < 0.5f ? 0.6f : -0.6f);
                b.left = r.left * 0.6f;
                b.width = r.width * 0.8f;
                b.speed = r.speed;
                b.branches = 1;
                if (plan(b)) rivulets.add(b);
                r.branches = 1;
            }
            if (!plan(r)) rivulets.remove(i);
        }
    }

    // Over an open edge: drops fall one by one to the level below for a few seconds
    private static boolean dripping(Rivulet r, float dt) {
        if (!r.drip || clock > r.dripUntil) return false;
        if (clock >= r.dripNext) {
            r.dripNext = clock + 0.35f + 0.3f * rnd();
            double ang = r.segAngle * Math.PI / 128.0;
            int i = add(DROP, r.x + (float) Math.cos(ang) * 0.06f, r.y + (float) Math.sin(ang) * 0.06f, r.lvl, 0f, 0f, 0f, 3f,
                0.5f + 0.3f * rnd());
            if (i >= 0) ground[i] = r.lvl - 1;
        }
        return true;
    }

    // GoreListener

    private static float lastPlayerHit;

    @Override
    public void hit(IsoGameCharacter v, IsoGameCharacter att, int part, int k, int weapon, boolean openingHit, GoreImpact contact) {
        if (!near(v.getX(), v.getY(), RANGE)) return;
        float dx = 0f, dy = 0f;
        if (att != null) {
            dx = v.getX() - att.getX();
            dy = v.getY() - att.getY();
        }
        float h = heightOf(v, part);
        float x = contact == null ? v.getX() : contact.worldX(), y = contact == null ? v.getY() : contact.worldY();
        float z = contact == null ? v.getZ() + h : contact.worldZ();
        float strength = switch (k) {
            case GoreState.BULLET -> weapon == GoreCore.W_SHOTGUN ? 1.4f : 0.9f;
            case GoreState.CUT -> 1.1f;
            case GoreState.BLUNT -> 0.7f;
            case GoreState.STAB -> 0.8f;
            default -> 0.4f;
        };
        spray(x, y, z, dx, dy, openingHit ? strength * 0.5f : strength, k == GoreState.BLUNT ? 2.0f : 0.95f);
        if (patternsOn && sprayOn && att != null && !openingHit && near(x, y, 12f)) {
            if (k == GoreState.CUT || (k == GoreState.BLUNT && rnd() < 0.5f)) castOff(att, dx, dy, k == GoreState.CUT ? 6 : 3);
            if (k == GoreState.BLUNT) fineSpatter(x, y, z, dx, dy);
        }
        if (k == GoreState.BULLET && (part == GoreCore.P_HEAD || weapon == GoreCore.W_SHOTGUN)) {
            float distance = (float) Math.sqrt(dx * dx + dy * dy);
            float offset = 0.08f / Math.max(0.08f, distance);
            mist(x + dx * offset, y + dy * offset, z, openingHit ? 1 : 2);
        }
        if (k == GoreState.BULLET && att != null) {
            float distance = (float) Math.sqrt(dx * dx + dy * dy);
            if (distance > 1e-3f) {
                float ux = dx / distance, uy = dy / distance;
                if (distance < 3f) mist(x - ux * 0.12f, y - uy * 0.12f, z, 1);
                GoreState g = GoreState.of(v);
                if (g != null && GoreCore.clock() - g.exitAt < 0.05f) {
                    boolean rifle = weapon == GoreCore.W_GUN && g.lastCalibre == GoreCore.CAL_RIFLE;
                    jet(x + ux * 0.15f, y + uy * 0.15f, z, ux, uy, rifle ? 14 : 8, 1.1f, rifle ? 3.4f : 2.4f, 0.45f, 0.15f);
                    mist(x + ux * 0.25f, y + uy * 0.25f, z, rifle ? 2 : 1);
                }
            }
        }
        if (att instanceof IsoPlayer p && p.isLocalPlayer()) {
            lastPlayerHit = clock;
            if (killCamOn && contact != null && singlePlayer()) {
                GoreState g = GoreState.of(v);
                if (g != null) {
                    g.camHitAt = GoreCore.clock();
                    g.camHitPart = part;
                    g.camHitX = x;
                    g.camHitY = y;
                    g.camHitZ = z;
                }
            }
            if ((hitStopOn || squashOn) && singlePlayer() && (k == GoreState.CUT || (k == GoreState.BLUNT && att.isCriticalHit()))) {
                if (hitStopOn) stopUntil = GoreCore.clock() + 0.05f;
                if (squashOn && GoreModel.wanted && near(v.getX(), v.getY(), 12f)) {
                    GoreState g = GoreState.of(v);
                    if (g != null) {
                        g.squashPart = part;
                        g.squashAt = GoreCore.clock();
                        g.version++;
                    }
                }
            }
        }
    }

    @Override
    public void death(IsoGameCharacter v, IsoGameCharacter killer, GoreState g, int taken, int cutBefore, int burst, int weapon, int part, boolean gory) {
        if (!near(v.getX(), v.getY(), RANGE)) return;
        float dx = 0f, dy = 0f;
        if (killer != null) {
            dx = v.getX() - killer.getX();
            dy = v.getY() - killer.getY();
            float l = (float) Math.sqrt(dx * dx + dy * dy);
            if (l > 1e-4f) {
                dx /= l;
                dy /= l;
            }
        }
        float x = v.getX(), y = v.getY(), z = v.getZ();
        if (weapon == GoreCore.W_BLAST && GoreCore.clock() - GoreCore.blastAt < 1.5f) {
            float bx = x - GoreCore.blastX, by = y - GoreCore.blastY, bl = (float) Math.sqrt(bx * bx + by * by);
            if (bl > 0.05f) {
                dx = bx / bl;
                dy = by / bl;
            } else {
                double a = Math.random() * Math.PI * 2;
                dx = (float) Math.cos(a);
                dy = (float) Math.sin(a);
            }
        }
        // The head's height: standing for a shot, at the floor for a zombie finished off lying down
        float hz = v.isOnFloor() ? 0.06f : 0.6f;
        if (burst == 3) {
            spray(x, y, z + 0.35f, dx, dy, 2.6f, 2.4f);
            jet(x, y, z + 0.35f, dx, dy, 10, 0.8f, 2.6f, 1.6f, 0.45f);
            mist(x, y, z + 0.4f, 5);
            gibs(x, y, z + 0.35f, 10, 2.4f);
        }
        if (burst == 1) {
            spray(x, y, z + hz, dx, dy, 2.4f, 1.6f);
            mist(x + dx * 0.15f, y + dy * 0.15f, z + hz, 7);
            gibs(x, y, z + hz, 6, 1.9f);
            brains(x + dx * 0.1f, y + dy * 0.1f, z + hz, 9, 1.8f);
        } else if (burst == 2) {
            spray(x, y, z + hz, dx, dy, 1.9f, 4.5f);
            gibs(x, y, z + hz, 5, 1.0f);
            brains(x, y, z + hz, 7, 1.0f);
            spurt(v, hz, 3f);
        }
        if (taken != 0) {
            if (burst != 1) severedParts(v, taken, cutBefore, burst == 3 ? dx * 2.4f : dx, burst == 3 ? dy * 2.4f : dy);
            spurt(v, (taken & GoreState.HEAD) != 0 ? 0.55f : 0.4f, 3.5f + 3f * rnd());
            spray(x, y, z + 0.45f, dx, dy, 1.5f, 1.4f);
        }
        if (g.slice != 0) {
            spray(x, y, z + 0.4f, dx, dy, 2f, 2.5f);
            gibs(x, y, z + 0.4f, 5, 1.2f);
        }
        if (gory) pool(x, y, z, 0.22f + 0.05f * Math.min(4, g.count) + (taken != 0 || g.slice != 0 || g.crush ? 0.15f : 0f));
        if (flingOn && GoreMap.live()) {
            boolean big = burst != 0 || taken != 0 || g.slice != 0;
            killSpatter(x, y, z, dx, dy, big, big || gory ? 1f : 0.55f);
        }
        if (killCamOn && gory && killer instanceof IsoPlayer p && p.isLocalPlayer() && singlePlayer()
            && (burst != 0 || taken != 0 || g.slice != 0 || (weapon == GoreCore.W_GUN && part == GoreCore.P_HEAD && g.lastPart == part))) {
            GoreKillCam.start(v, p, g, part);
        }
        if (killer instanceof IsoPlayer p && p.isLocalPlayer() && lensOn && weapon != GoreCore.W_GUN && weapon != GoreCore.W_SHOTGUN) {
            float ddx = killer.getX() - x, ddy = killer.getY() - y;
            if (ddx * ddx + ddy * ddy < 1.6f * 1.6f && (taken != 0 || burst != 0 || rnd() < 0.25f)) {
                lens = Math.min(1f, lens + 0.55f);
                lensSeed = rnd() * 100f;
                lensAt = clock;
            }
        }
    }

    @Override
    public void severed(IsoGameCharacter v, int limbs, int cutBefore) {
        if (!near(v.getX(), v.getY(), RANGE)) return;
        float z = v.getZ() + ((limbs & (GoreState.LEGS_L | GoreState.LEGS_R)) != 0 ? 0.15f : 0.42f);
        severedParts(v, limbs, cutBefore, rnd() - 0.5f, rnd() - 0.5f);
        spray(v.getX(), v.getY(), z, 0f, 0f, 1.3f, 6.3f);
        spurt(v, z - v.getZ(), 4f);
    }

    // Blood on the glass of the car that did it
    private static final Map<BaseVehicle, float[]> glass = new IdentityHashMap<>();

    @Override
    public void vehicleHit(IsoZombie z, float speed) {
        if (!near(z.getX(), z.getY(), RANGE)) return;
        spray(z.getX(), z.getY(), z.getZ() + 0.35f, 0f, 0f, Math.min(2f, speed / 30f), 6.3f);
        if (!vehicleOn) return;
        IsoCell cell = IsoWorld.instance.currentCell;
        BaseVehicle best = null;
        float bd = 16f;
        for (BaseVehicle v : cell.getVehicles()) {
            float dx = v.getX() - z.getX(), dy = v.getY() - z.getY(), d = dx * dx + dy * dy;
            if (d < bd) {
                bd = d;
                best = v;
            }
        }
        if (best == null) return;
        float[] s = glass.computeIfAbsent(best, k -> new float[] {0f, rnd() * 50f});
        s[0] = Math.min(1f, s[0] + 0.15f + speed / 120f);
        if (tracksOn) tyres.put(best, new float[] {10f});
    }

    @Override
    public void corpse(IsoDeadBody body, GoreState g) {
    }

    @Override
    public void fed(Object body, GoreState g) {
        if (body instanceof IsoDeadBody b) {
            try {
                zombie.core.skinnedmodel.DeadBodyAtlas.instance.invalidateBodyTexture(b.getAtlasTexture(), b);
            } catch (Throwable ignored) {
            }
            if (near(b.getX(), b.getY(), RANGE)) {
                spray(b.getX(), b.getY(), b.getZ() + 0.1f, 0f, 0f, 0.4f, 6.3f);
                pool(b.getX(), b.getY(), b.getZ(), 0.7f);
            }
        }
    }

    @Override
    public boolean combatGiblet(float x, float y, float z, float dx, float dy) {
        if (!gibsOn || !near(x, y, RANGE)) return false;
        int frame = IsoCamera.frameState.frameCount;
        if (frame != combatGibletFrame) {
            combatGibletFrame = frame;
            combatGiblets = 0;
        }
        if (combatGiblets < 4 && compactGiblet(x, y, z, dx, dy)) combatGiblets++;
        return true;
    }

    @Override
    public boolean giblet(zombie.iso.objects.IsoZombieGiblets gib) {
        if (!gibsOn || !near(gib.getX(), gib.getY(), RANGE)) return false;
        return compactGiblet(gib.getX(), gib.getY(), gib.getZ(), gib.velX, gib.velY);
    }

    private static boolean compactGiblet(float x, float y, float z, float dx, float dy) {
        float speed = (float) Math.sqrt(dx * dx + dy * dy);
        float scale = Math.min(0.65f, 0.8f / Math.max(speed, 0.01f));
        return add(rnd() < 0.2f ? BONE : GIB, x, y, z, dx * scale, dy * scale, 0.20f + 0.38f * rnd(), 40f,
            0.7f + 0.4f * rnd()) >= 0;
    }

    // Feel: hit-stop and kill cam (single player only), lens blood
    private static float stopUntil = -1f;
    static volatile float lens, lensSeed, lensAt;

    @Override
    public float timeScale() {
        if (!singlePlayer() || (!hitStopOn && !killCamOn)) return 1f;
        if (hitStopOn && GoreCore.clock() < stopUntil) return 0.08f;
        if (!killCamOn || !GoreKillCam.active()) return 1f;
        float left = GoreKillCam.remaining();
        return 1f - 0.7f * Math.min(1f, left / 0.2f);
    }

    /** Lens blood for the screen pass: amount, seed, palette, 1 = live. */
    static float[] lensUniform() {
        float a = lensOn ? lens : 0f;
        return new float[] {a, lensSeed, palette, a > 0.003f ? 1f : 0f};
    }

    // Frame: called at the end of the game's rain splash pass per level (RainRunoff's hook)

    public static void render(int player, int z) {
        try {
            int f = IsoCamera.frameState.frameCount;
            if (f != lastFrame) {
                lastFrame = f;
                long now = System.nanoTime();
                float dt = lastNs == 0 ? 0f : Math.min(0.1f, (now - lastNs) / 1e9f);
                lastNs = now;
                clock = GoreCore.clock();
                if (zombie.GameTime.isGamePaused()) dt = 0f;
                // Particles follow game time (slow motion slows them too)
                float gdt = dt * timeScaleNow();
                if (activeParts > 0) checkParts(IsoWorld.instance == null ? null : IsoWorld.instance.currentCell, now);
                update(gdt);
                if (GoreDetached.hasWork()) GoreDetached.bake();
                if (dt > 0f) tick(dt);
            }
            if (count > 0) draw(player, z);
            if (killCamOn && GoreKillCam.active()) GoreKillCam.draw(player, z);
        } catch (Throwable t) {
            if (problem == null) {
                problem = t.toString();
                PZOLogger.warn("[PZOE gore] fx: " + t);
            }
        }
    }

    private static float timeScaleNow() {
        return INSTANCE.timeScale();
    }

    private static void update(float dt) {
        if (dt <= 0f) return;
        frameDt = dt;
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) {
            if (activeParts > 0) clearParts();
            count = 0;
            return;
        }
        float fresh = 1f;
        for (int i = 0; i < count; i++) {
            age[i] += dt;
            if (age[i] > life[i]) {
                if (partSlot[i] != 0) GoreMap.blob(px[i], py[i], (int) ground[i], kind[i] >= ARM ? 0.14f : 0.07f, 0.3f, 0.5f);
                remove(i--);
                continue;
            }
            int k = kind[i];
            if (k == FLY) {
                float t = age[i] * (3f + size[i]) + size[i] * 10f;
                px[i] = vx[i] + (float) Math.cos(t) * 0.25f * (0.6f + 0.4f * (float) Math.sin(t * 0.37f));
                py[i] = vy[i] + (float) Math.sin(t * 1.3f) * 0.25f;
                pz[i] = vz[i] + 0.08f + 0.05f * (float) Math.sin(t * 2.1f);
                continue;
            }
            if (k == MIST) {
                px[i] += vx[i] * dt;
                py[i] += vy[i] * dt;
                size[i] += dt * 1.5f;
                continue;
            }
            if (resting[i] != 0) continue;
            float ox = px[i], oy = py[i];
            vz[i] -= GRAVITY * dt;
            px[i] += vx[i] * dt;
            py[i] += vy[i] * dt;
            pz[i] += vz[i] * dt;
            int lvl = (int) ground[i];
            // Crossing into the next square: a wall in the way stops it and takes the mark
            int sx0 = (int) Math.floor(ox), sy0 = (int) Math.floor(oy), sx1 = (int) Math.floor(px[i]), sy1 = (int) Math.floor(py[i]);
            if (sx0 != sx1 || sy0 != sy1) {
                int slot = partSlot[i] - 1;
                if ((pz[i] > lvl || slot >= 0) && hitWall(cell, i, sx0, sy0, sx1, sy1, ox, oy, lvl)) {
                    if (slot < 0) {
                        remove(i--);
                        continue;
                    }
                    px[i] = ox;
                    py[i] = oy;
                    vx[i] = vy[i] = 0f;
                } else if (slot >= 0 && ((sx0 >> 3) != (sx1 >> 3) || (sy0 >> 3) != (sy1 >> 3))) {
                    IsoChunk chunk = cell.getChunk(sx1 >> 3, sy1 >> 3);
                    int loadId = partLoadId(chunk);
                    if (loadId < Short.MIN_VALUE) {
                        remove(i--);
                        continue;
                    }
                    partChunk[slot] = chunk;
                    partChunkId[slot] = loadId;
                }
            }
            if (pz[i] <= lvl) {
                // A part that goes over an open edge drops to the level below
                if (partSlot[i] != 0 && lvl > 0) {
                    IsoGridSquare under = cell.getGridSquare((int) Math.floor(px[i]), (int) Math.floor(py[i]), lvl);
                    if (under == null || !under.isSolidFloor()) {
                        ground[i] = lvl - 1;
                        continue;
                    }
                }
                pz[i] = lvl;
                land(cell, i, lvl, fresh);
                if (isDrop(k)) {
                    remove(i--);
                    continue;
                }
            }
        }
    }

    private static final ArrayList<float[]> runs = new ArrayList<>();

    private static void wallMark(float along, int row, float h, int lvl, int face, float radius, float dropSize) {
        GoreMap.wall(along, row, h, lvl, face, radius);
        if (dropSize > 0.55f && runs.size() < 48 && h > 0.2f && rnd() < 0.45f) {
            runs.add(new float[] {along + (rnd() - 0.5f) * 0.02f, row, h, lvl, face, radius * 0.8f, clock + 0.3f});
        }
    }

    private static void tickRuns() {
        for (Iterator<float[]> it = runs.iterator(); it.hasNext(); ) {
            float[] r = it.next();
            if (clock < r[6]) continue;
            r[2] -= 0.06f + 0.03f * rnd();
            r[5] *= 0.85f;
            int row = (int) r[1], lvl = (int) r[3], face = (int) r[4];
            if (r[2] < 0.13f) {
                // At the bottom it meets the floor
                float x = face == 0 ? r[0] : row + 0.06f, y = face == 0 ? row + 0.06f : r[0];
                GoreMap.blob(x, y, lvl, 0.05f, 1f, 0.35f);
                it.remove();
                continue;
            }
            GoreMap.wall(r[0], row, r[2], lvl, face, Math.max(0.03f, r[5]));
            r[6] = clock + 0.3f + 0.2f * rnd();
        }
    }

    private static boolean wallPatterns() {
        return flingOn || patternsOn || wallRunsOn;
    }

    // A drop meeting a wall face: oblique hits spread into a longer scatter along their flight
    private static void wallHit(int i, float along, int row, float h, int lvl, int face) {
        if (!wallPatterns()) {
            wallMark(along, row, h, lvl, face, 0.035f + 0.036f * size[i], size[i]);
            return;
        }
        float va = face == 0 ? vx[i] : vy[i], vn = face == 0 ? vy[i] : vx[i], vu = vz[i];
        float speed = (float) Math.sqrt(va * va + vn * vn + vu * vu);
        float square = Math.abs(vn) / Math.max(speed, 1e-3f);
        GoreMap.wallSpatter(along, row, h, lvl, face, va, vu, 0.03f + 0.025f * size[i], 0.05f + 0.12f * (1f - square),
            0.12f, (wallRunsOn ? 0.25f : 0.03f) * size[i], (int) (rnd() * 256f));
    }

    private static boolean hitWall(IsoCell cell, int i, int sx0, int sy0, int sx1, int sy1, float ox, float oy, int lvl) {
        float h = pz[i] - lvl;
        if (h > 0.98f) return false;
        // North edge of the square entered from above (y grows) or left (y shrinks), west edge likewise
        if (sy1 != sy0) {
            int row = Math.max(sy0, sy1);
            IsoGridSquare sq = cell.getGridSquare(sx0, row, lvl);
            if (sq != null && sq.getWall(true) != null) {
                if (isDrop(kind[i])) wallHit(i, ox, row, h, lvl, 0);
                return isDrop(kind[i]) || partSlot[i] != 0;
            }
        }
        if (sx1 != sx0) {
            int col = Math.max(sx0, sx1);
            IsoGridSquare sq = cell.getGridSquare(col, sy0, lvl);
            if (sq != null && sq.getWall(false) != null) {
                if (isDrop(kind[i])) wallHit(i, oy, col, h, lvl, 1);
                return isDrop(kind[i]) || partSlot[i] != 0;
            }
        }
        return false;
    }

    private static void land(IsoCell cell, int i, int lvl, float fresh) {
        int k = kind[i];
        if (isDrop(k)) {
            if (GoreMap.live()) {
                float speed = (float) Math.sqrt(vx[i] * vx[i] + vy[i] * vy[i]);
                float r = 0.035f + 0.03f * size[i];
                float length = speed > 0.9f ? r * (1f + speed * 0.25f) : r;
                if (patternsOn && kind[i] == DROP && GoreMap.splash(px[i], py[i], lvl, vx[i], vy[i], r, (int) (rnd() * 256f))) return;
                if (!GoreMap.deposit(px[i], py[i], lvl, vx[i], vy[i], length, r, 0.2f)) {
                    GoreMap.blob(px[i], py[i], lvl, r, fresh, 0.2f);
                }
            } else if (Math.random() < 0.2) {
                IsoGridSquare sq = cell.getGridSquare((int) Math.floor(px[i]), (int) Math.floor(py[i]), lvl);
                if (sq != null && sq.getChunk() != null) sq.getChunk().addBloodSplat(px[i], py[i], lvl, zombie.core.random.Rand.Next(8));
            }
            return;
        }
        int slot = partSlot[i] - 1;
        boolean canBounce = slot < 0 ? age[i] < 2f : partBounces[slot] < PART_BOUNCES;
        if (canBounce && Math.abs(vz[i]) > (slot < 0 ? 0.8f : 0.35f) && vz[i] < 0f) {
            if (slot >= 0) {
                partBounces[slot]++;
                vz[i] = -vz[i] * 0.38f;
                vx[i] *= 0.7f;
                vy[i] *= 0.7f;
                GoreMap.blob(px[i], py[i], lvl, 0.04f, fresh, 0.35f);
            } else {
                vz[i] = -vz[i] * 0.25f;
                vx[i] *= 0.45f;
                vy[i] *= 0.45f;
                GoreMap.blob(px[i], py[i], lvl, 0.05f, fresh, 0.5f);
            }
            pz[i] = lvl + 0.001f;
            return;
        }
        if (slot >= 0) {
            // Slide on the floor until friction stops it
            float speed = (float) Math.sqrt(vx[i] * vx[i] + vy[i] * vy[i]);
            if (speed > 0.12f) {
                float keep = Math.max(0f, 1f - 4.5f * frameDt);
                vx[i] *= keep;
                vy[i] *= keep;
                vz[i] = 0f;
                pz[i] = lvl;
                if (rnd() < 0.15f) GoreMap.dropStreak(px[i], py[i], lvl, vx[i], vy[i], 0.06f, 0.03f, 0.5f, fresh);
                return;
            }
        }
        if (slot >= 0) partAngle[slot] = (byte) GoreParts.angle(partAngle[slot], age[i]);
        resting[i] = 1;
        vx[i] = vy[i] = vz[i] = 0f;
        float stain = k >= ARM ? 0.19f : 0.08f;
        if (!GoreMap.deposit(px[i], py[i], lvl, 0f, 0f, stain, stain, 0.7f)) {
            GoreMap.blob(px[i], py[i], lvl, stain, fresh, 0.7f);
        }
    }

    private static float charTimer;

    // 4 Hz: burning zombies char, resting parts get kicked by whoever walks through them
    private static void slowParts(float dt) {
        if (GoreCore.charLook) {
            var burning = zombie.iso.objects.IsoFireManager.CharactersOnFire_Stack;
            for (int i = 0, n = Math.min(64, burning.size()); i < n; i++) {
                IsoGameCharacter c = burning.get(i);
                if (!(c instanceof IsoZombie) || !near(c.getX(), c.getY(), RANGE)) continue;
                GoreState g = GoreState.make(c);
                int before = Math.round(g.charred * 4f);
                g.charred = Math.min(0.9f, g.charred + dt / 40f);
                g.burningAt = GoreCore.clock();
                g.lastSeen = g.burningAt;
                if (Math.round(g.charred * 4f) != before) g.version++;
            }
        }
        if (activeParts == 0) return;
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        for (int slot = 0; slot < MAX_PARTS; slot++) {
            int i = partParticle[slot] - 1;
            if (i < 0 || resting[i] == 0 || clock - partKickAt[slot] < 1f) continue;
            IsoGridSquare sq = cell.getGridSquare((int) Math.floor(px[i]), (int) Math.floor(py[i]), (int) ground[i]);
            if (sq == null) continue;
            var moving = sq.getMovingObjects();
            for (int m = 0; m < moving.size(); m++) {
                if (!(moving.get(m) instanceof IsoGameCharacter c) || c.isDead() || c.isOnFloor()) continue;
                float mx = c.getX() - c.getLastX(), my = c.getY() - c.getLastY();
                float ddx = px[i] - c.getX(), ddy = py[i] - c.getY();
                if (mx * mx + my * my < 1e-6f || ddx * ddx + ddy * ddy > 0.16f) continue;
                var f = c.getForwardDirection();
                float kick = 0.6f + 0.5f * rnd();
                vx[i] = f.x * kick + (rnd() - 0.5f) * 0.3f;
                vy[i] = f.y * kick + (rnd() - 0.5f) * 0.3f;
                vz[i] = 0.3f + 0.2f * rnd();
                pz[i] = ground[i] + 0.01f;
                resting[i] = 0;
                partBounces[slot] = PART_BOUNCES - 1;
                partKickAt[slot] = clock;
                partAngle[slot] = (byte) ((partAngle[slot] - (int) (age[i] * 23f)) & (GoreParts.TUMBLE_STEPS - 1));
                break;
            }
        }
    }

    private static void remove(int i) {
        int slot = partSlot[i] - 1;
        if (slot >= 0) {
            partParticle[slot] = 0;
            partChunk[slot] = null;
            GoreDetached.release(partCapture[slot]);
            partCapture[slot] = null;
            if (partDetailed[slot]) detailedParts--;
            if (--activeParts == 0) {
                partCell = null;
                nextPartCleanup = 0;
            }
        }
        int j = --count;
        if (i == j) {
            partSlot[i] = 0;
            return;
        }
        px[i] = px[j];
        py[i] = py[j];
        pz[i] = pz[j];
        vx[i] = vx[j];
        vy[i] = vy[j];
        vz[i] = vz[j];
        age[i] = age[j];
        life[i] = life[j];
        size[i] = size[j];
        ground[i] = ground[j];
        kind[i] = kind[j];
        resting[i] = resting[j];
        partSlot[i] = partSlot[j];
        partSlot[j] = 0;
        if (partSlot[i] != 0) partParticle[partSlot[i] - 1] = i + 1;
    }

    // Everything that isn't a particle: spurts, pools, tracks, weapons, glass, flies, rot, player wounds, ragdolls

    private static void tick(float dt) {
        if (lens > 0f) lens = Math.max(0f, lens - dt / 6f);
        if (!runs.isEmpty()) tickRuns();
        charTimer += dt;
        if (charTimer >= 0.25f) {
            if (GoreCore.charLook || activeParts > 0) slowParts(charTimer);
            charTimer = 0f;
        }
        for (Iterator<Spurt> it = spurts.iterator(); it.hasNext(); ) {
            Spurt s = it.next();
            if (clock > s.until || s.chr == null) {
                it.remove();
                continue;
            }
            if (clock >= s.next) {
                // A beat: a stream on a slowly wandering line, weaker each time
                s.next = clock + 0.55f;
                float pressure = 0.35f + 0.65f * Math.max(0f, (s.until - clock) / Math.max(0.1f, s.total));
                float h = s.chr.isDead() || s.chr.isOnFloor() ? 0.06f : s.h;
                float wob = (rnd() - 0.5f) * 0.35f, c = (float) Math.cos(wob), sn = (float) Math.sin(wob);
                float nx = s.dirX * c - s.dirY * sn, ny = s.dirX * sn + s.dirY * c;
                s.dirX = nx;
                s.dirY = ny;
                jet(s.chr.getX() + nx * 0.08f, s.chr.getY() + ny * 0.08f, s.chr.getZ() + h, nx, ny, 7,
                    0.35f * pressure, 1.5f * pressure, 0.12f, 0.25f + 0.2f * pressure);
            }
        }
        for (Iterator<Pool> it = pools.iterator(); it.hasNext(); ) {
            Pool p = it.next();
            if (clock - p.last < 1.5f) continue;
            p.last = clock;
            float t = Math.min(1f, (clock - p.start) / 90f);
            float r = p.max * (float) Math.sqrt(Math.max(0.05f, t));
            boolean stored = r >= 0.09f && (varietyOn ? GoreMap.lobedPool(p.x, p.y, p.lvl, r, p.seed)
                : GoreMap.deposit(p.x, p.y, p.lvl, 0f, 0f, r, r, 0.9f));
            if (rivuletsOn && !p.trickled && t > 0.3f && p.max >= 0.25f && GoreMap.live()) trickles(p);
            if (t >= 1f) {
                if (!stored) {
                    IsoGridSquare sq = IsoWorld.instance.currentCell.getGridSquare((int) Math.floor(p.x), (int) Math.floor(p.y), p.lvl);
                    if (sq != null && sq.getChunk() != null) sq.getChunk().addBloodSplat(p.x, p.y, p.lvl, 16 + zombie.core.random.Rand.Next(4));
                }
                it.remove();
            } else if (!stored) {
                GoreMap.blob(p.x, p.y, p.lvl, r, 1f, 0.9f);
            }
        }
        rivuletTimer += dt;
        if (rivuletTimer >= 0.25f) {
            float rdt = rivuletTimer;
            rivuletTimer = 0f;
            if (!rivulets.isEmpty()) tickRivulets(rdt);
            if (varietyOn && GoreMap.live()) handprints();
        }
        trackTimer += dt;
        if (trackTimer >= 0.1f) {
            float tdt = trackTimer;
            trackTimer = 0f;
            if (tracksOn && GoreMap.live()) tracks(tdt);
            if (weaponOn) weapons(tdt);
            if (vehicleOn) vehicles(tdt);
        }
        slowTimer += dt;
        if (slowTimer >= 2f) {
            float sdt = slowTimer;
            slowTimer = 0f;
            if (decayOn || fliesOn || GoreCore.runoffLook) corpses();
            if (ragdollBreaks) ragdolls();
            GoreState.prune(clock, 60f);
            if (glass.size() > 64) glass.clear();
            if (walkers.size() > 400) walkers.clear();
        }
        pollTimer += dt;
        if (pollTimer >= 1f) {
            pollTimer = 0f;
            playerWounds();
        }
    }

    // Wounded zombies beating on a wall, door or window leave bloody hands on it, sometimes dragged down
    private static final Map<IsoZombie, Float> lastPrint = new IdentityHashMap<>();

    private static void handprints() {
        if (lastPrint.size() > 128) lastPrint.clear();
        for (Map.Entry<Object, GoreState> e : GoreState.all()) {
            if (!(e.getKey() instanceof IsoZombie z) || z.isDead() || !near(z.getX(), z.getY(), 20f)) continue;
            if (!(z.getThumpTarget() instanceof zombie.iso.IsoObject obj) || obj instanceof BaseVehicle) continue;
            Float last = lastPrint.get(z);
            if ((last != null && clock - last < 3f) || rnd() > 0.06f) continue;
            IsoGridSquare sq = obj.getSquare();
            if (sq == null) continue;
            boolean north;
            if (obj instanceof zombie.iso.objects.IsoDoor d) north = d.isNorth();
            else if (obj instanceof zombie.iso.objects.IsoWindow w) north = w.isNorth();
            else if (obj instanceof zombie.iso.objects.IsoThumpable t) north = t.isNorth();
            else if (obj instanceof zombie.iso.objects.IsoWindowFrame f) north = f.isNorth();
            else if (obj.getSprite() != null && (obj.getSprite().cutN || obj.getSprite().cutW)) north = obj.getSprite().cutN;
            else continue;
            if (sq.getWall(north) == null) continue;
            lastPrint.put(z, clock);
            float along = north ? Math.max(sq.getX() + 0.15f, Math.min(sq.getX() + 0.85f, z.getX() + (rnd() - 0.5f) * 0.3f))
                : Math.max(sq.getY() + 0.15f, Math.min(sq.getY() + 0.85f, z.getY() + (rnd() - 0.5f) * 0.3f));
            float drag = rnd() < 0.4f ? 0.1f + 0.25f * rnd() : 0f;
            GoreMap.handprint(along, north ? sq.getY() : sq.getX(), 0.45f + 0.3f * rnd(), sq.getZ(), north ? 0 : 1, drag,
                (int) (rnd() * 256f));
        }
    }

    // Bloody footprints, crawl and drag smears
    private static final Map<IsoGameCharacter, float[]> walkers = new IdentityHashMap<>();
    private static final Map<BaseVehicle, float[]> tyres = new IdentityHashMap<>();

    private static void tracks(float dt) {
        IsoCell cell = IsoWorld.instance.currentCell;
        for (zombie.iso.IsoMovingObject o : cell.getObjectList()) {
            if (!(o instanceof IsoGameCharacter c) || c.isDead() || !near(c.getX(), c.getY(), 25f)) continue;
            int lvl = (int) Math.floor(c.getZ() + 0.02f);
            if (lvl < 0 || lvl > 3 || c.getVehicle() != null) continue;
            float x = c.getX(), y = c.getY();
            float[] s = walkers.get(c);
            if (s == null) {
                walkers.put(c, s = new float[] {x, y, 0f, 0f, 1f, -10f});
                continue;
            }
            float fr = GoreMap.freshAt((int) Math.floor(x), (int) Math.floor(y), lvl);
            if (fr > 0.3f) s[3] = Math.max(s[3], 6f + 6f * fr);
            float dx = x - s[0], dy = y - s[1];
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d < 1e-4f) continue;
            s[0] = x;
            s[1] = y;
            if (d > 2f) continue;
            boolean crawl = c instanceof IsoZombie z && z.isCrawling();
            boolean dragged = c instanceof IsoZombie z2 && z2.isReanimatedForGrappleOnly();
            GoreState g = GoreState.of(c);
            if ((crawl && g != null && (g.count > 0 || g.cut != 0)) || dragged) {
                s[2] += d;
                if (s[2] >= 0.22f) {
                    s[2] = 0f;
                    GoreMap.streak(x - dx * 0.5f, y - dy * 0.5f, lvl, dx, dy, 0.22f, dragged ? 0.16f : 0.12f, 0.65f, 0.8f);
                }
                continue;
            }
            // Running into fresh blood: the foot slides and leaves a long smear instead of a print
            if (varietyOn && fr > 0.5f && d / Math.max(dt, 0.01f) > 2.2f && clock - s[5] > 1.5f && rnd() < 0.35f) {
                s[5] = clock;
                GoreMap.deposit(x - dx * 0.5f, y - dy * 0.5f, lvl, dx, dy, 0.3f, 0.07f, 0.3f);
                s[3] = Math.max(0f, s[3] - 2f);
                continue;
            }
            if (s[3] <= 0f) continue;
            s[2] += d;
            if (s[2] >= 0.42f) {
                s[2] = 0f;
                s[4] = -s[4];
                float nx = dx / d, ny = dy / d;
                float side = 0.07f * s[4];
                GoreMap.streak(x - ny * side, y + nx * side, lvl, nx, ny, 0.09f, 0.045f, Math.min(1f, 0.35f + s[3] / 12f), 0.55f);
                s[3] -= 1f;
            }
        }
        for (Iterator<Map.Entry<IsoGameCharacter, float[]>> it = walkers.entrySet().iterator(); it.hasNext(); ) {
            IsoGameCharacter c = it.next().getKey();
            if (c.getCurrentSquare() == null || c.isDead()) it.remove();
        }
        // Red tyre tracks out of fresh blood
        org.joml.Vector3f fwd = new org.joml.Vector3f();
        for (BaseVehicle v : cell.getVehicles()) {
            if (!near(v.getX(), v.getY(), 25f)) continue;
            float kmh = Math.abs(v.getCurrentSpeedKmHour());
            int lvl = (int) Math.floor(v.getZ() + 0.02f);
            if (kmh < 2f || lvl < 0 || lvl > 3) continue;
            v.getForwardVector(fwd);
            float fx = fwd.x, fy = fwd.z, l = (float) Math.sqrt(fx * fx + fy * fy);
            if (l < 1e-4f) continue;
            fx /= l;
            fy /= l;
            float[] t = tyres.get(v);
            // Any wheel through fresh blood, not just the middle of the car
            float fr = 0f;
            for (int w = 0; w < 4; w++) {
                float along = (w & 1) == 0 ? 1.2f : -1.2f, side = (w & 2) == 0 ? 0.8f : -0.8f;
                float wx = v.getX() + fx * along - fy * side, wy = v.getY() + fy * along + fx * side;
                fr = Math.max(fr, GoreMap.freshAt((int) Math.floor(wx), (int) Math.floor(wy), lvl));
            }
            if (fr > 0.3f) tyres.put(v, t = new float[] {12f});
            if (t == null || t[0] <= 0f) continue;
            float step = kmh / 3.6f * dt;
            t[0] -= step;
            for (int side = -1; side <= 1; side += 2) {
                float wx = v.getX() - fx * 1.2f - fy * 0.8f * side, wy = v.getY() - fy * 1.2f + fx * 0.8f * side;
                GoreMap.streak(wx, wy, lvl, fx, fy, Math.max(0.15f, step * 0.6f), 0.09f, Math.min(1f, t[0] / 8f), 0.6f);
            }
        }
    }

    // Dripping weapons after a kill; rain rinses the player's weapon
    private static float dripTimer;

    private static void weapons(float dt) {
        float rain = rainNow();
        for (int i = 0; i < IsoPlayer.numPlayers; i++) {
            IsoPlayer p = IsoPlayer.players[i];
            if (p == null || p.isDead()) continue;
            if (!(p.getPrimaryHandItem() instanceof zombie.inventory.types.HandWeapon w)) continue;
            float bl = w.getBloodLevel();
            if (bl <= 0.01f) continue;
            if (rain > 0.1f && p.isOutside()) w.setBloodLevel(Math.max(0f, bl - dt * rain / 180f));
            dripTimer += dt;
            if (clock - lastPlayerHit < 6f && bl > 0.15f && dripTimer >= 0.35f) {
                dripTimer = 0f;
                zombie.iso.Vector2 f = p.getForwardDirection();
                add(WEAPON_DROP, p.getX() + f.x * 0.35f, p.getY() + f.y * 0.35f, p.getZ() + 0.22f, 0f, 0f, 0f, 2f, 0.35f);
            }
        }
    }

    // Windscreen blood: rain and the wipers (engine running in rain) clear it slowly
    private static void vehicles(float dt) {
        float rain = rainNow();
        for (Iterator<Map.Entry<BaseVehicle, float[]>> it = glass.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<BaseVehicle, float[]> e = it.next();
            BaseVehicle v = e.getKey();
            float[] s = e.getValue();
            IsoGridSquare sq = v.getSquare();
            boolean out = sq != null && sq.isOutside();
            if (out && rain > 0.05f) s[0] -= dt * rain * (v.isEngineRunning() ? 1f / 20f : 1f / 90f);
            if (s[0] <= 0f || sq == null) it.remove();
        }
    }

    /** Main thread: a vehicle's windscreen blood (0..1) and its splatter seed, for GoreModel. */
    static float[] glassOf(BaseVehicle v) {
        return vehicleOn ? glass.get(v) : null;
    }

    // Flies on old bodies, rot refresh
    private static final Map<IsoDeadBody, float[]> flies = new IdentityHashMap<>();

    private static void corpses() {
        double hours = GoreMap.hours();
        ArrayList<IsoDeadBody> list = new ArrayList<>(GoreAtlas.seen.keySet());
        for (IsoDeadBody b : list) {
            if (b == null || b.getSquare() == null || !near(b.getX(), b.getY(), 20f)) continue;
            float dtH = b.getDeathTime();
            double age = dtH < 0f ? 0 : hours - dtH;
            GoreState g = GoreState.of(b);
            float decay = GoreAtlas.decayOf(b, hours);
            if (g == null && GoreState.decayStage(decay) > 0) g = GoreState.make(b);
            if (g != null && GoreAtlas.updateStages(g, decay, GoreCore.runoffLook ? hours : Double.POSITIVE_INFINITY)) GoreAtlas.refreshTexture(b);
            if (fliesOn && quality >= 2 && age > 12.0) {
                float[] f = flies.get(b);
                if (f == null || clock > f[0]) {
                    flies.put(b, new float[] {clock + 18f});
                    int n = age > 72.0 ? 9 : 5;
                    for (int i = 0; i < n; i++) {
                        int j = add(FLY, b.getX(), b.getY(), b.getZ(), b.getX() + (rnd() - 0.5f) * 0.5f, b.getY() + (rnd() - 0.5f) * 0.5f,
                            b.getZ(), 19f, rnd() * 3f);
                        if (j < 0) break;
                    }
                }
            }
        }
        if (flies.size() > 128) flies.clear();
    }

    // Ragdolls: a limb that's gone stops pulling on the body (the game's own joint break, off in vanilla)
    private static final Map<IsoGameCharacter, int[]> broken = new IdentityHashMap<>();
    private static final int[][] JOINT = {{GoreState.HEAD, 1}, {GoreState.ARM_L_UP, 6}, {GoreState.ARM_L_LOW, 7}, {GoreState.ARM_R_UP, 8},
        {GoreState.ARM_R_LOW, 9}, {GoreState.LEG_L_UP, 2}, {GoreState.LEG_L_LOW, 3}, {GoreState.LEG_R_UP, 4}, {GoreState.LEG_R_LOW, 5}};

    private static void ragdolls() {
        for (Map.Entry<Object, GoreState> e : GoreState.all()) {
            if (!(e.getKey() instanceof IsoGameCharacter c) || e.getValue().cut == 0) continue;
            try {
                if (!c.isRagdollSimulationActive()) continue;
                int[] done = broken.computeIfAbsent(c, k -> new int[1]);
                int cut = e.getValue().cut;
                for (int[] j : JOINT) {
                    if ((cut & j[0]) == 0 || (done[0] & j[0]) != 0) continue;
                    // The upper joint already freed the whole limb
                    if (j[0] == GoreState.ARM_L_LOW && (cut & GoreState.ARM_L_UP) != 0) continue;
                    if (j[0] == GoreState.ARM_R_LOW && (cut & GoreState.ARM_R_UP) != 0) continue;
                    if (j[0] == GoreState.LEG_L_LOW && (cut & GoreState.LEG_L_UP) != 0) continue;
                    if (j[0] == GoreState.LEG_R_LOW && (cut & GoreState.LEG_R_UP) != 0) continue;
                    zombie.core.physics.Bullet.detachConstraint(c.getID(), j[1]);
                    done[0] |= j[0];
                }
            } catch (Throwable ignored) {
            }
        }
        if (broken.size() > 256) broken.clear();
    }

    // Player wounds from the body damage the health panel shows; healed deep wounds leave scars (saved on the player)
    private static final Map<IsoPlayer, String> lastWoundSig = new IdentityHashMap<>();

    private static void playerWounds() {
        for (int i = 0; i < IsoPlayer.numPlayers; i++) {
            IsoPlayer p = IsoPlayer.players[i];
            if (p == null || p.getBodyDamage() == null) continue;
            if (!playerWoundsOn || p.isDead()) {
                GoreState g = GoreState.of(p);
                if (g != null && g.count > 0 && !p.isDead()) g.clearWounds();
                continue;
            }
            StringBuilder sig = new StringBuilder();
            ArrayList<int[]> list = new ArrayList<>();
            for (zombie.characters.BodyDamage.BodyPart bp : p.getBodyDamage().getBodyParts()) {
                int idx;
                try {
                    idx = zombie.characterTextures.BloodBodyPartType.valueOf(bp.getType().name()).index();
                } catch (RuntimeException ex) {
                    continue;
                }
                int k = -1;
                if (bp.bandaged()) k = GoreState.BANDAGE;
                else if (bp.bitten()) k = GoreState.BITE;
                else if (bp.deepWounded() || bp.isCut()) k = GoreState.CUT;
                else if (bp.haveBullet()) k = GoreState.BULLET;
                else if (bp.haveGlass()) k = GoreState.STAB;
                else if (bp.isBurnt()) k = GoreState.BURN;
                else if (bp.scratched()) k = GoreState.SCRATCH;
                if (k < 0) continue;
                list.add(new int[] {idx, k});
                sig.append(idx).append(':').append(k).append(',');
            }
            String scars = scarsOf(p, list);
            sig.append('|').append(scars);
            String s = sig.toString();
            if (s.equals(lastWoundSig.get(p))) continue;
            lastWoundSig.put(p, s);
            GoreState g = GoreState.make(p);
            g.clearWounds();
            for (int[] w : list) {
                if (g.count >= GoreState.MAX_WOUNDS) break;
                float h = ((w[0] * 2654435761L) >>> 8 & 0xFFFF) / 65535f;
                g.wound(w[0], w[1], 0.3f + 0.4f * h, h, w[1] == GoreState.SCRATCH ? 0.6f : w[1] == GoreState.BITE ? 0.55f : 0.7f);
            }
            if (!scars.isEmpty()) {
                for (String sc : scars.split(";")) {
                    if (g.count >= GoreState.MAX_WOUNDS || sc.isEmpty()) break;
                    String[] f = sc.split(",");
                    if (f.length < 2) continue;
                    try {
                        g.wound(Integer.parseInt(f[0]), GoreState.SCAR, 0.5f, Float.parseFloat(f[1]), 0.6f);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private static final Map<IsoPlayer, ArrayList<int[]>> lastDeep = new IdentityHashMap<>();

    // A bite or deep cut that was there and now isn't (healed, not just bandaged) becomes a scar
    private static String scarsOf(IsoPlayer p, ArrayList<int[]> now) {
        String saved = "";
        try {
            if (p.hasModData() && p.getModData().rawget("PZOE_GoreScars") instanceof String s) saved = s;
        } catch (Throwable ignored) {
        }
        ArrayList<int[]> before = lastDeep.get(p);
        ArrayList<int[]> deep = new ArrayList<>();
        for (int[] w : now) {
            if (w[1] == GoreState.BITE || w[1] == GoreState.CUT || w[1] == GoreState.BANDAGE) deep.add(w);
        }
        if (before != null) {
            StringBuilder add = new StringBuilder(saved);
            for (int[] b : before) {
                if (b[1] == GoreState.BANDAGE) continue;
                boolean still = false;
                for (int[] w : deep) still |= w[0] == b[0];
                if (!still) {
                    if (add.length() > 0) add.append(';');
                    add.append(b[0]).append(',').append(String.format(java.util.Locale.ROOT, "%.2f", rnd()));
                }
            }
            String s = add.toString();
            String[] parts = s.split(";");
            if (parts.length > 6) s = String.join(";", java.util.Arrays.copyOfRange(parts, parts.length - 6, parts.length));
            if (!s.equals(saved)) {
                p.getModData().rawset("PZOE_GoreScars", s);
                saved = s;
            }
        }
        lastDeep.put(p, deep);
        return saved;
    }

    // Drawing

    private static Texture texture(int k, int variant) {
        int idx = isDrop(k) ? 12 : k == BRAIN ? 11 : k == GIB && variant > 0 ? 7 + variant : k;
        Texture t = tex[idx];
        if (t == null) {
            t = Texture.getSharedTexture("media/textures/PZOE/" + TEX[idx] + ".png");
            tex[idx] = t;
        }
        return t;
    }

    private static boolean isDrop(int kind) { return kind == DROP || kind == WEAPON_DROP; }

    private static void draw(int player, int z) {
        if (!GameCompat.chunkRendererEnabled()) return;
        IsoCamera.FrameState fs = IsoCamera.frameState;
        if (fs.playerIndex != player) return;
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        int cx = (int) Math.floor(fs.camCharacterX), cy = (int) Math.floor(fs.camCharacterY);
        float scale = zombie.core.Core.tileScale;
        float[] pal = PAL[palette];
        boolean started = false;
        Texture partAtlas = activeParts == 0 ? null : GoreParts.readyAtlas();
        for (int i = 0; i < count; i++) {
            if ((int) Math.floor(pz[i] + 0.0001f) != z) continue;
            IsoGridSquare sq = cell.getGridSquare((int) Math.floor(px[i]), (int) Math.floor(py[i]), z);
            if (sq == null || !sq.isCouldSee(player)) continue;
            int k = kind[i], slot = partSlot[i] - 1;
            int tile = slot >= 0 && partAtlas != null ? partTile[slot] : -1;
            GoreDetached.Part capture = slot < 0 || !detailedGibsOn || quality < 2 || !GoreCore.dismemberLook || !GoreModel.wanted ? null : partCapture[slot];
            Texture captured = capture == null ? null : capture.image();
            Texture t = captured != null ? captured : tile >= 0 ? partAtlas : texture(k, k == GIB ? (i & 3) : 0);
            if (t == null || !t.isReady()) continue;
            float w = slot >= 0 ? 0f : t.getWidth() * scale;
            float h = slot >= 0 ? 0f : t.getHeight() * scale;
            float s = switch (k) {
                case DROP, WEAPON_DROP -> 0.18f + 0.12f * size[i];
                case MIST -> 0.9f * size[i];
                case GIB -> 0.55f * size[i];
                case BONE -> 0.5f * size[i];
                case BRAIN -> 0.28f * size[i];
                case FLY -> 0.5f;
                default -> 0.55f;
            };
            w *= s;
            h *= s;
            float x = IsoUtils.XToScreen(px[i], py[i], pz[i], 0) - fs.offX, y = IsoUtils.YToScreen(px[i], py[i], pz[i], 0) - fs.offY;
            ColorInfo light = sq.getLightInfo(player);
            if (light == null) continue;
            float r = 1f, g = 1f, b = 1f, a = 1f;
            if (isDrop(k) || k == MIST) {
                r = pal[0];
                g = pal[1];
                b = pal[2];
                a = k == MIST ? 0.17f * (1f - age[i] / life[i]) : 1f;
            } else if (k == GIB && palette != 0) {
                r = pal[0] * 1.8f + 0.1f;
                g = pal[1] * 1.8f + 0.05f;
                b = pal[2] * 1.8f + 0.05f;
            }
            // Resting pieces fade out at the end of their time
            if (life[i] - age[i] < 3f) a *= (life[i] - age[i]) / 3f;
            if (!started) {
                SpriteRenderer.instance.StartShader(0, player);
                zombie.IndieGL.enableDepthTest();
                zombie.IndieGL.glDepthFunc(515);
                zombie.IndieGL.glDepthMask(false);
                zombie.IndieGL.glBlendFunc(770, 771);
                started = true;
            }
            TextureDraw.nextZ = IsoDepthHelper.getSquareDepthData(cx, cy, px[i] + 0.1f, py[i] + 0.1f, pz[i]).depthStart * 2f - 1f;
            TextureDraw.nextChunkDepth = 0f;
            if (slot >= 0) {
                int angle = resting[i] != 0 ? partAngle[slot] : GoreParts.angle(partAngle[slot], age[i]);
                float roll = 1f;
                boolean flip = partFlipped[slot];
                if (resting[i] == 0) {
                    float c = (float) Math.cos(age[i] * 9.5f + slot);
                    roll = Math.max(0.3f, Math.abs(c));
                    if (c < 0f) flip = !flip;
                }
                if (captured != null) GoreParts.drawCaptured(captured, capture.crop(), angle, x, y, light, a, roll);
                else GoreParts.draw(t, tile, angle, flip, x, y, scale, light, a, roll);
                continue;
            }
            if (isDrop(k)) {
                // Project the flight direction and taper opacity from the drop toward the tail.
                float dx = vx[i] - vy[i];
                float dy = (vx[i] + vy[i]) * 0.5f - vz[i] * 3f;
                float speed = (float) Math.sqrt(dx * dx + dy * dy);
                if (speed < 1e-4f) {
                    dx = 0f;
                    dy = 1f;
                    speed = 1f;
                }
                float halfWidth = scale * (0.55f + 0.25f * size[i]);
                float length = scale * Math.min(4f, 1.3f + speed * 0.8f);
                float nx = -dy * halfWidth / speed, ny = dx * halfWidth / speed;
                float tx = x - dx * length / speed, ty = y - dy * length / speed;
                r *= light.r;
                g *= light.g;
                b *= light.b;
                SpriteRenderer.instance.render(t, tx - nx, ty - ny, x - nx, y - ny, x + nx, y + ny, tx + nx, ty + ny,
                    r, g, b, a * 0.35f, r, g, b, a, r, g, b, a, r, g, b, a * 0.35f, null);
                continue;
            }
            SpriteRenderer.instance.render(t, x - w * 0.5f, y - h * 0.5f, w, h, r * light.r, g * light.g, b * light.b, a, null);
        }
    }

    static String stateText() {
        return "goreParticles=" + count + ";goreSpurts=" + spurts.size() + ";gorePools=" + pools.size()
            + ";goreLens=" + Math.round(lens * 100) + (problem != null ? ";goreProblem=" + problem : "");
    }
}
