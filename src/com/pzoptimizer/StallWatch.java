package com.pzoptimizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Says what a slow frame was stuck on. The profiler only sees the main thread's parts (update, Lua, drawing), and a
 * long "Drawing" is usually the game thread waiting on the render thread: a shader compile, a texture upload, a driver
 * flush. While the stutter recorder is on, a daemon thread watches the frame in progress; once it runs past half the
 * keep limit it grabs the stacks of the game and render threads every 25 ms. BlackBox hands the samples to the frame
 * it keeps, and they are dropped otherwise.
 *
 * Costs nothing on normal frames: the watcher only reads two volatiles every 10 ms. Stack grabs only happen inside a
 * frame that is already slow. RenderThread is read from the watcher thread, never from a transform.
 */
final class StallWatch {
    private static final int MAX_SAMPLES = 40;
    private static final int KEEP_FRAMES = 14;

    private static volatile Thread watcher;
    private static volatile long frameStart;
    private static volatile Thread gameThread;

    private static final Object lock = new Object();
    private static long samplesFor;
    private static final ArrayList<StackTraceElement[]> gameSamples = new ArrayList<>();
    private static final ArrayList<StackTraceElement[]> renderSamples = new ArrayList<>();
    private static final ArrayList<StackTraceElement[]> streamerSamples = new ArrayList<>();
    private static final ArrayList<StackTraceElement[]> workerSamples = new ArrayList<>();

    private StallWatch() {}

    static synchronized void setOn(boolean v) {
        if (v && watcher == null) {
            Thread t = new Thread(StallWatch::run, "PZO stall watch");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            watcher = t;
            t.start();
        } else if (!v && watcher != null) {
            watcher.interrupt();
            watcher = null;
            synchronized (lock) {
                gameSamples.clear();
                renderSamples.clear();
                streamerSamples.clear();
                workerSamples.clear();
            }
        }
    }

    /** Game thread, end of every frame while BlackBox is on: the next frame starts now. */
    static void frameStarted(long now) {
        if (gameThread == null) gameThread = Thread.currentThread();
        frameStart = now;
    }

    static long currentStart() {
        return frameStart;
    }

