package com.pzoptimizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stutter recorder ("what just happened?"): while on (JVM_ProfilerBlackBox), every timed Lua call and every frame
 * goes into a ring that holds the last ~10 seconds. A frame over the auto threshold is copied out on its own, and a
 * snapshot (Shift+F9 or the window) copies the whole ring, so the profiler can lay out one frame as a timeline.
 *
 * Calls are written at the end of each call (LuaCost.pop): start, length, depth and handler, a few array writes.
 * The arrays exist only while it is on. Game thread only.
 */
final class BlackBox {
    static volatile boolean on;
    static volatile double autoMs = 100;

    private static final int CAP = 1 << 18, FCAP = 4096, CAPTURES = 20;
    private static long[] cStart;
    private static int[] cLen;
    private static byte[] cDepth;
    private static LuaCost.Handler[] cH;
    private static long cHead;

    private static long[] fStart, fEnd, fCallEnd;
    private static float[] fParts;
    private static long fHead;

    private static final ArrayList<Capture> captures = new ArrayList<>();
    private static int nextId = 1;
    private static long lastAutoNs;

    static final class Capture {
        final int id;
        final boolean manual;
        final long atMs;
        // Frames, oldest first: start, end, parts (8 each); calls by frame: [from, to) into the call arrays
        long[] start, end;
        float[] parts;
        int[] callFrom, callTo;
        long[] callStart;
        int[] callLen;
        byte[] callDepth;
        LuaCost.Handler[] callH;
        int worst;
        // What the game and render threads were stuck on in the worst frame (StallWatch), busiest first; null if none
        StallWatch.Verdict[] stalls;

        Capture(int id, boolean manual) {
            this.id = id;
            this.manual = manual;
            this.atMs = System.currentTimeMillis();
        }

        double ms(int f) {
            return (end[f] - start[f]) / 1e6;
        }
    }

    private BlackBox() {}

    static synchronized void setOn(boolean v) {
        if (v == on) return;
        if (v) {
            cStart = new long[CAP];
            cLen = new int[CAP];
            cDepth = new byte[CAP];
            cH = new LuaCost.Handler[CAP];
            fStart = new long[FCAP];
            fEnd = new long[FCAP];
            fCallEnd = new long[FCAP];
            fParts = new float[FCAP * 8];
            cHead = fHead = 0;
        }
        on = v;
        StallWatch.setOn(v);
        if (!v) {
            cStart = null;
            cLen = null;
            cDepth = null;
            cH = null;
            fStart = fEnd = fCallEnd = null;
            fParts = null;
        }
        LiveProfiler.blackBoxChanged();
    }

    /** End of a timed Lua call (LuaCost.pop). */
    static void call(LuaCost.Handler h, long start, long total, int depth) {
        long[] s = cStart;
        if (s == null) return;
        int i = (int) (cHead & (CAP - 1));
        s[i] = start;
        cLen[i] = total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
        cDepth[i] = (byte) Math.min(depth, 127);
        cH[i] = h;
        cHead++;
    }

    /** End of a frame (LiveProfiler.onFrame). parts: update, chunks, Lua, render, other, GC, present, Lua in chunks. */
    static void frame(long now, long frameNanos, double[] parts, boolean loading) {
        long[] fs = fStart;
        if (fs == null) return;
        int i = (int) (fHead & (FCAP - 1));
        fs[i] = now - frameNanos;
        fEnd[i] = now;
        fCallEnd[i] = cHead;
        for (int k = 0; k < 8; k++) fParts[i * 8 + k] = (float) (k < parts.length ? parts[k] : 0);
        fHead++;
        // A long frame copies itself out before the ring moves on; loading screens and runs of them are left alone
        double ms = frameNanos / 1e6;
        if (ms >= autoMs && !loading && fHead > 2 && now - lastAutoNs > 2_000_000_000L) {
            lastAutoNs = now;
            Capture c = copy(1, false);
            if (c != null) {
                c.stalls = StallWatch.take(StallWatch.currentStart());
                if (c.stalls != null) logStall(c, parts);
            }
            keep(c);
        }
        StallWatch.frameStarted(now);
    }

    // thread, state, share %, owner, where; empty fields when nothing was grabbed
    private static String stallFields(StallWatch.Verdict v) {
        if (v == null) return "\t\t\t\t";
        return v.thread + "\t" + v.state + "\t" + v.share + "\t" + LiveProfiler.clean(v.owner) + "\t" + LiveProfiler.clean(v.where);
    }

