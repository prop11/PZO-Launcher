package com.pzoptimizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.Prototype;

/**
 * Stack samples for the profiler, from a thread of its own: the Lua call stack about 1000 times a second and the game
 * thread's Java stack 50 times a second. Runs only during a recording (JVM_ProfilerSampling) or while the window's Java
 * tab is open.
 *
 * The Lua reads race the game thread on purpose (no locks, nothing written), so they cost the game nothing; a torn
 * read is dropped. A Java stack needs the game thread to stop for a moment at its next safepoint check (tens of
 * microseconds), which at 50 a second is about 0.1% of a frame.
 */
final class ProfilerSampler {
    static final int RECORDING = 1, WINDOW = 2;
    private static final long PERIOD_NS = 1_000_000L;
    private static final int JAVA_EVERY = 20;

    static volatile boolean showAhri;
    private static volatile int mask;
    private static Thread thread;
    private static final Data recording = new Data(), window = new Data();

    private static final class Data {
        long samples, inLua, torn, javaSamples, inLogic, inRender;
        final Map<Prototype, long[]> functions = new IdentityHashMap<>(); // self, inclusive
        final Map<Prototype, Map<Integer, long[]>> lines = new IdentityHashMap<>();
        final Map<String, long[]> mods = new HashMap<>(); // self, inclusive
        final Map<String, long[]> javaTop = new HashMap<>(), javaGame = new HashMap<>(), javaIncl = new HashMap<>();
        // Whole Lua and Java stacks for flame graph export, hash-bucketed with full chain equality checks
        final HashMap<Long, Stack> stacks = new HashMap<>();
        final HashMap<Long, JavaStack> javaStacks = new HashMap<>();
        int stackCount, javaStackCount;
        boolean any;

        void clear() {
            samples = inLua = torn = javaSamples = inLogic = inRender = 0;
            functions.clear();
            lines.clear();
            mods.clear();
            javaTop.clear();
            javaGame.clear();
            javaIncl.clear();
            stacks.clear();
            javaStacks.clear();
            stackCount = javaStackCount = 0;
            any = false;
        }
    }

    private static final class Stack {
        final Prototype[] chain;
        long count;
        Stack next;

        Stack(Prototype[] chain) {
            this.chain = chain;
        }
    }

    private static final class JavaStack {
        final String[] chain;
        long count;
        JavaStack next;

        JavaStack(String[] chain) {
            this.chain = chain;
        }
    }

    private static final int STACK_DEPTH = 64, STACKS_KEPT = 20000;

    private ProfilerSampler() {}

    static synchronized void begin(int mode) {
        if ((mask & mode) != 0) return;
        Data d = mode == RECORDING ? recording : window;
        synchronized (d) {
            d.clear();
            d.any = true;
        }
        mask |= mode;
        if (thread == null || !thread.isAlive()) {
            thread = new Thread(ProfilerSampler::run, "PZO-ProfilerSampler");
            thread.setDaemon(true);
            thread.start();
        }
    }

    static synchronized void end(int mode) {
        mask &= ~mode;
    }

    static boolean running() {
        return mask != 0;
    }

    static void clear(int mode) {
        Data d = mode == RECORDING ? recording : window;
        synchronized (d) {
            boolean any = d.any;
            d.clear();
            d.any = any;
        }
    }

    private static void run() {
        Prototype[] chain = new Prototype[STACK_DEPTH];
        Prototype[] seen = new Prototype[128];
        String[] seenMods = new String[128];
        HashMap<String, Boolean> seenJava = new HashMap<>();
        int tick = 0;
        while (mask != 0) {
            int m = mask;
            sampleLua(m, seen, seenMods, chain);
            if (++tick % JAVA_EVERY == 0) sampleJava(m, seenJava);
            LockSupport.parkNanos(PERIOD_NS);
        }
    }

