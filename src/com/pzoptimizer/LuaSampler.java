package com.pzoptimizer;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.Prototype;

/**
 * Benchmark only (luasample=1): JFR sees all Lua as one luaMainloop, so this samples the game's Lua call stack from
 * its own thread every luasample_us (default 1000 us) while the harness drives a route, and writes lua_profile.txt:
 * the Lua functions and lines the game thread was in (self), the functions anywhere on the stack (inclusive), the
 * game methods Lua was calling, and the same per mod.
 *
 * The reads race the game thread on purpose (no locks, nothing written), so a sample can be a frame off; every read
 * is guarded and a torn one is dropped. Compiled Lua (the Lua compiler) keeps its frame on the stack but doesn't move
 * the frame's pc for every instruction, so its line numbers are approximate; its functions are still right.
 */
public final class LuaSampler {
    static volatile boolean measuring;
    private static volatile boolean running;
    private static Thread thread;

    // Written by the sampler thread only, read after it has stopped
    private static long samples, inLua, inJavaCall, torn;
    private static final Map<Prototype, long[]> functions = new IdentityHashMap<>(); // {self, inclusive}
    private static final Map<Prototype, Map<Integer, long[]>> lines = new IdentityHashMap<>();
    private static final Map<String, long[]> javaCalls = new HashMap<>();
    private static final Map<String, long[]> mods = new HashMap<>(); // {self, inclusive}

    private LuaSampler() {}