    // Testers send pzo_engine.log, so a stall with stacks goes in there too
    private static void logStall(Capture c, double[] parts) {
        StringBuilder sb = new StringBuilder("[Stall] ").append(LiveProfiler.fmt(c.ms(c.worst))).append(" ms frame (update ")
            .append(LiveProfiler.fmt(parts[0])).append(", chunks ").append(LiveProfiler.fmt(parts[1])).append(", Lua ")
            .append(LiveProfiler.fmt(parts[2])).append(", drawing ").append(LiveProfiler.fmt(parts[3])).append(", GC ")
            .append(LiveProfiler.fmt(parts[5])).append(")");
        for (StallWatch.Verdict v : c.stalls) {
            if (v == null) continue;
            sb.append("\n    ").append(StallWatch.line(v)).append(", ").append(v.samples).append(" samples:");
            for (String f : v.stack) sb.append("\n        at ").append(f);
        }
        PZOLogger.info(sb.toString());
    }

    /** Shift+F9 or the window: everything the ring still holds. */
    static synchronized int snapshot() {
        if (!on || fHead < 2) return 0;
        Capture c = copy((int) Math.min(fHead, FCAP), true);
        if (c == null) return 0;
        keep(c);
        return c.id;
    }

    private static synchronized void keep(Capture c) {
        if (c == null) return;
        captures.add(c);
        while (captures.size() > CAPTURES) captures.remove(0);
    }

    // The last n frames with their calls; calls the ring has already overwritten are dropped
    private static Capture copy(int n, boolean manual) {
        long oldestCall = Math.max(0, cHead - CAP);
        long firstFrame = fHead - n;
        // Skip frames whose calls are gone
        while (firstFrame < fHead - 1 && callFromOf(firstFrame) < oldestCall) firstFrame++;
        n = (int) (fHead - firstFrame);
        if (n <= 0) return null;
        Capture c = new Capture(nextId++, manual);
        c.start = new long[n];
        c.end = new long[n];
        c.parts = new float[n * 8];
        c.callFrom = new int[n];
        c.callTo = new int[n];
        long from = callFromOf(firstFrame), to = fCallEnd[(int) ((fHead - 1) & (FCAP - 1))];
        int calls = (int) Math.max(0, to - from);
        c.callStart = new long[calls];
        c.callLen = new int[calls];
        c.callDepth = new byte[calls];
        c.callH = new LuaCost.Handler[calls];
        for (int k = 0; k < calls; k++) {
            int ri = (int) ((from + k) & (CAP - 1));
            c.callStart[k] = cStart[ri];
            c.callLen[k] = cLen[ri];
            c.callDepth[k] = cDepth[ri];
            c.callH[k] = cH[ri];
        }
        double worstMs = -1;
        for (int f = 0; f < n; f++) {
            long fi = firstFrame + f;
            int ri = (int) (fi & (FCAP - 1));
            c.start[f] = fStart[ri];
            c.end[f] = fEnd[ri];
            System.arraycopy(fParts, ri * 8, c.parts, f * 8, 8);
            c.callFrom[f] = (int) (callFromOf(fi) - from);
            c.callTo[f] = (int) (fCallEnd[ri] - from);
            if (c.ms(f) > worstMs) {
                worstMs = c.ms(f);
                c.worst = f;
            }
        }
        return c;
    }

    private static long callFromOf(long frame) {
        if (frame <= 0 || frame <= fHead - FCAP) return Math.max(0, cHead - CAP);
        return fCallEnd[(int) ((frame - 1) & (FCAP - 1))];
    }

    static synchronized void clear() {
        captures.clear();
    }

    static synchronized int count() {
        return captures.size();
    }

    // Rows for the window

