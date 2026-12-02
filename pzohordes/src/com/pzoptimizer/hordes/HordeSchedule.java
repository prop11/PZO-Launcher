package com.pzoptimizer.hordes;

import java.util.random.RandomGenerator;

final class HordeSchedule {
    static final double ROUTE_RETRY_HOURS = 6.0;

    private HordeSchedule() {}

    static int interval(Object value) {
        return setting(value, 24, 168, 48);
    }

    static int maxCount(Object value) {
        return setting(value, 1, 48, 24);
    }

    private static int setting(Object value, int min, int max, int fallback) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) return fallback;
        return Math.max(min, Math.min(max, n.intValue()));
    }

    static double next(double now, int interval, RandomGenerator random) {
        return now + interval * random.nextDouble(0.75, 1.25);
    }

    static int count(int max, RandomGenerator random) {
        return random.nextInt((max + 1) / 2, max + 1);
    }
}
