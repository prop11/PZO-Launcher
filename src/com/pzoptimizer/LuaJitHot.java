package com.pzoptimizer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.Prototype;

/**
 * Finds the Lua functions worth compiling from its own thread, so the game thread does no counting. Every PERIOD it
 * reads which Lua function is running on LuaManager.thread (the innermost Lua frame; time inside a Java call is
 * skipped, compiling the caller doesn't speed that up). A function seen in at least HOT_PERMILLE of a window's
 * samples (and HOT_MIN of them), in WINDOWS windows in a row, is handed to the compiler. Windows are wall-clock time,
 * since how often the thread wakes depends on the system timer (15.6 ms on Windows unless something locks it lower). A one-off burst (loading, a menu opening) doesn't stay hot
 * long enough, so startup code isn't compiled for nothing.
 *
 * The reads race with the game thread on purpose: a torn read only means a wrong or missing sample, never a
 * change to Lua state, and the compiler starts from the Prototype's code, which doesn't change.
 */
final class LuaJitHot {
    // Sample period, window length, and the share of a window's samples a function needs (at least HOT_MIN)
    static final long PERIOD_US = Long.getLong("pzo.luajit.sampleUs", 1000);
    static final long WINDOW_MS = Long.getLong("pzo.luajit.windowMs", 1000);
    static final int HOT_PERMILLE = Integer.getInteger("pzo.luajit.hotPermille", 3);
    static final int HOT_MIN = Integer.getInteger("pzo.luajit.hotMin", 3);
    static final int WINDOWS = Integer.getInteger("pzo.luajit.windows", 2);
    private static final int MAX_ADMISSIONS = 8;

    private static volatile Thread thread;
    // Thread the sampler watches; LuaManager.thread unless a test sets another
    static volatile KahluaThread target;

    static long samples, inLua, requested;

    private LuaJitHot() {}

    static synchronized void start() {
        if (thread != null) return;
        Thread t = new Thread(LuaJitHot::loop, "PZO-LuaJitHot");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        thread = t;
        t.start();
    }

    private static void loop() {
        // per function: {hits this window, windows in a row it was hot}
        Map<Prototype, int[]> seen = new IdentityHashMap<>();
        var candidates = new ArrayList<Map.Entry<Prototype, int[]>>();
        int inWindow = 0;
        long period = Math.max(50, PERIOD_US) * 1000L, window = Math.max(1, WINDOW_MS) * 1_000_000L;
        long windowEnd = 0;
        while (true) {
            if (!LuaJit.active || zombie.core.Core.debug || !LuaJit.ready()) {
                // Off: check again now and then, and start a fresh window when it's back on
                LockSupport.parkNanos(100_000_000L);
                windowEnd = 0;
                continue;
            }
            if (windowEnd == 0) {
                windowEnd = System.nanoTime() + window;
                inWindow = 0;
                seen.clear();
            }
            LockSupport.parkNanos(period);
            Prototype p = sample();
            samples++;
            inWindow++;
            if (p != null) {
                inLua++;
                seen.computeIfAbsent(p, k -> new int[2])[0]++;
            }
            long now = System.nanoTime();
            if (now < windowEnd) continue;
            windowEnd = now + window;
            int hot = Math.max(HOT_MIN, (int) ((long) inWindow * HOT_PERMILLE / 1000));
            inWindow = 0;
            for (var it = seen.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                int[] row = entry.getValue();
                if (row[0] < hot || LuaJit.decided(entry.getKey())) {
                    it.remove();
                } else if (++row[1] >= WINDOWS) {
                    candidates.add(Map.entry(entry.getKey(), row));
                }
            }
            candidates.sort((left, right) -> Integer.compare(right.getValue()[0], left.getValue()[0]));
            int admitted = 0;
            for (var entry : candidates) {
                if (admitted == MAX_ADMISSIONS) break;
                if (LuaJit.requestHot(entry.getKey(), entry.getValue()[1] >= WINDOWS * 2)) {
                    requested++;
                    admitted++;
                }
            }
            candidates.clear();
            for (int[] row : seen.values()) row[0] = 0;
        }
    }

    // The innermost Lua function running on the watched thread, or null
    private static Prototype sample() {
        try {
            KahluaThread t = target != null ? target : zombie.Lua.LuaManager.thread;
            Coroutine co = t == null ? null : t.currentCoroutine;
            if (co == null) return null;
            int top = co.getCallframeTop();
            LuaCallFrame[] stack = co.getCallframeStack();
            if (top <= 0 || stack == null || top > stack.length) return null;
            LuaCallFrame frame = stack[top - 1];
            if (frame == null || frame.isJava() || frame.closure == null) return null;
            Prototype p = frame.closure.prototype;
            return p == null || LuaJit.decided(p) ? null : p;
        } catch (Throwable e) {
            return null;
        }
    }

    static String stats() {
        return "sampled " + samples + " (in Lua " + inLua + "), requested " + requested;
    }
}