    static synchronized void start(long periodMicros) {
        if (running) return;
        running = true;
        long period = Math.max(100, periodMicros) * 1000L;
        thread = new Thread(() -> {
            Prototype[] seen = new Prototype[128];
            String[] seenMods = new String[128];
            while (running) {
                if (measuring) sample(seen, seenMods);
                LockSupport.parkNanos(period);
            }
        }, "PZO-LuaSampler");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    private static void sample(Prototype[] seen, String[] seenMods) {
        samples++;
        try {
            KahluaThread t = zombie.Lua.LuaManager.thread;
            Coroutine co = t == null ? null : t.currentCoroutine;
            if (co == null) return;
            int top = co.getCallframeTop();
            LuaCallFrame[] stack = co.getCallframeStack();
            if (top <= 0 || stack == null || top > stack.length) return;
            LuaCallFrame frame = stack[top - 1];
            if (frame == null) return;
            int depth = Math.min(top, seen.length);
            int first = top - 1;
            if (frame.isJava()) {
                JavaFunction f = frame.javaFunction;
                if (f == null) return;
                inJavaCall++;
                bump(javaCalls, String.valueOf(f), 0);
                first = top - 2;
            }
            int unique = 0, uniqueMods = 0;
            boolean selfDone = false;
            for (int i = first; i >= top - depth && i >= 0; i--) {
                LuaCallFrame f = stack[i];
                if (f == null || f.closure == null) continue;
                Prototype p = f.closure.prototype;
                if (p == null) continue;
                long[] row = functions.computeIfAbsent(p, k -> new long[2]);
                String mod = modOf(p);
                if (!selfDone) {
                    selfDone = true;
                    inLua++;
                    row[0]++;
                    int pc = f.pc - 1;
                    int line = p.lines != null && pc >= 0 && pc < p.lines.length ? p.lines[pc] : -1;
                    lines.computeIfAbsent(p, k -> new HashMap<>()).computeIfAbsent(line, k -> new long[1])[0]++;
                    bump(mods, mod, 0);
                }
                boolean dup = false;
                for (int j = 0; j < unique; j++) if (seen[j] == p) dup = true;
                if (!dup && unique < seen.length) {
                    seen[unique++] = p;
                    row[1]++;
                }
                boolean dupMod = false;
                for (int j = 0; j < uniqueMods; j++) if (seenMods[j].equals(mod)) dupMod = true;
                if (!dupMod && uniqueMods < seenMods.length) {
                    seenMods[uniqueMods++] = mod;
                    bump(mods, mod, 1);
                }
            }
        } catch (Throwable e) {
            torn++;
        }
    }

    private static void bump(Map<String, long[]> map, String key, int slot) {
        map.computeIfAbsent(key, k -> new long[2])[slot]++;
    }

    private static final Map<Prototype, String> modNames = new IdentityHashMap<>();

    // The Workshop item or mod folder a Lua file came from, or "game" for the base game's own Lua
    private static String modOf(Prototype p) {
        String cached = modNames.get(p);
        if (cached != null) return cached;
        String file = p.filename != null ? p.filename : p.file;
        String f = file == null ? "" : file.replace('\\', '/');
        String mod = "game";
        int at = f.indexOf("/mods/");
        if (at >= 0) {
            int end = f.indexOf('/', at + 6);
            mod = end > 0 ? f.substring(at + 6, end) : f.substring(at + 6);
            int ws = f.lastIndexOf("/108600/");
            if (ws >= 0) {
                int wsEnd = f.indexOf('/', ws + 8);
                if (wsEnd > 0) mod = mod + " (" + f.substring(ws + 8, wsEnd) + ")";
            }
        }
        modNames.put(p, mod);
        return mod;
    }

    private static String name(Prototype p) {
        String file = p.filename != null ? p.filename : p.file;
        String f = file == null ? "?" : file.replace('\\', '/');
        int media = f.indexOf("/media/lua/");
        if (media >= 0) f = f.substring(media + 11);
        int defined = p.lines != null && p.lines.length > 0 ? p.lines[0] : -1;
        return f + ":" + defined + " " + (p.name == null ? "?" : p.name);
    }

    /** Stops sampling and writes lua_profile.txt into dir; a one-line summary for results.json. */
    static synchronized String finish(File dir) {
        if (!running) return "null";
        running = false;
        measuring = false;
        try {
            thread.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        long luaShare = samples == 0 ? 0 : inLua * 1000 / samples;
        try (PrintWriter w = new PrintWriter(new FileWriter(new File(dir, "lua_profile.txt")))) {
            w.printf(Locale.ROOT, "Lua sampler: %d samples during routes, game thread in Lua %.1f%% (calling a game method %.1f%%), %d torn reads dropped%n%n",
                samples, pct(inLua), pct(inJavaCall), torn);
            w.println("Per mod (self = the game thread was in that mod's Lua, inclusive = anywhere on the stack), % of all samples:");
            for (Map.Entry<String, long[]> e : sorted(mods, 0, 40)) {
                w.printf(Locale.ROOT, "  %6.2f%% self  %6.2f%% incl  %s%n", pct(e.getValue()[0]), pct(e.getValue()[1]), e.getKey());
            }
            w.println();
            w.println("Lua functions by self time:");
            List<Map.Entry<Prototype, long[]>> fs = new ArrayList<>(functions.entrySet());
            fs.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            for (int i = 0; i < Math.min(80, fs.size()); i++) {
                Map.Entry<Prototype, long[]> e = fs.get(i);
                w.printf(Locale.ROOT, "  %6.2f%% self  %6.2f%% incl  %s  [%s]%n", pct(e.getValue()[0]), pct(e.getValue()[1]),
                    name(e.getKey()), modOf(e.getKey()));
            }
            w.println();
            w.println("Lua functions by inclusive time:");
            fs.sort((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));
            for (int i = 0; i < Math.min(60, fs.size()); i++) {
                Map.Entry<Prototype, long[]> e = fs.get(i);
                w.printf(Locale.ROOT, "  %6.2f%% incl  %6.2f%% self  %s  [%s]%n", pct(e.getValue()[1]), pct(e.getValue()[0]),
                    name(e.getKey()), modOf(e.getKey()));
            }
            w.println();
            w.println("Hottest lines (self):");
            List<Object[]> ls = new ArrayList<>();
            for (Map.Entry<Prototype, Map<Integer, long[]>> e : lines.entrySet()) {
                for (Map.Entry<Integer, long[]> l : e.getValue().entrySet()) ls.add(new Object[] {e.getKey(), l.getKey(), l.getValue()[0]});
            }
            ls.sort((a, b) -> Long.compare((Long) b[2], (Long) a[2]));
            for (int i = 0; i < Math.min(60, ls.size()); i++) {
                Prototype p = (Prototype) ls.get(i)[0];
                w.printf(Locale.ROOT, "  %6.2f%%  line %d in %s%n", pct((Long) ls.get(i)[2]), (Integer) ls.get(i)[1], name(p));
            }
            w.println();
            w.println("Game methods Lua was inside (top frame):");
            for (Map.Entry<String, long[]> e : sorted(javaCalls, 0, 60)) {
                w.printf(Locale.ROOT, "  %6.2f%%  %s%n", pct(e.getValue()[0]), e.getKey());
            }
        } catch (Throwable t) {
            PZOLogger.warn("[LuaSampler] Could not write lua_profile.txt: " + t);
        }
        return "{\"samples\": " + samples + ", \"in_lua_permille\": " + luaShare + ", \"torn\": " + torn + "}";
    }

    private static double pct(long n) {
        return samples == 0 ? 0 : 100.0 * n / samples;
    }

    private static List<Map.Entry<String, long[]>> sorted(Map<String, long[]> map, int slot, int limit) {
        List<Map.Entry<String, long[]>> list = new ArrayList<>(map.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue()[slot], a.getValue()[slot]));
        return list.subList(0, Math.min(limit, list.size()));
    }
}