    private static void sampleLua(int m, Prototype[] seen, String[] seenMods, Prototype[] chain) {
        KahluaThread t = zombie.Lua.LuaManager.thread;
        Coroutine co = t == null ? null : t.currentCoroutine;
        int unique = 0, uniqueMods = 0, depth = 0;
        long hash = 1;
        Prototype top = null;
        int topLine = -1;
        try {
            if (co != null) {
                int n = co.getCallframeTop();
                LuaCallFrame[] stack = co.getCallframeStack();
                if (n > 0 && stack != null && n <= stack.length) {
                    for (int i = n - 1; i >= 0 && n - i <= 128; i--) {
                        LuaCallFrame f = stack[i];
                        if (f == null || f.closure == null || f.closure.prototype == null) continue;
                        Prototype p = f.closure.prototype;
                        if (top == null) {
                            top = p;
                            int pc = f.pc - 1;
                            topLine = p.lines != null && pc >= 0 && pc < p.lines.length ? p.lines[pc] : -1;
                        }
                        if (depth < chain.length) {
                            chain[depth++] = p;
                            hash = hash * 1_000_003L + System.identityHashCode(p);
                        }
                        boolean dup = false;
                        for (int j = 0; j < unique; j++) if (seen[j] == p) dup = true;
                        if (!dup && unique < seen.length) seen[unique++] = p;
                    }
                }
            }
        } catch (Throwable e) {
            if ((m & RECORDING) != 0) synchronized (recording) { recording.torn++; }
            if ((m & WINDOW) != 0) synchronized (window) { window.torn++; }
            return;
        }
        for (int j = 0; j < unique; j++) {
            String mod = modOf(seen[j]);
            boolean dup = false;
            for (int k = 0; k < uniqueMods; k++) if (seenMods[k].equals(mod)) dup = true;
            if (!dup && uniqueMods < seenMods.length) seenMods[uniqueMods++] = mod;
        }
        if ((m & RECORDING) != 0) addLua(recording, top, topLine, seen, unique, seenMods, uniqueMods, chain, depth, hash);
        if ((m & WINDOW) != 0) addLua(window, top, topLine, seen, unique, seenMods, uniqueMods, chain, depth, hash);
    }

    private static void addLua(Data d, Prototype top, int line, Prototype[] seen, int unique, String[] mods, int nMods,
                               Prototype[] chain, int depth, long hash) {
        synchronized (d) {
            d.samples++;
            if (top == null) return;
            d.inLua++;
            d.functions.computeIfAbsent(top, k -> new long[2])[0]++;
            d.lines.computeIfAbsent(top, k -> new HashMap<>()).computeIfAbsent(line, k -> new long[1])[0]++;
            d.mods.computeIfAbsent(modOf(top), k -> new long[2])[0]++;
            for (int j = 0; j < unique; j++) d.functions.computeIfAbsent(seen[j], k -> new long[2])[1]++;
            for (int j = 0; j < nMods; j++) d.mods.computeIfAbsent(mods[j], k -> new long[2])[1]++;
            Stack head = d.stacks.get(hash), st = head;
            while (st != null && !sameLuaChain(st.chain, chain, depth)) st = st.next;
            if (st == null && d.stackCount < STACKS_KEPT) {
                // The chain was read innermost first; the flame graph wants the root first
                Prototype[] c = new Prototype[depth];
                for (int i = 0; i < depth; i++) c[i] = chain[depth - 1 - i];
                st = new Stack(c);
                st.next = head;
                d.stacks.put(hash, st);
                d.stackCount++;
            }
            if (st != null) st.count++;
        }
    }

    private static boolean sameLuaChain(Prototype[] rootFirst, Prototype[] innerFirst, int depth) {
        if (rootFirst.length != depth) return false;
        for (int i = 0; i < depth; i++) {
            if (rootFirst[i] != innerFirst[depth - 1 - i]) return false;
        }
        return true;
    }

