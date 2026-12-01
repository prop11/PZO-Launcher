package com.pzoptimizer;

import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.integration.expose.LuaJavaInvoker;
import se.krka.kahlua.integration.expose.caller.MethodCaller;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaTableIterator;
import se.krka.kahlua.vm.KahluaThread;

/**
 * Offline check for FastJavaCalls, run with FjcTestAgent so Kahlua is patched exactly as in game:
 * 1. every Lua-to-Java call shape (types, nil, wrong counts, overloads, statics, globals, exceptions, inheritance)
 *    gives the same results, errors and side effects through the stock path and the generated one;
 * 2. a generated caller is built and passes the JVM verifier for every public method of every game class;
 * 3. which of the Java calls the given mods' Lua makes get a generated caller;
 * 4. stock vs fast timing.
 */
public final class FjcCheck {
    private static final String NL = System.lineSeparator();
    private final J2SEPlatform platform = J2SEPlatform.getInstance();
    private final KahluaTable env = platform.newEnvironment();
    private final KahluaThread thread = new KahluaThread(platform, env);
    private final KahluaConverterManager manager = new KahluaConverterManager();
    private zombie.Lua.LuaManager.Exposer exposer;
    private final fjc.Target target = new fjc.Target();
    private final fjc.Sub sub = new fjc.Sub();

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Throwable t) {
            // PZOLogger's uncaught handler drops the trace
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        FjcCheck check = new FjcCheck();
        check.setup();
        // Timing first: the last shapes trip a stock Kahlua pool bug that makes later stock calls fail
        check.benchmark();
        if (System.getenv("FJC_BENCH_ONLY") != null) System.exit(0);
        int differences = check.shapes();
        check.sampler();
        Map<String, List<String>> fast = check.sweep(Path.of(args[0]));
        for (int i = 1; i < args.length; i++) check.mods(Path.of(args[i]), fast);
        if (differences > 0) {
            System.out.println("FAILED: " + differences + " call shapes differ");
            System.exit(1);
        }
        System.out.println("PASS");
        System.exit(0);
    }

    private void setup() throws Exception {
        thread.debugOwnerThread = Thread.currentThread();
        zombie.Lua.KahluaNumberConverter.install(manager);
        new zombie.Lua.KahluaArrayConverter(platform, manager).install();
        exposer = new zombie.Lua.LuaManager.Exposer(manager, platform, env);
        zombie.ui.UIManager.defaultthread = thread;
        for (Class<?> c : new Class<?>[] {fjc.Target.class, fjc.Sub.class, fjc.Iface.class, Class.forName("fjc.Hidden"),
                Object.class, java.util.ArrayList.class, java.util.List.class}) {
            exposer.setExposed(c);
        }
        for (Class<?> c : new Class<?>[] {fjc.Target.class, fjc.Sub.class, Class.forName("fjc.Hidden"), java.util.ArrayList.class}) {
            exposer.exposeLikeJavaRecursively(c, env);
        }
        exposer.exposeGlobalFunctions(new fjc.Owner());
        env.rawset("t", target);
        env.rawset("sub", sub);
        if (FjcTestAgent.patched != 4) throw new AssertionError("Kahlua classes not patched: " + FjcTestAgent.patched);
    }

    private Object compile(String source) throws Exception {
        Object chunk = LuaCompiler.loadis(new StringReader(source), "fjc", env);
        Object[] r = thread.pcall(chunk, new Object[0]);
        if (!Boolean.TRUE.equals(r[0])) throw new AssertionError(source + ": " + java.util.Arrays.toString(r));
        return r.length > 1 ? r[1] : null;
    }

    // {expression, expected to take the fast path once warm}
    private static final Object[][] SHAPES = {
        {"t:add(1, 2)", true}, {"t:add(1.9, -2.9)", true}, {"t:add(2^40, 1)", true}, {"t:add(0/0, 1)", true},
        {"t:add(-0.5, 0.5)", true}, {"t:add('1', 2)", false}, {"t:add(true, 1)", false}, {"t:add(nil, 1)", false},
        {"t:add(1)", false}, {"t:add(1, 2, 3)", false}, {"t.add(1, 2)", false}, {"t.add(sub, 1, 2)", true},
        {"t:lng(2^53)", true}, {"t:lng(-1.5)", true}, {"t:lng(1e300)", true}, {"t:flt(1/3)", true}, {"t:flt(1e300)", true},
        {"t:dbl(0.1)", true}, {"t:negate(true)", true}, {"t:negate(false)", true}, {"t:negate(1)", false}, {"t:negate(nil)", false},
        {"t:str('a')", true}, {"t:str(nil)", true}, {"t:str(5)", false}, {"t:obj(t)", true}, {"t:obj(5)", true},
        {"t:obj(nil)", true}, {"t:obj({1, 2})", true}, {"t:obj('s')", true}, {"t:obj(true)", true},
        {"t:num(5)", true}, {"t:num('x')", false}, {"t:boxed(5)", false}, {"t:boxedD(5)", true}, {"t:boxedD(nil)", true},
        {"t:sh(5)", false}, {"t:by(5)", false}, {"t:ch(65)", false},
        {"t:retChar()", true}, {"t:retShort()", true}, {"t:retByte()", true}, {"t:retLong()", true}, {"t:retFloat()", true},
        {"t:touch()", true}, {"t:touch2(3, 'ab')", true}, {"t:touch2(3, nil)", true}, {"t:ints()", true},
        {"t:strs({'a', 'b'})", false}, {"t:list()", true}, {"t:nothing()", true}, {"t:boom(3)", true}, {"t:boomVoid()", true},
        {"t:self()", true}, {"t:other(t)", true}, {"t:other(sub)", true}, {"t:other(nil)", true}, {"t:other(5)", false},
        {"t:asIface(t)", true}, {"t:abs(4)", true}, {"t:dflt()", true}, {"sub:dflt()", true}, {"sub:add(1, 2)", true},
        {"t:inherited()", true}, {"sub:inherited()", true}, {"t:mix(1.5, 2.5, 3.5, 4.5, true, 'x', t)", true},
        {"t:mix(1, 2, 3, 4, 5, 'x', t)", false},
        {"t:over(1)", true}, {"t:over(1.5)", true}, {"t:over('s')", true}, {"t:over(t)", true}, {"t:over(sub)", true},
        {"t:over({})", true}, {"t:over(nil)", true}, {"t:over(1, 2)", true}, {"t:over(1.5, 2)", true},
        {"t:over('a', 2)", true}, {"t:overB(true)", true},
        {"t:overB(1)", true}, {"t:varargs('a', 'b')", false}, {"t:pushes(4)", false},
        {"Target.stat(3)", true}, {"Target.statOver(1)", true}, {"Target.statOver('x')", true}, {"Target.statBoom()", true},
        {"fjcGlobal(4)", true}, {"fjcGlobal('4')", false}, {"fjcGlobalStr('q')", true}, {"fjcGlobalOver(2)", true},
        {"fjcGlobalOver('z')", true}, {"t:hidden():value()", true}, {"t:toString() == t:toString()", true},
        {"t:equals(t)", true}, {"t:equals(nil)", true}, {"t:hashCode() == t:hashCode()", true}, {"t:getClass()", true},
        {"t:calls()", true}, {"ArrayList.new()", false},
        {"local l = ArrayList.new() l:add('a') l:add(2) return l:size(), l:get(0), l:get(1), l:contains('a')", true},
        {"local l = ArrayList.new() return l:get(5)", true},
        // Lua patching a Java class's methods while the lookup cache holds them
        {"local idx = getmetatable(t).__index local old = idx.add local a = t:add(1, 2) "
            + "idx.add = function(self, x, y) return -1 end local b = t:add(1, 2) idx.add = old return a, b, t:add(1, 2)", true},
        {"local idx = getmetatable(t).__index local a = t.zzz idx.zzz = 5 local b = t.zzz idx.zzz = nil return a, b, t.zzz", false},
        {"local mt = getmetatable(t) local old = mt.__index local x = t:calls() mt.__index = function(o, k) return 'fn:' .. k end "
            + "local a = t.anything mt.__index = old return a, t:calls() - x", true},
        {"local idx = getmetatable(sub).__index local m = getmetatable(idx) local a = sub.extra "
            + "setmetatable(idx, { __index = { extra = 7 } }) local b = sub.extra setmetatable(idx, m) return a, b, sub.extra, sub:add(1, 1)", true},
        {"local idx = getmetatable(t).__index local old = idx.self local s = 0 for i = 1, 50 do "
            + "if i % 7 == 0 then idx.self = function() return i end else idx.self = old end "
            + "local r = t:self() if r == t then s = s + 1 else s = s + r * 1000 end end idx.self = old return s", true},
        {"local idx = getmetatable(t).__index local old = idx.inherited idx.inherited = nil local a = t.inherited "
            + "idx.inherited = old return a == nil, t:inherited()", true},
        {"t.add == t.add, t.add ~= sub.add, t.nope, sub.nope", false},
        // Last on purpose: when no overload matches, stock MultiLuaJavaInvoker put the same pooled MethodArguments back
        // twice (fixed by FastJavaCallsPatch.fixDoublePut); POOL_BUG below checks that.
        {"t:over(true, 2)", false}, {"t:over(1, 2, 3)", false},
    };

    // Before the fix, stock failed these right after the pool bug above with the previous call's error
    private static final String[][] POOL_BUG = {
        {"fjcGlobal('4')", "fjcGlobalStr('q')"},
    };

    // Objects that sit in Kahlua's MethodArguments pool more than once
    private static int pooledTwice() throws Exception {
        java.lang.reflect.Field f = se.krka.kahlua.integration.expose.MethodArguments.class.getDeclaredField("Pools");
        f.setAccessible(true);
        int dupes = 0;
        for (Object pool : (Object[]) f.get(null)) {
            java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Object o : (java.util.List<?>) pool) if (!seen.add(o)) dupes++;
        }
        return dupes;
    }

    private int shapes() throws Exception {
        int differences = 0, fastShapes = 0;
        String only = System.getenv("FJC_ONLY");
        int from = Integer.parseInt(System.getenv().getOrDefault("FJC_FROM", "0"));
        int index = -1;
        for (Object[] shape : SHAPES) {
            String expr = (String) shape[0];
            index++;
            if (index < from || (only != null && !expr.contains(only))) continue;
            boolean wantFast = (Boolean) shape[1];
            String body = expr.startsWith("local ") ? expr : "return " + expr;
            Object fn = compile("return function() " + body + " end");

            setFast(false);
            String stock = once(fn);
            setFast(System.getenv("FJC_STOCK_ONLY") == null);
            for (int i = 0; i < FastJavaCalls.HOT + 8; i++) thread.pcall(fn, new Object[0]);
            FastJavaCalls.awaitBuilds();
            long before = FastJavaCalls.fastTried;
            String fast = once(fn);
            boolean wentFast = FastJavaCalls.fastTried > before;
            if (wentFast) fastShapes++;
            boolean same = stock.equals(fast);
            // A different result is a bug; a shape on the other path than expected means the check misses what it meant to test
            if (!same || wentFast != wantFast) {
                differences++;
                System.out.println((same ? "PATH  " : "DIFF  ") + expr + (wentFast ? " [fast]" : " [stock]")
                    + "\n   stock: " + stock + "\n    fast: " + fast);
            }
        }
        System.out.println("Call shapes: " + SHAPES.length + " checked, " + fastShapes + " on the fast path, "
            + differences + " differences; lookup cache " + LuaLookupCache.report());
        for (String[] bug : POOL_BUG) {
            Object fail = compile("return function() return " + bug[0] + " end");
            Object valid = compile("return function() return " + bug[1] + " end");
            Object noMatch = compile("return function() return t:over(true, 2) end");
            for (boolean fast : new boolean[] {false, true}) {
                FastJavaCalls.active = fast;
                thread.pcall(noMatch, new Object[0]);
                thread.pcall(fail, new Object[0]);
                String got = once(valid);
                int dupes = pooledTwice();
                boolean ok = got.startsWith("b:true ") && dupes == 0;
                System.out.println((ok ? "ok    " : "BUG   ") + bug[1] + " after a no-match overload and a failed call ("
                    + (fast ? "fast" : "stock") + "): " + got + ", pooled twice: " + dupes);
                if (!ok) differences++;
            }
        }
        return differences;
    }

    private static void setFast(boolean on) {
        FastJavaCalls.active = on;
        LuaLookupCache.active = on;
    }

    // One call: what pcall returned plus every side effect the targets count
    private String once(Object fn) {
        int calls = target.calls, subCalls = sub.calls, statics = fjc.Target.statics;
        FjcTestAgent.logged.clear();
        Object[] r = thread.pcall(fn, new Object[0]);
        StringBuilder sb = new StringBuilder();
        for (Object o : r) sb.append(describe(o, 0)).append(' ');
        for (Throwable t : FjcTestAgent.logged) sb.append("| logged ").append(t.getClass().getName()).append(": ").append(t.getMessage()).append(' ');
        sb.append("| calls+").append(target.calls - calls).append(" sub+").append(sub.calls - subCalls)
            .append(" static+").append(fjc.Target.statics - statics);
        return sb.toString();
    }

    private static String describe(Object o, int depth) {
        if (o == null) return "nil";
        if (o instanceof fjc.Sub) return "<sub>";
        if (o instanceof fjc.Target) return "<t>";
        if (o instanceof Double d) return "n:" + Double.doubleToRawLongBits(d) + "(" + d + ")";
        if (o instanceof String s) return "s:" + s;
        if (o instanceof Boolean b) return "b:" + b;
        if (o instanceof Throwable t) {
            if (System.getenv("FJC_TRACE") != null) t.printStackTrace(System.out);
            return "ex:" + t.getClass().getName() + ":" + t.getMessage();
        }
        if (o instanceof KahluaTable t) {
            if (depth > 3) return "{...}";
            TreeMap<String, String> rows = new TreeMap<>();
            KahluaTableIterator it = t.iterator();
            while (it.advance()) rows.put(describe(it.getKey(), depth + 1), describe(it.getValue(), depth + 1));
            return "t" + rows;
        }
        // Fresh objects differ in identity from run to run, so only the two shared targets are named by it
        return o.getClass().getName() + ":" + o;
    }

    private void benchmark() throws Exception {
        String[][] loops = {
            {"t:add(i, 1)", "two int arguments"}, {"t:dbl(i)", "one double"}, {"t:self()", "no arguments, object result"},
            {"t:over(i)", "overloaded name"}, {"t:str('a')", "string"}, {"fjcGlobal(i)", "global function"},
            {"Target.stat(i)", "static method"},
        };
        System.out.println("Timing, 2,000,000 calls each (median of 5): stock / fast calls / fast calls + lookup cache");
        for (String[] loop : loops) {
            Object fn = compile("return function(n) local s = 0 for i = 1, n do local v = " + loop[0] + " end return s end");
            setFast(true);
            thread.pcall(fn, new Object[] {1000.0});
            FastJavaCalls.awaitBuilds();
            double[][] ms = new double[3][5];
            for (int round = 0; round < 7; round++) {
                for (int mode = 0; mode < 3; mode++) {
                    if (System.getenv("FJC_MODE") != null && mode != Integer.parseInt(System.getenv("FJC_MODE"))) continue;
                    FastJavaCalls.active = mode >= 1;
                    LuaLookupCache.active = mode == 2;
                    long a = System.nanoTime();
                    Object[] r = thread.pcall(fn, new Object[] {2_000_000.0});
                    long b = System.nanoTime();
                    if (!Boolean.TRUE.equals(r[0])) throw new AssertionError(loop[0] + " failed: " + java.util.Arrays.toString(r));
                    if (round >= 2) ms[mode][round - 2] = (b - a) / 1e6;
                }
            }
            for (double[] m : ms) java.util.Arrays.sort(m);
            System.out.printf(java.util.Locale.ROOT, "  %-28s %7.1f / %7.1f / %7.1f ms  (%.1fx, %.1fx)%n",
                loop[1], ms[0][2], ms[1][2], ms[2][2], ms[0][2] / ms[1][2], ms[0][2] / ms[2][2]);
        }
        setFast(true);
    }

    // The benchmark's Lua sampler against a known hot function: it has to come out on top
    private void sampler() throws Exception {
        compile("function fjcHotLoop(n) local s = 0 for i = 1, n do s = s + t:add(i, 1) end return s end "
            + "function fjcOuter(n) return fjcHotLoop(n) end");
        zombie.Lua.LuaManager.thread = thread;
        LuaSampler.start(200);
        LuaSampler.measuring = true;
        // Long enough for a few hundred samples even where the OS timer only ticks every 15 ms (offline, no PZO timer)
        thread.pcall(env.rawget("fjcOuter"), new Object[] {40_000_000.0});
        String summary = LuaSampler.finish(Path.of(".").toFile());
        zombie.Lua.LuaManager.thread = null;
        List<String> lines = Files.readAllLines(Path.of("lua_profile.txt"));
        int header = lines.indexOf("Lua functions by self time:");
        String self = header >= 0 && header + 1 < lines.size() ? lines.get(header + 1) : "";
        System.out.println("Lua sampler: " + summary + NL + "  " + lines.get(0) + NL + "  top self: " + self.trim());
        if (!self.contains("fjcHotLoop")) throw new AssertionError("sampler did not find the hot Lua function");
    }

    // Every public method of every public game class, as the exposer would wrap it: name -> refusal reasons ("" = built)
    private Map<String, List<String>> sweep(Path gameJar) throws Exception {
        Map<String, List<String>> byName = new HashMap<>();
        Map<String, Integer> reasons = new TreeMap<>();
        int classes = 0, methods = 0, built = 0, errors = 0;
        List<String> errorSamples = new ArrayList<>();
        ClassLoader loader = FjcCheck.class.getClassLoader();
        try (JarFile jar = new JarFile(gameJar.toFile())) {
            for (JarEntry e : java.util.Collections.list(jar.entries())) {
                String n = e.getName();
                if (!n.startsWith("zombie/") || !n.endsWith(".class")) continue;
                Class<?> c;
                try {
                    c = Class.forName(n.substring(0, n.length() - 6).replace('/', '.'), false, loader);
                } catch (Throwable t) {
                    continue;
                }
                if (!Modifier.isPublic(c.getModifiers()) || c.isAnnotation()) continue;
                Method[] all;
                try {
                    all = c.getMethods();
                } catch (Throwable t) {
                    continue;
                }
                classes++;
                for (Method m : all) {
                    // The exposer wraps each class's full getMethods(); inherited ones are checked on their own class
                    if (m.getDeclaringClass() != c) continue;
                    methods++;
                    boolean isStatic = Modifier.isStatic(m.getModifiers());
                    String outcome;
                    try {
                        LuaJavaInvoker inv = new LuaJavaInvoker(exposer, manager, c, m.getName(), new MethodCaller(m, null, !isStatic));
                        FastJavaCalls.refusal = null;
                        FastJavaCalls.Fn fn = FastJavaCalls.generate(inv);
                        if (fn != null) {
                            built++;
                            outcome = "";
                        } else {
                            outcome = String.valueOf(FastJavaCalls.refusal);
                            reasons.merge(outcome, 1, Integer::sum);
                        }
                    } catch (Throwable t) {
                        errors++;
                        outcome = "error";
                        if (errorSamples.size() < 10) errorSamples.add(c.getName() + "." + m.getName() + ": " + t);
                    }
                    byName.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(outcome);
                }
            }
        }
        System.out.println("Game classes: " + classes + " public classes, " + methods + " methods, " + built
            + " generated and verified, " + errors + " failed to generate");
        System.out.println("  left to Kahlua: " + reasons);
        for (String s : errorSamples) System.out.println("  FAILED " + s);
        if (errors > 0) throw new AssertionError(errors + " generated callers failed");
        return byName;
    }

    private static final Pattern METHOD_CALL = Pattern.compile(":\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");

    // Call sites obj:name( in a mod's Lua, against the game methods with that name
    private void mods(Path root, Map<String, List<String>> byName) throws Exception {
        int sites = 0, javaSites = 0, fastSites = 0, files = 0;
        Map<String, Integer> slowNames = new HashMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.filter(x -> x.toString().endsWith(".lua"))::iterator) {
                files++;
                String text = new String(Files.readAllBytes(p), java.nio.charset.StandardCharsets.ISO_8859_1);
                Matcher m = METHOD_CALL.matcher(text);
                while (m.find()) {
                    sites++;
                    List<String> outcomes = byName.get(m.group(1));
                    if (outcomes == null) continue;
                    javaSites++;
                    if (outcomes.contains("")) fastSites++;
                    else slowNames.merge(m.group(1), 1, Integer::sum);
                }
            }
        }
        List<Map.Entry<String, Integer>> top = new ArrayList<>(slowNames.entrySet());
        top.sort((a, b) -> b.getValue() - a.getValue());
        System.out.printf(java.util.Locale.ROOT, "%s: %d Lua files, %d obj:method( sites, %d name a game method,"
                + " %d of those (%.1f%%) have a generated caller%n", root.getFileName(), files, sites, javaSites, fastSites,
            javaSites == 0 ? 0 : 100.0 * fastSites / javaSites);
        if (!top.isEmpty()) System.out.println("  most-used names left to Kahlua: " + top.subList(0, Math.min(8, top.size())));
    }
}
