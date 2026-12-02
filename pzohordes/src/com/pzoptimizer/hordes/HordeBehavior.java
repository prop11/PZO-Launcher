package com.pzoptimizer.hordes;

import java.util.Arrays;
import se.krka.kahlua.vm.KahluaTable;

final class HordeBehavior {
    private static final double SOUND_HOURS = 6.0;
    private static final int SOUND_DISTANCE = 192;
    private static final int FIGHT_DISTANCE = 96;
    private static final int FIGHT_KILLS = 5;
    private static final double FIGHT_WINDOW = 1.0;
    private static final double RECOVERY_HOURS = 3.0;
    private static final int MAX_FIGHTS = 16;

    private final Fight[] fights = new Fight[MAX_FIGHTS];

    static boolean enabled(KahluaTable options, String name) {
        return options != null && Boolean.TRUE.equals(options.rawget(name));
    }

    static boolean allowsStart(KahluaTable options, boolean night) {
        return night || !enabled(options, "AfterDark");
    }

    static HordeRoutes.Target noiseTarget(KahluaTable options, double now, int x, int y) {
        if (!enabled(options, "FollowNoise")) return null;
        Object sx = options.rawget("SoundX");
        Object sy = options.rawget("SoundY");
        Object hour = options.rawget("SoundHour");
        if (!(sx instanceof Number soundX) || !(sy instanceof Number soundY) || !(hour instanceof Number time)) return null;
        double age = now - time.doubleValue();
        if (!(age >= 0 && age <= SOUND_HOURS) || !near(x, y, soundX.doubleValue(), soundY.doubleValue(), SOUND_DISTANCE)) {
            return null;
        }
        return new HordeRoutes.Target((int) Math.floor(soundX.doubleValue()), (int) Math.floor(soundY.doubleValue()));
    }

    void recordDeath(int x, int y, double now) {
        int replacement = 0;
        double oldest = Double.POSITIVE_INFINITY;
        for (int i = 0; i < fights.length; i++) {
            Fight fight = fights[i];
            if (fight != null && now >= fight.lastDeath && now <= fight.expires()
                    && near(x, y, fight.x, fight.y, FIGHT_DISTANCE)) {
                fight.record(now);
                return;
            }
            double expires = fight == null || now < fight.lastDeath ? Double.NEGATIVE_INFINITY : fight.expires();
            if (expires < oldest) {
                replacement = i;
                oldest = expires;
            }
        }
        fights[replacement] = new Fight(x, y, now);
    }

    boolean recovering(int x, int y, double now) {
        for (Fight fight : fights) {
            if (fight != null && now >= fight.lastDeath && now < fight.recoveryUntil
                    && near(x, y, fight.x, fight.y, FIGHT_DISTANCE)) return true;
        }
        return false;
    }

    void clear() {
        Arrays.fill(fights, null);
    }

    private static boolean near(double x, double y, double otherX, double otherY, int distance) {
        double dx = x - otherX;
        double dy = y - otherY;
        return dx * dx + dy * dy <= distance * distance;
    }

    private static final class Fight {
        final int x;
        final int y;
        final double[] deaths = new double[FIGHT_KILLS];
        int next;
        double lastDeath;
        double recoveryUntil = Double.NEGATIVE_INFINITY;

        Fight(int x, int y, double now) {
            this.x = x;
            this.y = y;
            Arrays.fill(deaths, Double.NEGATIVE_INFINITY);
            record(now);
        }

        void record(double now) {
            lastDeath = now;
            deaths[next] = now;
            next = (next + 1) % deaths.length;
            if (now < recoveryUntil || now - deaths[next] <= FIGHT_WINDOW) {
                recoveryUntil = now + RECOVERY_HOURS;
            }
        }

        double expires() {
            return Math.max(lastDeath + FIGHT_WINDOW, recoveryUntil);
        }
    }
}