    /**
     * Stutters tab. BB on, auto ms, seconds the ring holds now, captures. K per capture: id, manual, seconds ago, frames,
     * worst frame ms, top mod, top script, top ms, GC ms, chunks ms,
     * biggest part (1-6), its ms, then the busiest thread's stall: thread, state, share %, owner, where.
     */
    static synchronized void rows(StringBuilder sb) {
        double held = 0;
        if (on && fHead > 0) {
            long newest = fEnd[(int) ((fHead - 1) & (FCAP - 1))];
            long first = Math.max(fHead - FCAP, 0);
            while (first < fHead - 1 && callFromOf(first) < Math.max(0, cHead - CAP)) first++;
            held = (newest - fStart[(int) (first & (FCAP - 1))]) / 1e9;
        }
        sb.append("BB\t").append(on ? 1 : 0).append('\t').append(LiveProfiler.fmt(autoMs)).append('\t').append(LiveProfiler.fmt(held)).append('\n');
        long now = System.currentTimeMillis();
        for (int i = captures.size() - 1; i >= 0; i--) {
            Capture c = captures.get(i);
            int f = c.worst;
            Object[] top = topOf(c, f);
            sb.append("K\t").append(c.id).append('\t').append(c.manual ? 1 : 0).append('\t').append((now - c.atMs) / 1000).append('\t')
                .append(c.start.length).append('\t').append(LiveProfiler.fmt(c.ms(f))).append('\t')
                .append(top == null ? "" : LiveProfiler.clean(((LuaCost.Handler) top[0]).mod)).append('\t')
                .append(top == null ? "" : LiveProfiler.clean(((LuaCost.Handler) top[0]).label + " " + LiveProfiler.scriptOf(((LuaCost.Handler) top[0]).where)))
                .append('\t').append(top == null ? "0" : LiveProfiler.fmt((Long) top[1] / 1e6)).append('\t')
                .append(LiveProfiler.fmt(c.parts[f * 8 + 5])).append('\t').append(LiveProfiler.fmt(c.parts[f * 8 + 1]));
            // Biggest part of the frame (1-based: update, chunks, Lua, drawing, other, GC) and what the threads were stuck on
            int bp = 0;
            for (int k = 1; k < 6; k++) if (c.parts[f * 8 + k] > c.parts[f * 8 + bp]) bp = k;
            sb.append('\t').append(bp + 1).append('\t').append(LiveProfiler.fmt(c.parts[f * 8 + bp])).append('\t')
                .append(stallFields(c.stalls == null ? null : c.stalls[0])).append('\n');
        }
    }

    // Costliest handler of one frame by own time: {handler, ns}
    private static Object[] topOf(Capture c, int f) {
        HashMap<LuaCost.Handler, long[]> own = ownTimes(c, f);
        LuaCost.Handler best = null;
        long bestNs = 0;
        for (Map.Entry<LuaCost.Handler, long[]> e : own.entrySet()) {
            if (e.getKey() == null || e.getKey().self) continue;
            if (e.getValue()[0] > bestNs) {
                bestNs = e.getValue()[0];
                best = e.getKey();
            }
        }
        return best == null ? null : new Object[] {best, bestNs};
    }

    // Own time per handler in one frame: total minus the direct children (calls are stored in end order, so a call's
    // children come right before it at depth + 1)
    private static HashMap<LuaCost.Handler, long[]> ownTimes(Capture c, int f) {
        HashMap<LuaCost.Handler, long[]> own = new HashMap<>();
        int from = c.callFrom[f], to = c.callTo[f];
        long[] childAt = new long[130];
        for (int k = from; k < to; k++) {
            int d = c.callDepth[k];
            long total = c.callLen[k];
            long self = Math.max(0, total - childAt[d + 1]);
            childAt[d + 1] = 0;
            childAt[d] += total;
            long[] a = own.computeIfAbsent(c.callH[k], x -> new long[3]);
            a[0] += self;
            a[1]++;
            a[2] = Math.max(a[2], self);
        }
        return own;
    }

