package com.pzoptimizer;

import zombie.characters.IsoPlayer;
import zombie.core.textures.MultiTextureFBO2;

/**
 * JVM_ZoomEase. Stock moves a mouse-wheel zoom 0.03 a frame and then snaps, so the same zoom takes twice as long at
 * 30 FPS as at 60 and stops dead. This takes every manual zoom change 300 ms of real time along the CSS "ease" curve
 * (quick start, soft landing), whatever the frame rate. Automatic zoom (the vehicle and indoor zoom) keeps the stock
 * step, and so does anything that sets the zoom outright.
 */
public final class ZoomEase {
    private static final long DURATION_NS = 300_000_000L;
    private static final float X1 = 0.25f, Y1 = 0.1f, X2 = 0.25f, Y2 = 1.0f;
    // More than one stock step away from where I left it means something set the zoom directly
    private static final float SNAP = 0.05f;

    private static final float[] target = {Float.NaN, Float.NaN, Float.NaN, Float.NaN};
    private static final float[] from = new float[4];
    private static final float[] shown = {Float.NaN, Float.NaN, Float.NaN, Float.NaN};
    private static final long[] started = new long[4];
    private static final boolean[] easing = new boolean[4];

    private ZoomEase() {}

    /** Runs at the end of MultiTextureFBO2.update, after the stock step. */
    public static void after(MultiTextureFBO2 fbo) {
        int p = IsoPlayer.getPlayerIndex();
        if (p < 0 || p >= 4) return;
        float now = fbo.getZoom(p), goal = fbo.getTargetZoom(p);
        if (fbo.autoZoom[p] || !fbo.zoomEnabled) {
            easing[p] = false;
            target[p] = goal;
            shown[p] = now;
            return;
        }
        if (goal != target[p]) {
            boolean ours = !Float.isNaN(shown[p]) && Math.abs(now - shown[p]) <= SNAP;
            target[p] = goal;
            if (ours && shown[p] != goal) {
                from[p] = shown[p];
                started[p] = System.nanoTime();
                easing[p] = true;
            } else {
                easing[p] = false;
            }
        }
        if (easing[p]) {
            double t = (System.nanoTime() - started[p]) / (double) DURATION_NS;
            if (t >= 1.0) {
                easing[p] = false;
                now = goal;
            } else {
                now = from[p] + (goal - from[p]) * (float) curve(t);
            }
            fbo.setZoom(p, now);
            // The stock step marks this while it moves; it stops as soon as it would have snapped
            IsoPlayer player = IsoPlayer.players[p];
            if (player != null) player.dirtyRecalcGridStackTime = 2.0f;
        }
        shown[p] = now;
    }

    // Cubic Bezier through (0,0), (X1,Y1), (X2,Y2), (1,1): find the curve parameter for x, then return its y
    static double curve(double x) {
        double u = x;
        for (int i = 0; i < 8; i++) {
            double bx = bezier(u, X1, X2) - x;
            if (Math.abs(bx) < 1e-5) break;
            double d = slope(u, X1, X2);
            if (Math.abs(d) < 1e-6) break;
            u = Math.max(0.0, Math.min(1.0, u - bx / d));
        }
        return bezier(u, Y1, Y2);
    }

    private static double bezier(double u, double a, double b) {
        double v = 1.0 - u;
        return 3.0 * v * v * u * a + 3.0 * v * u * u * b + u * u * u;
    }

    private static double slope(double u, double a, double b) {
        double v = 1.0 - u;
        return 3.0 * v * v * a + 6.0 * v * u * (b - a) + 3.0 * u * u * (1.0 - b);
    }
}
