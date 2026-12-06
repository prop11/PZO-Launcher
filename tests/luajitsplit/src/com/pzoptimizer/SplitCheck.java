package com.pzoptimizer;

import java.io.StringReader;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;

/**
 * Offline checks for LuaJit's method pieces.
 *   parity          a big generated function (every opcode the compiler handles, loops, calls, metamethods, errors)
 *                   run interpreted and compiled; every round's output must match
 *   alife FOLDER    every function of every .lua file under FOLDER compiled and defined (bytecode verified)
 *   speed           compiled vs interpreted timing on the big function and a small hot loop
 */
public final class SplitCheck {
    public static void main(String[] args) {
        try {
            System.exit(switch (args[0]) {
                case "parity" -> parity();
                case "alife" -> alife(Path.of(args[1]));
                case "speed" -> speed();
                default -> throw new IllegalArgumentException(args[0]);
            });
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static final String PRELUDE = String.join("\n",
        "local function helper(a, b) return a * 2 + b, a - b end",
        "local function tailer(n, acc) if n <= 0 then return acc end return tailer(n - 1, acc + n) end",
        "local function va(...) local t = {...} return select('#', ...), t[1] end",
        "local function rec(n) if n == 0 then return 0 end return 1 + rec(n - 1) end",
        "local mt = {}",
        "mt.__add = function(a, b) return a.v + b.v end",
        "mt.__eq = function(a, b) return a.v == b.v end",
        "mt.__lt = function(a, b) return a.v < b.v end",
        "mt.__le = function(a, b) return a.v <= b.v end",
        "mt.__concat = function(a, b) return 'C' end",
        "mt.__index = function(t, k) return k .. '!' end",
        "local function mk(v) return setmetatable({v = v}, mt) end",
        "local shared = setmetatable({}, {__index = function(t, key) return 'miss_' .. key end})",
        "local objs = {}",
        "for i = 1, 100 do objs[i] = {x = i, y = -i} end",
        "local co = coroutine.wrap(function() for i = 1, 100000000 do coroutine.yield(i) end end)",
        "local big",
        "big = function(round)",
        "  local out, n = {}, 0",
        "  local function put(v) n = n + 1; out[n] = tostring(v) end",
        "");

    // One block of the big function; k makes each block's constants and loop counts differ
    private static String block(int k) {
        return String.join("\n",
            "  do",
            "    local k = " + k,
            "    local s = 0",
            "    for i = 1, 20 + k % 7 do s = s + i * k end",
            "    for i = 10, 1, -(1 + k % 3) do s = s - i end",
            "    put(s)",
            "    local str = 'a' .. k .. 'b' .. (k * 0.5)",
            "    put(str) put(#str) put(-s) put(not (s > k))",
            "    local t = {x = k, y = 's' .. k}",
            "    put(t.x .. t.y)",
            "    for idx, val in ipairs({k, k + 1, k + 2}) do s = s + idx * val end",
            "    local i = 0",
            "    while true do i = i + 1; if i > k % 5 + 3 then break end; s = s + i end",
            "    repeat i = i - 1 until i <= 0",
            "    put(s % 7)",
            "    local a, b = helper(k, s)",
            "    put(a) put(b)",
            "    put(tailer(k % 10 + round % 3, 0))",
            "    local c, d = va(k, nil, 'z')",
            "    put(c) put(d)",
            "    local m1, m2 = mk(k), mk(k + 1)",
            "    put(m1 + m2) put(m1 == m2) put(m1 < m2) put(m1 <= m2) put(m1 .. m2) put(m1.foo)",
            "    put('x' < 'y') put(k == 'k') put(1 == 1.0) put(s ~= s) put('b' <= 'a')",
            "    put(math.floor(s / 3)) put(string.format('%d-%s', k, 'q')) put(string.sub('hello', 1 + k % 3))",
            "    local ok, err = pcall(function() local z = nil; return z.x end)",
            "    put(ok) put(err)",
            "    local ok2, e2 = pcall(error, 'boom' .. k)",
            "    put(ok2) put(e2)",
            "    put(co())",
            "    local f = function(x) return x + k end",
            "    put(f(round))",
            "    local nan = 0 / 0",
            "    put(nan == nan) put(nan < 1)",
            "    for q = 1, 3 do if q == 2 then put('two') elseif q > 2 then put('gt') else put('one') end end",
            "    put(('5') + 1)",
            "    put(rec(" + (k % 2 == 0 ? 20 : 60) + "))",
            "    local acc = ''",
            "    for key, val in pairs({p = 1}) do acc = acc .. key .. val end",
            "    put(acc)",
            "    G_ic = (G_ic or 0) + k",
            "    put(G_ic)",
            "    local mod = {a = 1}",
            "    for q = 1, 30 do",
            "      mod.a = q; put(mod.a)",
            "      if q == 10 then mod.a = nil; put(mod.a); mod.b = 2 end",
            "      if q == 20 then rawset(mod, 'a', 'x'); put(mod.a); mod.c = 1; mod.d = 2; mod.e = 3; put(mod.b) end",
            "    end",
            "    shared.v = round + k; put(shared.v); shared.v = nil; put(shared.v)",
            "    local sx = 0",
            "    for q = 1, #objs do sx = sx + objs[q].x end",
            "    put(sx)",
            "    local oldf = string.format",
            "    string.format = function() return 'F' end",
            "    put(string.format('%d', 1))",
            "    string.format = oldf",
            "    put(string.format('%d', 2))",
            "    if round % 50 == k then G_ic = nil end",
            "    put(#out)",
            "  end");
    }

    private static String source(int blocks) {
        StringBuilder sb = new StringBuilder(PRELUDE);
        for (int k = 1; k <= blocks; k++) sb.append(block(k)).append('\n');
        sb.append("  return table.concat(out, ',')\n");
        sb.append("end\n");
        sb.append("return big, function(round) return big(round) .. '|' .. big(round + 1) end\n");
        return sb.toString();
    }

    private static Object[] load(String src) throws Exception {
        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        thread.debugOwnerThread = Thread.currentThread();
        LuaClosure chunk = LuaCompiler.loadis(new StringReader(src), "splitcheck", env);
        Object[] r = thread.pcall(chunk, new Object[0]);
        if (!Boolean.TRUE.equals(r[0])) throw new IllegalStateException("chunk failed: " + java.util.Arrays.toString(r));
        return new Object[] {thread, r.length > 1 ? r[1] : null, r.length > 2 ? r[2] : null};
    }

    private static List<String> rounds(boolean jit, String src, int count) throws Exception {
        LuaJit.active = jit;
        LuaJit.directCalls = true;
        Object[] loaded = load(src);
        KahluaThread thread = (KahluaThread) loaded[0];
        LuaJitHot.target = thread;
        List<String> out = new ArrayList<>();
        // Enough rounds for the sampler (short windows in run.py) to pick the functions up part way through
        for (int round = 0; round < count; round++) {
            Object fn = round % 2 == 0 ? loaded[1] : loaded[2];
            Object[] r = thread.pcall(fn, new Object[] {(double) round});
            out.add(Boolean.TRUE.equals(r[0]) ? String.valueOf(r[1]) : "ERROR " + java.util.Arrays.toString(r));
        }
        return out;
    }

    private static int parity() throws Exception {
        int blocks = Integer.getInteger("blocks", 8);
        String src = source(blocks);
        LuaClosure probe = LuaCompiler.loadis(new StringReader(src), "probe", J2SEPlatform.getInstance().newEnvironment());
        int bigSize = probe.prototype.prototypes[probe.prototype.prototypes.length - 2].code.length;
        System.out.println("big function: " + bigSize + " Lua instructions, piece target " + LuaJitCompiler.PIECE_BYTES + " bytes");
        int count = Integer.getInteger("rounds", 3000);
        List<String> stock = rounds(false, src, count);
        List<String> jit = rounds(true, src, count);
        int bad = 0;
        for (int i = 0; i < stock.size(); i++) {
            if (!stock.get(i).equals(jit.get(i))) {
                bad++;
                if (bad <= 3) {
                    String s = stock.get(i), j = jit.get(i);
                    int at = 0;
                    while (at < Math.min(s.length(), j.length()) && s.charAt(at) == j.charAt(at)) at++;
                    int from = Math.max(0, at - 60);
                    System.out.println("FAIL round " + i + " differs at " + at + "\n  stock " + s.substring(from, Math.min(s.length(), at + 80))
                        + "\n  jit   " + j.substring(from, Math.min(j.length(), at + 80)));
                }
            }
        }
        if (stock.get(0).startsWith("ERROR")) {
            System.out.println("FAIL stock run errored: " + stock.get(0));
            bad++;
        }
        System.out.println("Lua compiler: " + LuaJit.stats() + ", entries " + LuaJit.entries.sum());
        System.out.println("inline caches: " + LuaInlineCache.report());
        if (LuaInlineCache.hits == 0) {
            System.out.println("FAIL inline caches never hit");
            bad++;
        }
        if (LuaJit.compiled.sum() == 0) {
            System.out.println("FAIL nothing compiled");
            bad++;
        }
        boolean wantSplit = LuaJitCompiler.PIECE_BYTES < 3000;
        if (wantSplit && LuaJit.split.sum() == 0) {
            System.out.println("FAIL piece target " + LuaJitCompiler.PIECE_BYTES + " but nothing was split");
            bad++;
        }
        if (LuaJit.largestPiece.get() > LuaJitCompiler.JIT_LIMIT) {
            System.out.println("FAIL a method is over " + LuaJitCompiler.JIT_LIMIT + " bytes");
            bad++;
        }
        System.out.println(bad == 0 ? "PASS parity (" + stock.size() + " rounds equal)" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }

    private static int alife(Path folder) throws Exception {
        MethodHandles.Lookup host = MethodHandles.privateLookupIn(KahluaThread.class, MethodHandles.lookup());
        KahluaTable env = J2SEPlatform.getInstance().newEnvironment();
        List<Path> files;
        try (Stream<Path> s = Files.walk(folder)) {
            files = s.filter(p -> p.toString().endsWith(".lua")).sorted().toList();
        }
        int functions = 0, compiled = 0, nothing = 0, split = 0, maxPieces = 0, tooBig = 0, bad = 0, parseFailed = 0;
        int largest = 0;
        String largestName = "";
        int[] sizeBuckets = new int[5]; // largest method: <2000, <4000, <6000, <=8000, >8000
        for (Path f : files) {
            LuaClosure chunk;
            try {
                chunk = LuaCompiler.loadis(new StringReader(Files.readString(f, StandardCharsets.UTF_8)), f.getFileName().toString(), env);
            } catch (Throwable t) {
                parseFailed++;
                continue;
            }
            List<Prototype> all = new ArrayList<>();
            collect(chunk.prototype, all);
            for (Prototype p : all) {
                functions++;
                String name = folder.relativize(f) + ":" + (p.lines != null && p.lines.length > 0 ? p.lines[0] : 0);
                LuaJitCompiler.Result r;
                try {
                    r = LuaJitCompiler.compile(p.code, name);
                } catch (LuaJitCompiler.TooBig t) {
                    tooBig++;
                    if (tooBig <= 5) System.out.println("  too big: " + name + " (" + p.code.length + " instructions): " + t.getMessage());
                    continue;
                } catch (Throwable t) {
                    bad++;
                    if (bad <= 5) System.out.println("FAIL compile " + name + ": " + t);
                    continue;
                }
                if (r == null) {
                    nothing++;
                    continue;
                }
                try {
                    MethodHandles.Lookup hidden = host.defineHiddenClass(r.bytes(), true, MethodHandles.Lookup.ClassOption.NESTMATE);
                    Object fn = hidden.findConstructor(hidden.lookupClass(), java.lang.invoke.MethodType.methodType(void.class)).invoke();
                    if (WARM && r.largest() >= WARM_FROM) warm(hidden, fn, p, env);
                } catch (Throwable t) {
                    bad++;
                    if (bad <= 5) System.out.println("FAIL define " + name + ": " + t);
                    continue;
                }
                compiled++;
                if (r.pieces() > 1) split++;
                maxPieces = Math.max(maxPieces, r.pieces());
                if (r.largest() > largest) {
                    largest = r.largest();
                    largestName = name;
                }
                int l = r.largest();
                sizeBuckets[l < 2000 ? 0 : l < 4000 ? 1 : l < 6000 ? 2 : l <= LuaJitCompiler.JIT_LIMIT ? 3 : 4]++;
            }
        }
        System.out.println(files.size() + " files (" + parseFailed + " not parsed), " + functions + " functions: compiled "
            + compiled + ", nothing to compile " + nothing + ", too big " + tooBig + ", split " + split
            + " (max " + maxPieces + " pieces)");
        System.out.println("largest method " + largest + " bytes (" + largestName + "); by largest method: <2000 "
            + sizeBuckets[0] + ", <4000 " + sizeBuckets[1] + ", <6000 " + sizeBuckets[2] + ", <=8000 " + sizeBuckets[3]
            + ", over " + sizeBuckets[4]);
        if (sizeBuckets[4] > 0) bad++;
        if (parseFailed > files.size() / 10) {
            System.out.println("FAIL too many files did not parse");
            bad++;
        }
        System.out.println(bad == 0 ? "PASS alife" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }

    // alife.warm: call every piece (and run) of each bigger function until C1 compiles it, with pc outside the piece so
    // it returns at once; PrintCompilation then names any method C1 refuses. Nothing of the function runs.
    private static final boolean WARM = Boolean.getBoolean("alife.warm");
    private static final int WARM_FROM = Integer.getInteger("alife.warmFrom", 1500);
    private static KahluaThread warmThread;

    private static void warm(MethodHandles.Lookup hidden, Object fn, Prototype p, KahluaTable env) throws Throwable {
        if (warmThread == null) warmThread = new KahluaThread(J2SEPlatform.getInstance(), env);
        se.krka.kahlua.vm.LuaCallFrame frame = new se.krka.kahlua.vm.LuaCallFrame(new se.krka.kahlua.vm.Coroutine());
        frame.closure = new LuaClosure(p, env);
        frame.pc = -1;
        for (java.lang.reflect.Method m : hidden.lookupClass().getDeclaredMethods()) {
            if (!m.getName().equals("run") && !m.getName().matches("p[0-9]+")) continue;
            java.lang.invoke.MethodHandle h = hidden.unreflect(m);
            for (int i = 0; i < 2500; i++) {
                int r = (int) h.invoke(fn, warmThread, frame, false);
                if (r != 0) throw new IllegalStateException(m.getName() + " returned " + r + " for pc -1");
            }
        }
    }

    private static void collect(Prototype p, List<Prototype> out) {
        out.add(p);
        if (p.prototypes != null) for (Prototype c : p.prototypes) collect(c, out);
    }

    private static final String HOT = String.join("\n",
        "local rows = {}",
        "for i = 1, 200 do rows[i] = {a = i % 11, b = i * 0.5, name = 'r' .. i} end",
        "local function score(r) if r.a > 5 then return r.a * r.b else return r.b - r.a end end",
        "return function()",
        "  local s = 0",
        "  for pass = 1, 20 do",
        "    for i = 1, #rows do local r = rows[i]; s = s + score(r); if r.name == 'r7' then s = s + 1 end end",
        "  end",
        "  return s",
        "end");

    // Shaped like mod code in game: a _G of thousands of entries, big module tables, globals and module fields read in
    // hot functions, objects with a dozen fields
    private static final String MODS = String.join("\n",
        "for i = 1, 6000 do _G['Junk' .. i] = {i} end",
        "ALife = {Config = {}, Util = {}, State = {}}",
        "for i = 1, 400 do ALife['F' .. i] = i; ALife.Config['opt' .. i] = i * 0.5 end",
        "ALife.Config.range = 30; ALife.Config.enabled = true",
        "function ALife.Util.dist(a, b) local dx, dy = a.x - b.x, a.y - b.y return math.sqrt(dx * dx + dy * dy) end",
        "function ALife.Util.ok(n) return n.alive and ALife.Config.enabled and not n.busy end",
        "local npcs = {}",
        "for i = 1, 300 do npcs[i] = {x = i % 37, y = i % 53, alive = i % 7 ~= 0, busy = i % 11 == 0, hp = 100, name = 'n' .. i,",
        "  faction = 'f' .. i % 5, mood = 0, target = nil, last = 0, kind = 'npc', id = i} end",
        "local player = {x = 10, y = 10}",
        "return function()",
        "  local hits = 0",
        "  for pass = 1, 5 do",
        "    for i = 1, #npcs do",
        "      local n = npcs[i]",
        "      if ALife.Util.ok(n) then",
        "        local d = ALife.Util.dist(n, player)",
        "        if d < ALife.Config.range then hits = hits + 1; n.mood = math.min(n.mood + 1, ALife.Config.opt10) end",
        "        if n.faction == 'f1' and type(n.target) == 'nil' then n.last = math.floor(d) end",
        "      end",
        "    end",
        "  end",
        "  return hits",
        "end");

    private static int speed() throws Exception {
        {
            double stock = time(false, MODS), jit = time(true, MODS);
            LuaInlineCache.active = false;
            double noIc = time(true, MODS);
            LuaInlineCache.active = true;
            System.out.printf("mod-shaped:   interpreted %.3f ms, compiled %.3f ms per call (%.2fx), without inline caches %.3f ms (%.2fx)%n",
                stock, jit, stock / jit, noIc, stock / noIc);
        }
        String src = source(Integer.getInteger("blocks", 8));
        double bigStock = time(false, src), bigJit = time(true, src);
        double hotStock = time(false, HOT), hotJit = time(true, HOT);
        LuaInlineCache.active = false;
        double bigNoIc = time(true, src), hotNoIc = time(true, HOT);
        LuaInlineCache.active = true;
        System.out.printf("big function: interpreted %.3f ms, compiled %.3f ms per call (%.2fx), without inline caches %.3f ms (%.2fx)%n",
            bigStock, bigJit, bigStock / bigJit, bigNoIc, bigStock / bigNoIc);
        System.out.printf("hot loop:     interpreted %.3f ms, compiled %.3f ms per call (%.2fx), without inline caches %.3f ms (%.2fx)%n",
            hotStock, hotJit, hotStock / hotJit, hotNoIc, hotStock / hotNoIc);
        System.out.println("Lua compiler: " + LuaJit.stats());
        return 0;
    }

    // ms per call of the chunk's first returned function, after warming up
    private static double time(boolean jit, String src) throws Exception {
        LuaJit.active = jit;
        LuaJit.directCalls = true;
        Object[] loaded = load(src);
        KahluaThread thread = (KahluaThread) loaded[0];
        LuaJitHot.target = thread;
        Object fn = loaded[1];
        long warmEnd = System.nanoTime() + 6_000_000_000L;
        int calls = 0;
        while (System.nanoTime() < warmEnd) {
            thread.pcall(fn, new Object[] {(double) calls++});
        }
        int timed = 0;
        long start = System.nanoTime(), stop = start + 4_000_000_000L;
        while (System.nanoTime() < stop) {
            Object[] r = thread.pcall(fn, new Object[] {(double) timed++});
            if (!Boolean.TRUE.equals(r[0])) throw new IllegalStateException(java.util.Arrays.toString(r));
        }
        return (System.nanoTime() - start) / 1e6 / timed;
    }
}