    /**
     * One capture: FR per frame (index, ms) for the strip, FD for the chosen frame (index, ms, parts, calls, Lua ms),
     * CT top handlers of that frame by own time (mod, label, kind, script, own ms, calls, max ms), CL the timeline
     * (start us from the frame start, length us, depth, mod, label, script); tiny calls only count in CT.
     */
    static synchronized void detail(StringBuilder sb, int id, int frame) {
        Capture c = null;
        for (Capture x : captures) if (x.id == id) c = x;
        if (c == null) return;
        int n = c.start.length;
        int f = frame < 0 || frame >= n ? c.worst : frame;
        // Strip: at most 1500 bars, the longest frame of each group
        int step = Math.max(1, (n + 1499) / 1500);
        for (int i = 0; i < n; i += step) {
            int best = i;
            for (int j = i; j < Math.min(n, i + step); j++) if (c.ms(j) > c.ms(best)) best = j;
            sb.append("FR\t").append(best).append('\t').append(LiveProfiler.fmt(c.ms(best))).append('\n');
        }
        long luaNs = 0;
        for (int k = c.callFrom[f]; k < c.callTo[f]; k++) if (c.callDepth[k] == 0) luaNs += c.callLen[k];
        sb.append("FD\t").append(f).append('\t').append(LiveProfiler.fmt(c.ms(f)));
        for (int k = 0; k < 6; k++) sb.append('\t').append(LiveProfiler.fmt(c.parts[f * 8 + k]));
        sb.append('\t').append(c.callTo[f] - c.callFrom[f]).append('\t').append(LiveProfiler.fmt(luaNs / 1e6)).append('\t').append(c.id)
            .append('\t').append(c.manual ? 1 : 0).append('\n');
        // ST per thread: thread, state, share %, samples, owner, where; SF its stack, innermost first
        if (c.stalls != null && f == c.worst) {
            for (StallWatch.Verdict v : c.stalls) {
                if (v == null) continue;
                sb.append("ST\t").append(v.thread).append('\t').append(v.state).append('\t').append(v.share).append('\t').append(v.samples)
                    .append('\t').append(LiveProfiler.clean(v.owner)).append('\t').append(LiveProfiler.clean(v.where)).append('\n');
                for (String fr : v.stack) sb.append("SF\t").append(v.thread).append('\t').append(LiveProfiler.clean(fr)).append('\n');
            }
        }
        HashMap<LuaCost.Handler, long[]> own = ownTimes(c, f);
        List<Map.Entry<LuaCost.Handler, long[]>> list = new ArrayList<>(own.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        for (int i = 0; i < Math.min(40, list.size()); i++) {
            LuaCost.Handler h = list.get(i).getKey();
            long[] a = list.get(i).getValue();
            if (h == null) continue;
            sb.append("CT\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                .append(LuaCost.KIND_NAMES[h.kind]).append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t')
                .append(LiveProfiler.fmt(a[0] / 1e6)).append('\t').append(a[1]).append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\n');
        }
        // Timeline: calls long enough to show, the longest 1500 at most
        long frameStart = c.start[f];
        long minNs = Math.max(20_000L, (long) (c.ms(f) * 1e6 / 1500));
        ArrayList<Integer> shown = new ArrayList<>();
        for (int k = c.callFrom[f]; k < c.callTo[f]; k++) if (c.callLen[k] >= minNs) shown.add(k);
        if (shown.size() > 1500) {
            final Capture cc = c;
            shown.sort((a, b) -> Integer.compare(cc.callLen[b], cc.callLen[a]));
            shown = new ArrayList<>(shown.subList(0, 1500));
        }
        for (int k : shown) {
            LuaCost.Handler h = c.callH[k];
            if (h == null) continue;
            sb.append("CL\t").append((c.callStart[k] - frameStart) / 1000).append('\t').append(c.callLen[k] / 1000).append('\t')
                .append(c.callDepth[k]).append('\t').append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label))
                .append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\n');
        }
    }

    /** Export-friendly summary of the newest captures' worst frames: FD, StallWatch ST/SF stacks, and top 15 CT rows. */
    static synchronized void exportDetails(StringBuilder sb, int maxCaptures) {
        int count = Math.min(maxCaptures, captures.size());
        for (int i = captures.size() - 1; i >= captures.size() - count; i--) {
            Capture c = captures.get(i);
            int f = c.worst;
            long luaNs = 0;
            for (int k = c.callFrom[f]; k < c.callTo[f]; k++) if (c.callDepth[k] == 0) luaNs += c.callLen[k];
            sb.append("FD\t").append(f).append('\t').append(LiveProfiler.fmt(c.ms(f)));
            for (int k = 0; k < 6; k++) sb.append('\t').append(LiveProfiler.fmt(c.parts[f * 8 + k]));
            sb.append('\t').append(c.callTo[f] - c.callFrom[f]).append('\t').append(LiveProfiler.fmt(luaNs / 1e6)).append('\t').append(c.id)
                .append('\t').append(c.manual ? 1 : 0).append('\n');
            if (c.stalls != null) {
                for (StallWatch.Verdict v : c.stalls) {
                    if (v == null) continue;
                    sb.append("ST\t").append(v.thread).append('\t').append(v.state).append('\t').append(v.share).append('\t').append(v.samples)
                        .append('\t').append(LiveProfiler.clean(v.owner)).append('\t').append(LiveProfiler.clean(v.where)).append('\n');
                    for (String fr : v.stack) sb.append("SF\t").append(v.thread).append('\t').append(LiveProfiler.clean(fr)).append('\n');
                }
            }
            HashMap<LuaCost.Handler, long[]> own = ownTimes(c, f);
            List<Map.Entry<LuaCost.Handler, long[]>> list = new ArrayList<>(own.entrySet());
            list.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            for (int j = 0; j < Math.min(15, list.size()); j++) {
                LuaCost.Handler h = list.get(j).getKey();
                long[] a = list.get(j).getValue();
                if (h == null) continue;
                sb.append("CT\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                    .append(LuaCost.KIND_NAMES[h.kind]).append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t')
                    .append(LiveProfiler.fmt(a[0] / 1e6)).append('\t').append(a[1]).append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\n');
            }
        }
    }
}