    private static void run() {
        long lastGrab = 0;
        while (watcher == Thread.currentThread()) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
            long start = frameStart, now = System.nanoTime();
            if (start == 0 || gameThread == null) continue;
            long after = (long) (Math.max(30, BlackBox.autoMs * 0.5) * 1e6);
            // Over 10 s means frames stopped reporting (profiler closed), not one frame that long
            if (now - start < after || now - start > 10_000_000_000L || now - lastGrab < 25_000_000L) continue;
            synchronized (lock) {
                if (samplesFor != start) {
                    samplesFor = start;
                    gameSamples.clear();
                    renderSamples.clear();
                    streamerSamples.clear();
                    workerSamples.clear();
                }
                if (gameSamples.size() >= MAX_SAMPLES) continue;
            }
            lastGrab = now;
            Thread game = gameThread, render = renderThread();
            StackTraceElement[] g = game.getStackTrace();
            StackTraceElement[] r = render != null && render != game ? render.getStackTrace() : null;
            StackTraceElement[] ws = null, wk = null;
            if ("waiting".equals(state(g))) {
                Thread streamer = streamerThread();
                if (streamer != null && streamer != game && streamer != render) ws = streamer.getStackTrace();
                wk = busyWorkerStack();
            }
            synchronized (lock) {
                if (samplesFor != start) continue;
                gameSamples.add(g);
                if (r != null) renderSamples.add(r);
                if (ws != null) streamerSamples.add(ws);
                if (wk != null) workerSamples.add(wk);
            }
        }
    }

    private static Thread renderThread() {
        try {
            return zombie.core.opengl.RenderThread.renderThread;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Thread streamerThread() {
        try {
            zombie.iso.WorldStreamer s = zombie.iso.WorldStreamer.instance;
            return s != null ? s.worldStreamer : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static StackTraceElement[] busyWorkerStack() {
        try {
            FrameWorkers.Worker[] ws = FrameWorkers.workers();
            if (ws == null) return null;
            for (FrameWorkers.Worker w : ws) {
                if (w != null && !w.parked.get()) {
                    StackTraceElement[] st = w.getStackTrace();
                    if (!"waiting".equals(state(st))) return st;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** One thread's verdict: share of the samples in the commonest spot, who owns it, where, and that sample's stack. */
    static final class Verdict {
        String thread, owner, where, state;
        int share, samples;
        String[] stack;
    }

    /** Game thread, when BlackBox keeps the frame that started at start. Null when nothing was grabbed. */
    static Verdict[] take(long start) {
        ArrayList<StackTraceElement[]> g, r, ws, wk;
        synchronized (lock) {
            if (samplesFor != start || gameSamples.isEmpty()) return null;
            g = new ArrayList<>(gameSamples);
            r = new ArrayList<>(renderSamples);
            ws = new ArrayList<>(streamerSamples);
            wk = new ArrayList<>(workerSamples);
            gameSamples.clear();
            renderSamples.clear();
            streamerSamples.clear();
            workerSamples.clear();
        }
        Verdict vg = verdict("game", g), vr = verdict("render", r);
        Verdict vs = verdict("streamer", ws), vw = verdict("worker", wk);
        ArrayList<Verdict> busy = new ArrayList<>(4), waiting = new ArrayList<>(2);
        if (!"waiting".equals(vg.state)) busy.add(vg); else waiting.add(vg);
        if (vr != null) {
            if (!"waiting".equals(vr.state)) busy.add(vr); else waiting.add(vr);
        }
        if (vs != null && !"waiting".equals(vs.state)) busy.add(vs);
        if (vw != null && !"waiting".equals(vw.state)) busy.add(vw);
        busy.addAll(waiting);
        return busy.toArray(new Verdict[0]);
    }

    private static Verdict verdict(String thread, List<StackTraceElement[]> samples) {
        if (samples.isEmpty()) return null;
        HashMap<String, int[]> counts = new HashMap<>();
        HashMap<String, StackTraceElement[]> example = new HashMap<>();
        for (StackTraceElement[] s : samples) {
            String key = state(s) + "|" + spot(s);
            counts.computeIfAbsent(key, k -> new int[1])[0]++;
            example.putIfAbsent(key, s);
        }
        Map.Entry<String, int[]> best = null;
        for (Map.Entry<String, int[]> e : counts.entrySet()) if (best == null || e.getValue()[0] > best.getValue()[0]) best = e;
        StackTraceElement[] s = example.get(best.getKey());
        Verdict v = new Verdict();
        v.thread = thread;
        v.samples = samples.size();
        v.share = Math.round(100f * best.getValue()[0] / samples.size());
        v.state = state(s);
        v.where = spot(s);
        v.owner = owner(s);
        int n = Math.min(KEEP_FRAMES, s.length);
        v.stack = new String[n];
        for (int i = 0; i < n; i++) v.stack[i] = shortName(s[i]);
        return v;
    }

    // "waiting" (parked, sleeping, in wait()), "driver" (inside an OpenGL call) or "running"
    private static String state(StackTraceElement[] s) {
        if (s.length == 0) return "running";
        String c = s[0].getClassName(), m = s[0].getMethodName();
        if (c.startsWith("org.lwjgl.")) return "driver";
        if ((c.equals("java.lang.Object") && m.startsWith("wait")) || m.equals("park") || m.startsWith("parkNanos")
                || m.startsWith("sleep") || m.equals("onSpinWait") || m.startsWith("yield")) {
            return "waiting";
        }
        for (int i = 0; i < Math.min(4, s.length); i++) {
            if (s[i].getClassName().startsWith("java.util.concurrent.locks.")) return "waiting";
        }
        return "running";
    }

    // The innermost call that isn't the JDK, LWJGL or Kahlua, plus the GL call above it when there is one
    private static String spot(StackTraceElement[] s) {
        String gl = null;
        for (StackTraceElement e : s) {
            String c = e.getClassName();
            if (c.startsWith("org.lwjgl.")) {
                if (gl == null || e.getMethodName().startsWith("gl")) gl = e.getMethodName();
                continue;
            }
            if (library(c)) continue;
            String at = shortName(e);
            return gl != null ? gl + " < " + at : at;
        }
        return s.length > 0 ? shortName(s[0]) : "?";
    }

    private static String owner(StackTraceElement[] s) {
        for (StackTraceElement e : s) {
            String c = e.getClassName();
            if (c.startsWith("com.pzoptimizer.pzoe.")) return "PZOE";
            // PZOEntrypoint starts the game, so it's at the bottom of every game and render thread stack; TextureHandoff's
            // in-game wait is the vanilla frame wait. Neither makes a stall PZO's.
            if (c.startsWith("com.pzoptimizer.StallWatch") || c.startsWith("com.pzoptimizer.LiveProfiler")
                    || c.startsWith("com.pzoptimizer.LuaCost") || c.startsWith("com.pzoptimizer.BlackBox")
                    || c.equals("com.pzoptimizer.PZOEntrypoint") || c.equals("com.pzoptimizer.TextureHandoff")) continue;
            if (c.startsWith("com.pzoptimizer.")) return "PZO";
        }
        for (StackTraceElement e : s) {
            String c = e.getClassName();
            if (c.startsWith("se.krka.kahlua.")) return "Lua";
            if (c.startsWith("zombie.")) return "game";
            if (!library(c) && !c.startsWith("org.lwjgl.")) return c.contains(".") ? c.substring(0, c.lastIndexOf('.')) : c;
        }
        return "game";
    }

    private static boolean library(String c) {
        return c.startsWith("java.") || c.startsWith("jdk.") || c.startsWith("sun.") || c.startsWith("se.krka.kahlua.");
    }

    private static String shortName(StackTraceElement e) {
        String c = e.getClassName();
        int dot = c.lastIndexOf('.');
        return (dot >= 0 ? c.substring(dot + 1) : c) + "." + e.getMethodName();
    }

    /** One line for the stutter list and pzo_engine.log, e.g. "render thread in glCompileShader < ShaderProgram.compile (game, 90%)". */
    static String line(Verdict v) {
        if (v == null) return "";
        return v.thread + " thread " + ("waiting".equals(v.state) ? "waiting in " : "in ") + v.where + " (" + v.owner + ", " + v.share + "%)";
    }
}
