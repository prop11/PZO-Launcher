package com.pzoptimizer;

import java.util.Arrays;
import zombie.core.PerformanceSettings;

/**
 * The FPS limit frame generation needs. The player's own limit is never written to: the game saves it with its options,
 * so mine would still be there after frame generation is off. The game loop asks here instead and gets the lower one.
 *
 * From 100 Hz up it's half the refresh rate. On slower monitors that would be 30 FPS for someone who could have 50, so
 * there it only comes in once the PC can't hold about 40 anyway. Above that the made frames fill the refreshes the PC
 * misses, without a limit.
 *
 * A limit that doesn't lead to made frames only costs FPS, so then it goes again and waits longer before the next try.
 */
public final class AhriFrameCap {
    static final AhriFrameCap live = new AhriFrameCap();
    private static final long SECOND = 1_000_000_000L;
    static final int FAST = 100;
    private static final long GONE = SECOND / 2, LONGEST_REST = 300 * SECOND;

    // What the PC needs for one frame, without the wait for the limit
    private final long[] work = new long[60], sorted = new long[60];
    private int worked;
    private long lastCheck, slowSince, quickSince, heldSince, restUntil, rest = 5 * SECOND, idleRest = 30 * SECOND;
    private int hz, usable, made;
    private long triedSince;
    private boolean vsync, held, fresh;
    private long seen;

    // Game thread: set once per turn of the game loop
    private static volatile int now;
    private static long turn;
    private static boolean drew;
    private static String logged = "";

    // ---- what the limit should be, no game and no clock in here

    static int half(int hz, boolean vsync) {
        // Just under half keeps both in a variable refresh monitor's range. At 60 Hz that range is seldom there
        return vsync || hz < FAST ? hz / 2 : VRRDisplayGovernor.calculateOptimalCap(hz) / 2;
    }

    /** Render thread, after each real frame that could be continued. */
    synchronized void shown(long time, int refreshHz, boolean vsyncOn, boolean canContinue, int madeAfterLast) {
        if (refreshHz != hz || vsyncOn != vsync) {
            hz = refreshHz;
            vsync = vsyncOn;
            release(time, 0);
        }
        seen = time;
        if (canContinue) usable++;
        if (madeAfterLast > 0) made++;
    }

    /** Game thread, after each frame it built. */
    synchronized void worked(long time, long busy) {
        work[worked++ % work.length] = busy;
        if (worked < work.length || time - lastCheck < SECOND / 4) return;
        lastCheck = time;
        System.arraycopy(work, 0, sorted, 0, work.length);
        Arrays.sort(sorted);
        decide(time, sorted[sorted.length / 2]);
    }

    private void decide(long time, long need) {
        if (hz <= 0 || time - seen > GONE) return;
        long refresh = SECOND / hz;
        if (!held) {
            boolean slow = hz >= FAST || need > refresh * 3 / 2;
            if (!slow) slowSince = 0;
            else if (slowSince == 0) slowSince = time;
            if (slow && time >= restUntil && time - slowSince >= (hz >= FAST ? 0 : 3 * SECOND)) hold(time);
            return;
        }
        if (hz < FAST) {
            if (need >= refresh * 5 / 4) quickSince = 0;
            else if (quickSince == 0) quickSince = time;
            else if (time - quickSince >= 5 * SECOND) {
                // Back and forth is worse than either, so a limit that didn't last is slower to come back
                rest = time - heldSince > 60 * SECOND ? 5 * SECOND : Math.min(rest * 2, LONGEST_REST);
                release(time, rest);
                return;
            }
        }
        if (time - triedSince < 10 * SECOND) return;
        if (usable >= 100 && made < usable / 4) {
            release(time, idleRest);
            idleRest = Math.min(idleRest * 2, LONGEST_REST);
        } else {
            if (usable >= 100) idleRest = 30 * SECOND;
            triedSince = time;
            usable = made = 0;
        }
    }

    private void hold(long time) {
        held = fresh = true;
        heldSince = triedSince = time;
        quickSince = 0;
        usable = made = 0;
    }

    private void release(long time, long wait) {
        held = false;
        slowSince = 0;
        restUntil = time + wait;
    }

    /** 0 for none. Also none in menus and while loading: no world image has come in for a while there. */
    synchronized int cap(long time) {
        return held && time - seen <= GONE ? half(hz, vsync) : 0;
    }

    /** Once after the limit came in: a pacer that gave up before should try again with the time it frees. */
    synchronized boolean justHeld() {
        boolean was = fresh;
        fresh = false;
        return was;
    }

    // ---- the game loop

    /** Replaces isFramerateUncapped() in GameWindow.mainThreadStep, the first thing each turn of the loop asks. */
    public static boolean uncapped(PerformanceSettings settings) {
        turn = System.nanoTime();
        drew = false;
        int cap = AhriCompositionPatch.inputReady && !AhriFrameGeneration.failed() && !fixedTick() ? live.cap(turn) : 0;
        if (cap != now) {
            now = cap;
            log(cap);
        }
        return cap == 0 && settings.isFramerateUncapped();
    }

    // A 3D camera mod with its own fixed tick paces the game itself
    private static boolean fixedTick() {
        return ViewpointStanddownGovernor.isStanddownActive() && ViewpointStanddownGovernor.isFixedTickRunning();
    }

    /** The limit the game really runs at: the player's, or the one frame generation needs when that is lower. */
    public static int lockFps() {
        int own = PerformanceSettings.getLockFPS(), cap = now;
        if (cap == 0) return own;
        return PerformanceSettings.instance.isFramerateUncapped() ? cap : Math.min(own, cap);
    }

    /** True when neither the player nor frame generation limits the FPS. */
    static boolean unlimited() {
        return now == 0 && PerformanceSettings.instance.isFramerateUncapped();
    }

    static void drawing() {
        drew = true;
    }

    /** End of each turn of the game loop, before the wait for the next frame. */
    static void turnDone() {
        if (!drew) return;
        drew = false;
        long time = System.nanoTime();
        live.worked(time, time - turn);
    }

    private static void log(int cap) {
        String line = cap == 0 ? "FPS limit lifted" : "FPS limited to " + cap + " for even spacing";
        if (line.equals(logged)) return;
        logged = line;
        PZOLogger.info("[Ahri] Frame generation: " + line);
    }
}
