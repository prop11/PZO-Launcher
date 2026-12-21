package com.pzoptimizer;

import java.util.Arrays;

/**
 * Decides how many made frames follow the real one that was just shown, and how long after it. No OpenGL and no clock
 * in here, so tests/ahriframes can run it against made up frame times.
 *
 * Without vsync the made frames split the time between two real ones evenly, as many as it takes for every refresh of
 * the monitor to get something new. With vsync every image takes a whole refresh, so one too many would hold the next
 * real frame back. There I count refreshes, and only one that no real frame will reach gets a made one.
 *
 * The render thread can only wait for that moment while it would have been idle anyway. More than that and every made
 * frame would cost a real one. With less spare time the made one goes out sooner and, without vsync, shows an earlier
 * moment, so motion keeps its speed.
 */
final class AhriFramePacer {
    static final long MIN_HOLD = 1_000_000L;
    static final int MOST = 2;
    // Below 15 FPS the wait is felt more than the smoother motion
    private static final long LONGEST = 1_000_000_000L / 15;
    private static final long FIRST_REST = 1_000_000_000L, LONGEST_REST = 16_000_000_000L, SETTLED = 10_000_000_000L;
    // The last made frame of a refresh has to be with the driver this long before the refresh ends
    private static final long LEAD = 1_500_000L;
    private static final long BREATHER = 1_000_000_000L;
    private static final int KEPT = 15;

    private final long[] intervals = new long[KEPT], sorted = new long[KEPT], due = new long[MOST];
    private final float[] moments = new float[MOST];
    private int seen;
    private long lastReady, interval, blocked, planned, grid, breath;
    private double slack = -1, spread, overhead;
    private long restUntil, rest = FIRST_REST, runningSince;
    private boolean running;
    private int tight;
    String reason = "starting", lastStop = "";
    int stops;

    /**
     * A real frame was just shown. idle is how long the render thread waited for it to be built, refresh how long the
     * monitor shows one image. Returns how many made ones belong after it.
     */
    int plan(long ready, long idle, long refresh, boolean vsync, boolean usable) {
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
        if (interval < refresh * (running ? 101 : 104) / 100) return enough(ready, "the monitor already shows a real frame each refresh");
        if (gap > interval * 5 / 2) return no("a frame came late");
        if (ready < restUntil) return no(reason);
        long margin = Math.max(200_000L, interval / 40);
        long room = (long) (slack - overhead - spread) - margin;
        int count = vsync ? perRefresh(ready, refresh, room) : even(refresh, room);
        if (vsync && count > 0 && ready - breath > BREATHER) {
            // Images fill every refresh now, so one the driver still has queued would stay queued and make each real
            // frame after it a refresh older. It can't be seen from here, leaving one out now and then clears it
            breath = ready;
            return no(reason);
        }
        if (count == 0) return enough(ready, "no spare time on the render thread");
        tight = 0;
        if (!running) {
            running = true;
            runningSince = ready;
        } else if (ready - runningSince > SETTLED) rest = FIRST_REST;
        reason = "on";
        planned = due[count - 1];
        return count;
    }

    private int even(long refresh, long room) {
        // 29.9 FPS on 60 Hz is still one between two
        int count = (int) Math.min(MOST, Math.max(1, Math.ceil((double) interval / refresh - 0.1) - 1));
        while (count > 1 && room / count < interval / (count + 1) * 3 / 4) count--;
        long step = Math.min(interval / (count + 1), room / count);
        long least = Math.max(MIN_HOLD, interval / 4);
        // Starting needs a bit more than staying on, or it would flicker between the two
        if (count == 1 && step < (running ? least : least * 5 / 4)) return 0;
        for (int i = 0; i < count; i++) {
            due[i] = step * (i + 1);
            moments[i] = (float) due[i] / interval;
        }
        return count;
    }

    private int perRefresh(long ready, long refresh, long room) {
        long end = refresh - Math.floorMod(ready - grid, refresh);
        int count = 0;
        while (count < MOST) {
            end += refresh;
            long at;
            boolean last = interval < end + refresh / 4;
            if (last) {
                // The next real frame should make this refresh or only just miss it: wait for it as long as I can
                at = end - LEAD;
                if (interval >= end) at = Math.min(at, room);
            } else at = Math.min(end - refresh / 2, room);
            // Sooner is fine, the driver keeps it for the next refresh
            if (at < (count == 0 ? MIN_HOLD * (running ? 1 : 2) : due[count - 1] + MIN_HOLD)) return count;
            due[count] = at;
            moments[count++] = Math.min(0.95f, (float) refresh * count / interval);
            if (last) break;
        }
        return count;
    }

    /** How long after the real frame the made one belongs. */
    long due(int index) {
        return due[index];
    }

    /** The moment a made frame shows, in frames after the real one. */
    float moment(int index) {
        return moments[index];
    }

    /** A swap that had to wait for the monitor just returned, so a refresh began about now. Only with vsync. */
    void refreshed(long time, long refresh) {
        long off = Math.floorMod(time - grid, refresh);
        if (off > refresh / 2) off -= refresh;
        grid += off / 4;
    }

    /** When a refresh really began, where the system can tell. Only with vsync. */
    void refreshBegan(long time) {
        grid = time;
    }

    /** The render thread is free again, total after the real frame was shown. */
    void free(long total) {
        blocked = total;
        // One hiccup is no reason to stop
        overhead += (Math.min(Math.max(0, total - planned), MIN_HOLD * 2) - overhead) / 4;
    }

    /** The FPS limit just came in. What I learned about spare time and when to try again was from before it. */
    void startOver() {
        restUntil = 0;
        rest = FIRST_REST;
        slack = -1;
        spread = overhead = 0;
        seen = 0;
    }

    long interval() {
        return interval;
    }

    // Frames rushed out after a hitch look like a high frame rate for a moment, so only a run of them counts
    private int enough(long now, String why) {
        return running && ++tight < 20 ? no(why) : stop(now, why);
    }

    private int no(String why) {
        reason = why;
        return 0;
    }

    private int stop(long now, String why) {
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