    /**
     * Lua stacks in the folded format flame graph tools read (speedscope, flamegraph.pl): one line per stack, frames
     * root first separated by ';', then the sample count. The recording's samples, or the window's if there was none.
     */
    static boolean writeFolded(java.io.File out) {
        Data d = recording.any && !recording.stacks.isEmpty() ? recording : window;
        StringBuilder sb = new StringBuilder(1 << 16);
        synchronized (d) {
            if (d.stacks.isEmpty()) return false;
            for (Stack head : d.stacks.values()) {
                for (Stack st = head; st != null; st = st.next) {
                    sb.append("Lua");
                    for (Prototype p : st.chain) sb.append(';').append(frame(p));
                    sb.append(' ').append(st.count).append('\n');
                }
            }
        }
        try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(out), java.nio.charset.StandardCharsets.UTF_8)) {
            w.write(sb.toString());
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** Java stacks in the same folded format, root first, for the HTML viewer and flamegraph tools. */
    static boolean writeJavaFolded(java.io.File out) {
        Data d = recording.any && !recording.javaStacks.isEmpty() ? recording : window;
        StringBuilder sb = new StringBuilder(1 << 15);
        synchronized (d) {
            if (d.javaStacks.isEmpty()) return false;
            for (JavaStack head : d.javaStacks.values()) {
                for (JavaStack st = head; st != null; st = st.next) {
                    sb.append("Java");
                    for (String f : st.chain) sb.append(';').append(f);
                    sb.append(' ').append(st.count).append('\n');
                }
            }
        }
        try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(out), java.nio.charset.StandardCharsets.UTF_8)) {
            w.write(sb.toString());
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static final Map<Prototype, String> frameNames = java.util.Collections.synchronizedMap(new IdentityHashMap<>());

    private static String frame(Prototype p) {
        String f = frameNames.get(p);
        if (f != null) return f;
        String file = LuaSource.originPath(p);
        String script = LiveProfiler.scriptOf(file == null ? "?" : file.replace('\\', '/'));
        f = ("[" + modOf(p) + "] " + script + " " + (p.name == null ? "?" : p.name)).replace(';', ',').replace('\n', ' ');
        frameNames.put(p, f);
        return f;
    }

    private static void sampleJava(int m, HashMap<String, Boolean> seenJava) {
        Thread g = LuaCost.gameThread();
        if (g == null) return;
        StackTraceElement[] st;
        try {
            st = g.getStackTrace();
        } catch (Throwable t) {
            return;
        }
        int from = showAhri ? 0 : afterAhri(st);
        if (from >= st.length) return;
        String top = frameName(st[from]);
        // The first game method from the top; Lua when the interpreter (or compiled Lua) comes first
        String game = null;
        boolean logic = false, render = false;
        seenJava.clear();
        int jDepth = Math.min(STACK_DEPTH, st.length - from);
        String[] jChain = new String[jDepth];
        long jHash = 1;
        for (int i = from; i < st.length; i++) {
            StackTraceElement e = st[i];
            String c = e.getClassName();
            String fn = frameName(e);
            if (game == null) {
                if (c.startsWith("se.krka.kahlua.") || c.startsWith("com.pzoptimizer.LuaJit") || c.startsWith("com.pzoptimizer.LuaInlineCache")) game = "Lua";
                else if (c.startsWith("zombie.") || (showAhri && c.startsWith("com.pzoptimizer."))) game = fn;
            }
            if (c.startsWith("zombie.") || (showAhri && c.startsWith("com.pzoptimizer."))) seenJava.put(fn, Boolean.TRUE);
            if ("zombie.GameWindow".equals(c)) {
                if ("logic".equals(e.getMethodName())) logic = true;
                else if ("renderInternal".equals(e.getMethodName())) render = true;
            }
        }
        // Root-first chain for the Java flame graph, keeping the innermost STACK_DEPTH frames
        int rootIdx = Math.min(st.length - 1, from + jDepth - 1);
        for (int i = 0; i < jDepth; i++) {
            String fn = frameName(st[rootIdx - i]).replace(';', ',');
            jChain[i] = fn;
            jHash = jHash * 1_000_003L + fn.hashCode();
        }
        if (game == null) game = top;
        if ((m & RECORDING) != 0) addJava(recording, top, game, seenJava, logic, render, jChain, jHash);
        if ((m & WINDOW) != 0) addJava(window, top, game, seenJava, logic, render, jChain, jHash);
    }

    // Ahri is left out: its frames, and anything it called, count as the game method that called into it
    static int afterAhri(StackTraceElement[] st) {
        for (int i = st.length - 1; i >= 0; i--) {
            if (st[i].getClassName().startsWith("com.pzoptimizer.Ahri")) return i + 1;
        }
        return 0;
    }

    private static void addJava(Data d, String top, String game, Map<String, Boolean> incl, boolean logic, boolean render,
                                String[] jChain, long jHash) {
        synchronized (d) {
            d.javaSamples++;
            if (logic) d.inLogic++;
            if (render) d.inRender++;
            d.javaTop.computeIfAbsent(top, k -> new long[1])[0]++;
            d.javaGame.computeIfAbsent(game, k -> new long[1])[0]++;
            for (String k : incl.keySet()) d.javaIncl.computeIfAbsent(k, x -> new long[1])[0]++;
            JavaStack head = d.javaStacks.get(jHash), st = head;
            while (st != null && !java.util.Arrays.equals(st.chain, jChain)) st = st.next;
            if (st == null && d.javaStackCount < STACKS_KEPT) {
                st = new JavaStack(jChain);
                st.next = head;
                d.javaStacks.put(jHash, st);
                d.javaStackCount++;
            }
            if (st != null) st.count++;
        }
    }

    private static String frameName(StackTraceElement e) {
        String c = e.getClassName();
        int dot = c.lastIndexOf('.');
        return (dot >= 0 ? c.substring(dot + 1) : c).replace('$', '.') + "." + e.getMethodName();
    }

    private static final Map<Prototype, String> modNames = java.util.Collections.synchronizedMap(new IdentityHashMap<>());

    private static String modOf(Prototype p) {
        String m = modNames.get(p);
        if (m != null) return m;
        String file = LuaSource.originPath(p);
        m = LiveProfiler.modOf(file == null ? "?" : file);
        modNames.put(p, m);
        return m;
    }

    private static String name(Prototype p, int line) {
        String file = LuaSource.originPath(p);
        String f = LiveProfiler.scriptOf(file == null ? "?" : file.replace('\\', '/'));
        return f + ":" + (line >= 0 ? line : (p.lines != null && p.lines.length > 0 ? p.lines[0] : 0)) + " " + (p.name == null ? "?" : p.name);
    }

    /** The window's samples (or the last recording's, if the window has none). */
    static void rows(StringBuilder sb) {
        Data d = window.any ? window : recording;
        write(sb, d, (mask & WINDOW) != 0 ? "window" : (window.any ? "window-stopped" : "recording"));
    }

    /** The recording's samples, for its report. */
    static void reportRows(StringBuilder sb) {
        if (recording.any) write(sb, recording, "recording");
    }

    private static void write(StringBuilder sb, Data d, String what) {
        synchronized (d) {
            long n = Math.max(1, d.samples), jn = Math.max(1, d.javaSamples);
            sb.append("JS\t").append(d.samples).append('\t').append(d.javaSamples).append('\t').append(LiveProfiler.fmt(100.0 * d.inLua / n))
                .append('\t').append(d.torn).append('\t').append(what).append('\t').append(LiveProfiler.fmt(100.0 * d.inLogic / jn)).append('\t')
                .append(LiveProfiler.fmt(100.0 * d.inRender / jn)).append('\n');
            for (Map.Entry<String, long[]> e : top(d.mods, 0, 30)) {
                sb.append("LP\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(100.0 * e.getValue()[0] / n))
                    .append('\t').append(LiveProfiler.fmt(100.0 * e.getValue()[1] / n)).append('\n');
            }
            List<Map.Entry<Prototype, long[]>> fs = new ArrayList<>(d.functions.entrySet());
            fs.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            for (int i = 0; i < Math.min(40, fs.size()); i++) {
                Map.Entry<Prototype, long[]> e = fs.get(i);
                if (e.getValue()[0] == 0) break;
                int line = -1;
                long best = 0;
                Map<Integer, long[]> ls = d.lines.get(e.getKey());
                if (ls != null) {
                    for (Map.Entry<Integer, long[]> l : ls.entrySet()) {
                        if (l.getValue()[0] > best) {
                            best = l.getValue()[0];
                            line = l.getKey();
                        }
                    }
                }
                sb.append("LF\t").append(LiveProfiler.fmt(100.0 * e.getValue()[0] / n)).append('\t').append(LiveProfiler.fmt(100.0 * e.getValue()[1] / n))
                    .append('\t').append(LiveProfiler.clean(modOf(e.getKey()))).append('\t').append(LiveProfiler.clean(name(e.getKey(), line)))
                    .append('\t').append(idOf(e.getKey())).append('\n');
            }
            for (Map.Entry<String, long[]> e : top(d.javaGame, 0, 25)) {
                sb.append("J\tgame\t").append(LiveProfiler.fmt(100.0 * e.getValue()[0] / jn)).append('\t').append(LiveProfiler.clean(e.getKey())).append('\n');
            }
            for (Map.Entry<String, long[]> e : top(d.javaIncl, 0, 25)) {
                sb.append("J\tincl\t").append(LiveProfiler.fmt(100.0 * e.getValue()[0] / jn)).append('\t').append(LiveProfiler.clean(e.getKey())).append('\n');
            }
            for (Map.Entry<String, long[]> e : top(d.javaTop, 0, 15)) {
                sb.append("J\ttop\t").append(LiveProfiler.fmt(100.0 * e.getValue()[0] / jn)).append('\t').append(LiveProfiler.clean(e.getKey())).append('\n');
            }
        }
    }

    // Ids for functions shown in LF rows, so the window can ask for one function's source
    private static final Map<Prototype, Integer> ids = new IdentityHashMap<>();
    private static final ArrayList<Prototype> byId = new ArrayList<>();

    private static synchronized int idOf(Prototype p) {
        Integer id = ids.get(p);
        if (id == null) {
            if (byId.size() >= 20000) {
                ids.clear();
                byId.clear();
            }
            id = byId.size();
            byId.add(p);
            ids.put(p, id);
        }
        return id;
    }

    private static synchronized Prototype byId(int id) {
        return id >= 0 && id < byId.size() ? byId.get(id) : null;
    }

    /** Samples the window holds, and how many of them were in Lua. */
    static long[] windowTotals() {
        synchronized (window) {
            return new long[] {window.samples, window.inLua};
        }
    }

    /** Window samples with this function anywhere on the stack. */
    static long windowIncl(Prototype p) {
        if (p == null) return 0;
        synchronized (window) {
            long[] f = window.functions.get(p);
            return f == null ? 0 : f[1];
        }
    }

    /**
     * Line heat map for one function from an LF row: SR file, first line, last line, samples in it, samples overall,
     * found (1) or not; then SL per source line in its range: line, samples, text.
     */
    static void source(StringBuilder sb, int id) {
        Prototype p = byId(id);
        if (p == null) return;
        Data d = window.any && window.functions.containsKey(p) ? window : recording;
        HashMap<Integer, Long> counts = new HashMap<>();
        long inFn, total;
        synchronized (d) {
            Map<Integer, long[]> ls = d.lines.get(p);
            if (ls != null) for (Map.Entry<Integer, long[]> e : ls.entrySet()) counts.put(e.getKey(), e.getValue()[0]);
            long[] f = d.functions.get(p);
            inFn = f == null ? 0 : f[0];
            total = d.samples;
        }
        int first = Integer.MAX_VALUE, last = 0;
        if (p.lines != null) for (int l : p.lines) if (l > 0) {
            first = Math.min(first, l);
            last = Math.max(last, l);
        }
        if (first == Integer.MAX_VALUE) first = last = 0;
        String path = LuaSource.originPath(p);
        java.util.List<String> text = readSource(path);
        // A function's own lines only cover its body; show its header line too
        int from = Math.max(1, first - 1), to = last;
        sb.append("SR\t").append(LiveProfiler.clean(path == null ? "?" : path.replace('\\', '/'))).append('\t').append(from).append('\t').append(to)
            .append('\t').append(inFn).append('\t').append(total).append('\t').append(text == null ? 0 : 1).append('\t')
            .append(LiveProfiler.clean(p.name == null ? "?" : p.name)).append('\n');
        for (int l = from; l <= to && l - from < 2000; l++) {
            String s = text != null && l - 1 < text.size() ? text.get(l - 1) : "";
            sb.append("SL\t").append(l).append('\t').append(counts.getOrDefault(l, 0L)).append('\t')
                .append(s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ')).append('\n');
        }
    }

    private static java.util.List<String> readSource(String path) {
        if (path == null) return null;
        java.io.File f = new java.io.File(path);
        if (!f.isFile()) f = new java.io.File(System.getProperty("user.dir"), path);
        if (!f.isFile()) return null;
        try {
            return java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            try {
                return java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.ISO_8859_1);
            } catch (Exception e2) {
                return null;
            }
        }
    }

    private static List<Map.Entry<String, long[]>> top(Map<String, long[]> map, int slot, int limit) {
        List<Map.Entry<String, long[]>> list = new ArrayList<>(map.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue()[slot], a.getValue()[slot]));
        return list.subList(0, Math.min(limit, list.size()));
    }
}
