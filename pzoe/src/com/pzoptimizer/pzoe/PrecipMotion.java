package com.pzoptimizer.pzoe;

/**
 * Where each rain, snow, hail and leaf pattern of Precipitation is, for one player.
 *
 * The shader used to work this out as speed * clock and turn the pattern round the world's corner, hundreds of
 * thousands of pixels away. Any change in the wind then moved the whole pattern by hundreds of pixels at once, and the
 * wind changes all the time in gusty weather, so the rain and snow flickered. Here every frame only adds what the drops
 * and the camera moved since the last one, and the shader turns the pattern round the middle of the screen.
 *
 * Offsets are in pattern cells, kept inside a whole number of them so they stay small enough for the shader's floats.
 */
final class PrecipMotion {
    static final int RAIN = 0, SNOW = 4, HAIL = 8, PELLET = 12, LEAF = 15, WET_FLAKE = 18, SHEET = 20, DRIFT = 22, MIST = 24, SLOTS = 25;
    // The shader wraps its cells at the same sizes
    static final int WRAP = 512, RAIN_WRAP_X = 1024, RAIN_WRAP_Y = 128;
    // Seconds the fall takes to follow a change in the wind
    private static final double EASE = 0.8;

    private final double[] x = new double[SLOTS], y = new double[SLOTS];
    private double camX, camY, angle, speed, wind;
    private boolean started;

    PrecipMotion() {
        for (int i = 0; i < SLOTS; i++) {
            x[i] = i * 37.37 % 128;
            y[i] = i * 71.71 % 128;
        }
    }

    float dirX() {
        return (float) Math.cos(angle);
    }

    float dirY() {
        return (float) Math.sin(angle);
    }

    float speed() {
        return (float) speed;
    }

    float[] offsets() {
        float[] out = new float[SLOTS * 2];
        for (int i = 0; i < SLOTS; i++) {
            out[2 * i] = (float) x[i];
            out[2 * i + 1] = (float) y[i];
        }
        return out;
    }

    /**
     * dt in seconds, cx, cy = the middle of the screen in offscreen pixels plus the camera offset, layers as the shader
     * gets them, zoom = the hail's size (pzoHailZoom).
     */
    void step(double dt, double cx, double cy, double toAngle, double toSpeed, double toWind, int layers, double zoom) {
        if (!started) {
            started = true;
            camX = cx;
            camY = cy;
            angle = toAngle;
            speed = toSpeed;
            wind = toWind;
        }
        double k = 1 - Math.exp(-dt / EASE);
        angle += (toAngle - angle) * k;
        speed += (toSpeed - speed) * k;
        wind += (toWind - wind) * k;
        double mx = cx - camX, my = cy - camY;
        camX = cx;
        camY = cy;
        double dx = Math.cos(angle), dy = Math.sin(angle);

        for (int i = 0; i < 4; i++) {
            double f = Math.min(1, i / (double) Math.max(layers - 1, 1));
            fall(RAIN + i, dx, dy, mx, my, mix(1.12, 0.72, f), mix(1, 0.42, f), mix(1000, 560, f) * (1 + speed * 0.08) * dt,
                16, 130, RAIN_WRAP_X, RAIN_WRAP_Y);
            snow(SNOW + i, f, dx, mx, my, dt);
            double hx = 0.3 * dx, hy = 0.7 + 0.3 * dy, hl = Math.hypot(hx, hy);
            fall(HAIL + i, hx / hl, hy / hl, mx, my, mix(1.12, 0.74, f), mix(1, 0.45, f), mix(700, 450, f) * zoom * dt,
                46 * zoom, 46 * zoom, WRAP, WRAP);
        }
        int few = Math.min(layers, 3);
        for (int i = 0; i < 3; i++) {
            double f = Math.min(1, i / (double) Math.max(few - 1, 1));
            double px = 0.5 * dx, py = 0.5 + 0.5 * dy, pl = Math.hypot(px, py);
            fall(PELLET + i, px / pl, py / pl, mx, my, mix(1.12, 0.74, f), mix(1, 0.45, f), mix(820, 520, f) * zoom * dt,
                22 * zoom, 22 * zoom, WRAP, WRAP);
            double par = mix(1.15, 0.7, f), scale = mix(1, 0.5, f);
            add(LEAF + i, (mx * par / scale - dx * (40 + 160 * wind) * dt) / 70, (my * par / scale - mix(46, 30, f) * dt) / 70, WRAP, WRAP);
        }
        snow(WET_FLAKE, 0, dx, mx, my, dt);
        snow(WET_FLAKE + 1, 0.6, dx, mx, my, dt);

        double along = (mx * dx + my * dy) * 0.0016, across = (my * dx - mx * dy) * 0.0016 * 0.35;
        add(SHEET, along - 0.9 * dt, across, WRAP, WRAP);
        add(SHEET + 1, along * 2.3 - 1.6 * dt, across * 2.3, WRAP, WRAP);
        // Along the ground, so only which side the wind blows to matters
        double ax = (dx < 0 ? -1 : 1) / Math.sqrt(1.25), ay = 0.5 * ax;
        double m = mx * ax + my * ay - (260 + 380 * wind) * dt, n = my * ax - mx * ay;
        add(DRIFT, m * 0.006, n * 0.04, WRAP, WRAP);
        add(DRIFT + 1, m * 0.015, n * 0.11, WRAP, WRAP);
        add(MIST, mx * 0.004 + dx * 0.3 * dt, my * 0.004 + dy * 0.3 * dt, WRAP, WRAP);
    }

    // x across the fall, y along it
    private void fall(int i, double dx, double dy, double mx, double my, double parallax, double scale, double fallen,
                      double cellX, double cellY, int wrapX, int wrapY) {
        add(i, (my * dx - mx * dy) * parallax / scale / cellX, ((mx * dx + my * dy) * parallax - fallen) / scale / cellY, wrapX, wrapY);
    }

    private void snow(int i, double f, double dx, double mx, double my, double dt) {
        double parallax = mix(1.18, 0.62, f), scale = mix(1, 0.38, f);
        add(i, (mx * parallax / scale - dx * speed * 14 * mix(1, 0.6, f) * dt) / 46, (my * parallax / scale - mix(62, 34, f) * dt) / 46, WRAP, WRAP);
    }

    private void add(int i, double ax, double ay, int wrapX, int wrapY) {
        x[i] = wrap(x[i] + ax, wrapX);
        y[i] = wrap(y[i] + ay, wrapY);
    }

    private static double wrap(double v, int n) {
        return v - Math.floor(v / n) * n;
    }

    private static double mix(double a, double b, double f) {
        return a + (b - a) * f;
    }
}
