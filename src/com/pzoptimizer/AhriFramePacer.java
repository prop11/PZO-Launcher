package com.pzoptimizer;

import java.util.Arrays;

/**
 * Decides whether a made frame follows the real one that was just shown, and how long after it. No OpenGL and no clock
 * in here, so tests/ahriframes can run it against made up frame times.
 *
 * The render thread can only wait for that moment while it would have been idle anyway. More than that and every made
 * frame would cost a real one. With less spare time than half a frame the made one goes out sooner and shows an earlier
 * moment, so motion keeps its speed.
 */
final class AhriFramePacer {
    static final long MIN_HOLD = 1_000_000L;
    // Below 15 FPS the wait is felt more than the smoother motion
    private static final long LONGEST = 1_000_000_000L / 15;
    private static final long FIRST_REST = 1_000_000_000L, LONGEST_REST = 16_000_000_000L, SETTLED = 10_000_000_000L;
    private static final int KEPT = 15;

    private final long[] intervals = new long[KEPT], sorted = new long[KEPT];
    private int seen;
    private long lastReady, interval, blocked, planned;
    private double slack = -1, spread, overhead;
    private long restUntil, rest = FIRST_REST, runningSince;
    private boolean running;
    private int tight;
    String reason = "starting", lastStop = "";
    int stops;

    /**
     * A real frame was just shown. idle is how long the render thread waited for it to be built, shortest the shortest
     * real frame time that still leaves the monitor something to show in between.
     * Returns how long after it the made one belongs, or 0 for none.
     */
    long plan(long ready, long idle, long shortest, boolean usable) {
        long gap = lastReady == 0 ? 0 : ready - lastReady;
        lastReady = ready;
        double spare = blocked + Math.max(0, idle);
        blocked = planned = 0;
        // A loading pause says nothing about the frames around it
        if (gap <= 0 || gap > LONGEST * 3) return no("no steady frame rate yet");
        intervals[seen++ % KEPT] = gap;
        if (slack < 0) slack = spare;
        // How much the spare time varies: aiming for the average would find the next frame waiting every other time
        spread += (Math.min(Math.abs(spare - slack), gap / 2) - spread) / 16;
        slack += (spare - slack) / 12;
        if (seen < KEPT) return no("no steady frame rate yet");
        System.arraycopy(intervals, 0, sorted, 0, KEPT);
        Arrays.sort(sorted);
        interval = sorted[KEPT / 2];
        if (!usable) return no("nothing to move between the last two frames");
        if (interval > LONGEST) return enough(ready, "under 15 FPS");
        if (interval < shortest) return enough(ready, "the monitor already shows a real frame each refresh");
        if (gap > interval * 5 / 2) return no("a frame came late");
        if (ready < restUntil) return no(reason);
        long margin = Math.max(200_000L, interval / 40);
        long hold = Math.min(interval / 2, (long) (slack - overhead - spread) - margin);
        long least = Math.max(MIN_HOLD, interval / 4);
        // Starting needs a bit more than staying on, or it would flicker between the two
        if (hold < (running ? least : least * 5 / 4)) {
            return enough(ready, "no spare time on the render thread");
        }
        tight = 0;
        if (!running) {
            running = true;
            runningSince = ready;
        } else if (ready - runningSince > SETTLED) rest = FIRST_REST;
        reason = "on";
        return planned = hold;
    }

    /** The moment the made frame shows, in frames after the real one. */
    float moment() {
        return (float) planned / interval;
    }

    /** The render thread is free again, total after the real frame was shown. */
    void free(long total) {
        blocked = total;
        // One hiccup is no reason to stop
        overhead += (Math.min(Math.max(0, total - planned), MIN_HOLD * 2) - overhead) / 4;
    }

    long interval() {
        return interval;
    }

    // Frames rushed out after a hitch look like a high frame rate for a moment, so only a run of them counts
    private long enough(long now, String why) {
        return running && ++tight < 20 ? no(why) : stop(now, why);
    }

    private long no(String why) {
        reason = why;
        return 0;
    }

    private long stop(long now, String why) {
        if (running) {
            running = false;
            stops++;
            lastStop = String.format(java.util.Locale.ROOT, "%s: frame %.1f ms, spare %.1f, varies %.1f, extra %.1f",
                why, interval / 1e6, slack / 1e6, spread / 1e6, overhead / 1e6);
            restUntil = now + rest;
            rest = Math.min(rest * 2, LONGEST_REST);
        }
        return no(why);
    }
}
