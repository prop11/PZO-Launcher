package com.pzoptimizer.alife;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Random;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.luaj.compiler.LuaCompiler;

public final class ParityCheck {
    private final J2SEPlatform platform = J2SEPlatform.getInstance();
    private final KahluaTable env = platform.newEnvironment();
    private final KahluaThread lua = new KahluaThread(platform, env);
    private final ALifeExtension extension = new ALifeExtension();

    private ParityCheck() {
        lua.debugOwnerThread = Thread.currentThread();
    }

    public static void main(String[] args) throws Exception {
        ParityCheck check = new ParityCheck();
        Path root = Path.of(args[0]);
        check.perception(root);
        check.openings(root);
        check.binding(Path.of(args[1]));
        try {
            GateCheck.run(root);
        } catch (Throwable t) {
            // PZOLogger's uncaught handler drops the trace
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private Object compile(String text) throws Exception {
        return LuaCompiler.loadis(new StringReader(text), "AmodParity.lua", env);
    }

    private Object eval(String text) throws Exception {
        return call(compile(text));
    }

    private Object call(Object fn, Object... args) {
        Object[] result = lua.pcall(fn, args);
        if (!Boolean.TRUE.equals(result[0])) throw new AssertionError(java.util.Arrays.toString(result));
        return result.length > 1 ? result[1] : null;
    }

    private String patched(String path, String original) throws Exception {
        if (!extension.readsLuaSource(path)) throw new AssertionError(path);
        String changed = extension.rewriteLuaSource(path, original);
        if (changed.equals(original)) throw new AssertionError("source hook did not apply to " + path);
        compile(original);
        compile(changed);
        String altered = original + "\n-- changed";
        if (extension.rewriteLuaSource(path, altered) != altered) throw new AssertionError("version gate");
        return changed;
    }

    private static String between(String text, String start, String end, int from) {
        int a = text.indexOf(start, from);
        int b = text.indexOf(end, a);
        if (a < 0 || b < 0) throw new AssertionError(start + " / " + end);
        return text.substring(a, b);
    }

    private Object shortlist(String source) throws Exception {
        int from = source.indexOf("local shortlist, shortlistCount = {}, 0");
        String body = between(source, "                local bodies = snapshot.bodies",
            "\n            end)\n        end\n        table.sort(shortlist", from);
        return eval("return function(snapshot, shell, ox, oy, oz, range, cap, recycle)\n"
            + "local pzoAmodCellOrder, pzoAmodBuildCells = Perception.cellOrder, Perception.buildCells\n"
            + "Perception.maximumZombieCandidates = cap\n"
            + "local shortlist, shortlistCount, worst = {}, 0, range * range\n"
            + body + "\ntable.sort(shortlist, Perception.nearerFirst)\nreturn shortlist\nend");
    }

    private KahluaTable row(Object object, double x, double y, double z) {
        KahluaTable row = platform.newTable();
        row.rawset("body", object);
        row.rawset("x", x);
        row.rawset("y", y);
        row.rawset("z", z);
        return row;
    }

    private void perception(Path root) throws Exception {
        String path = "media/lua/server/ProjectALife/Senses/ALifePerception.lua";
        String source = Files.readString(root.resolve(path));
        String changed = patched(path, source);
        eval("Perception = { nearerFirst = function(a, b) return a.flat < b.flat end,"
            + " takeRow = function(body, flat) return {body=body, flat=flat} end, giveRow = function() end }\n"
            + between(source, "Perception.cellSize = 16", "function Perception.nearbyActors", 0));
        KahluaTable bridge = (KahluaTable) extension.modApi("alife.bind", null, null, null);
        env.rawset("PZOAmodOptimBridge", bridge);
        eval("""
            nativeHits = 0
            local native = PZOAmodOptimBridge.shortlist
            PZOAmodOptimBridge.shortlist = function(...)
                local result = native(...)
                if result then nativeHits = nativeHits + 1 end
                return result
            end
            """);
        Object baseline = shortlist(source), accelerated = shortlist(changed);
        Random rng = new Random(721742);
        int trials = 0;
        for (int sample = 0; sample < 150; sample++) {
            int size = sample < 6 ? sample : rng.nextInt(2500);
            KahluaTable rows = platform.newTable();
            KahluaTable snapshot = platform.newTable();
            snapshot.rawset("bodies", rows);
            snapshot.rawset("pzoAmodRevision", platform.newTable());
            for (int i = 1; i <= size; i++) {
                int extent = sample % 3 == 0 ? 18 : 272;
                int x = rng.nextInt(-extent, extent + 1), y = rng.nextInt(-extent, extent + 1);
                rows.rawset(i, row(new Object(), x, y, rng.nextInt(-1, 3)));
            }
            for (int q = 0; q < 12; q++) {
                Object shell = q % 2 == 0 && size > 0 ? ((KahluaTable) rows.rawget(1)).rawget("body") : new Object();
                double radius = switch (q % 4) { case 0 -> 0; case 1 -> 5; case 2 -> 32; default -> 96.5; };
                double ox = q % 3 == 0 ? 0 : rng.nextInt(-20, 20) + 0.5;
                double oy = q % 3 == 0 ? 0 : rng.nextInt(-20, 20) - 0.5;
                double oz = q % 2;
                double cap = switch (q % 3) { case 0 -> 8; case 1 -> 48; default -> 128; };
                Object[] args = {snapshot, shell, ox, oy, oz, radius, cap, q % 2 == 0};
                KahluaTable want = (KahluaTable) call(baseline, args);
                KahluaTable got = (KahluaTable) call(accelerated, args);
                if (want.len() != got.len()) throw new AssertionError("count for " + size + "/" + q);
                for (int i = 1; i <= want.len(); i++) {
                    KahluaTable a = (KahluaTable) want.rawget(i), b = (KahluaTable) got.rawget(i);
                    if (a.rawget("body") != b.rawget("body") || !a.rawget("flat").equals(b.rawget("flat"))) {
                        throw new AssertionError("row " + i + " for " + size + "/" + q);
                    }
                }
                trials++;
            }
        }
        if (!Double.valueOf(trials).equals(env.rawget("nativeHits"))) throw new AssertionError("native path was bypassed");
        System.out.println("Perception matched the installed Lua for " + trials + " queries");
        env.rawset("benchSnapshot", benchmarkSnapshot());
        env.rawset("benchBaseline", baseline);
        env.rawset("benchAccelerated", accelerated);
        eval("""
            function benchQueries(fn, count)
                local total = 0
                for i = 1, count do
                    local items = fn(benchSnapshot, nil, i % 11, i % 23, 0, 42, 48, false)
                    total = total + #items
                end
                return total
            end
            """);
        call(env.rawget("benchQueries"), baseline, 500.0);
        call(env.rawget("benchQueries"), accelerated, 500.0);
        double[] stock = new double[5], fast = new double[5];
        for (int round = 0; round < stock.length; round++) {
            stock[round] = timeQueries(baseline);
            fast[round] = timeQueries(accelerated);
        }
        java.util.Arrays.sort(stock);
        java.util.Arrays.sort(fast);
        System.out.printf(java.util.Locale.ROOT,
            "Offline perception, 2000 bodies, median of 5 x 1000 queries: Lua %.1f ms, Java batch %.1f ms%n",
            stock[2], fast[2]);
    }

    private KahluaTable benchmarkSnapshot() {
        KahluaTable rows = platform.newTable();
        Random rng = new Random(415);
        for (int i = 1; i <= 2000; i++) {
            rows.rawset(i, row(new Object(), rng.nextInt(-49, 50), rng.nextInt(-49, 50), rng.nextInt(0, 2)));
        }
        KahluaTable snapshot = platform.newTable();
        snapshot.rawset("bodies", rows);
        snapshot.rawset("pzoAmodRevision", platform.newTable());
        return snapshot;
    }

    private double timeQueries(Object function) {
        long start = System.nanoTime();
        Object count = call(env.rawget("benchQueries"), function, 1000.0);
        if (!Double.valueOf(48_000).equals(count)) throw new AssertionError(count);
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    private void openings(Path root) throws Exception {
        String path = "media/lua/server/ProjectALife/Combat/ALifeCombatApproach.lua";
        String source = Files.readString(root.resolve(path));
        String changed = patched(path, source);
        eval("Combat = {}\n" + between(source, "function Combat.openingWithin", "function Combat.nearOpening", 0));
        Object baseline = ((KahluaTable) env.rawget("Combat")).rawget("openingWithin");
        eval(between(changed, "function Combat.openingWithin", "function Combat.nearOpening", 0));
        Object fallback = ((KahluaTable) env.rawget("Combat")).rawget("openingWithin");
        eval("""
            function testGrid(source)
                local squareMeta = { __index = {
                    getBuilding = function(self) return self.building end,
                    getDoorTo = function(self, to) return self.east and to.x > self.x and self.east or nil end,
                    getWindowTo = function(self, to) return self.south and to.y > self.y and self.south or nil end,
                    getWindowFrameTo = function(self, to) return self.frame and to.y > self.y and self.frame or nil end,
                } }
                for _, square in pairs(source) do setmetatable(square, squareMeta) end
                return { getGridSquare = function(_, x, y) return source[(x + 32) * 64 + y + 32] end }
            end
            """);
        Random rng = new Random(30417);
        Object building = new Object();
        int trials = 0;
        int matches = 0;
        for (int sample = 0; sample < 65; sample++) {
            KahluaTable squares = platform.newTable();
            for (int x = -12; x <= 12; x++) {
                for (int y = -12; y <= 12; y++) {
                    if (rng.nextInt(4) == 0) continue;
                    KahluaTable square = platform.newTable();
                    square.rawset("x", (double) x);
                    square.rawset("y", (double) y);
                    if (rng.nextInt(3) == 0) square.rawset("building", building);
                    if (rng.nextInt(32) == 0) square.rawset("east", true);
                    if (rng.nextInt(32) == 0) square.rawset("south", true);
                    if (rng.nextInt(32) == 0) square.rawset("frame", true);
                    squares.rawset((x + 32) * 64 + y + 32, square);
                }
            }
            Object cell = call(env.rawget("testGrid"), squares);
            for (int q = 0; q < 20; q++) {
                double x = rng.nextInt(-16, 17) * 0.5;
                double y = rng.nextInt(-16, 17) * 0.5;
                double r = q % 3 == 0 ? 0.5 : rng.nextInt(24) * 0.25;
                Object[] args = {cell, x, y, 0.0, building, r};
                Object expected = call(baseline, args);
                if (!expected.equals(call(fallback, args))) throw new AssertionError("opening fallback");
                boolean result = OpeningQuery.find(x, y, r, (sx, sy) ->
                    (KahluaTable) squares.rawget((sx + 32) * 64 + sy + 32),
                    (a, b) -> (a.rawget("building") == building) != (b.rawget("building") == building)
                        && ((a.rawget("east") != null && (double) b.rawget("x") > (double) a.rawget("x"))
                         || ((a.rawget("south") != null || a.rawget("frame") != null)
                             && (double) b.rawget("y") > (double) a.rawget("y"))));
                if (!expected.equals(result)) throw new AssertionError("opening geometry");
                if (result) matches++;
                trials++;
            }
        }
        if (matches == 0 || matches == trials) throw new AssertionError("expected positive and negative openings");
        System.out.println("Opening query matched the installed Lua for " + trials + " queries");
    }

    private void binding(Path bootstrap) throws Exception {
        Object bridge = env.rawget("PZOAmodOptimBridge");
        env.rawset("PZOAmodOptimBridge", null);
        env.rawset("testBridge", bridge);
        eval("""
            require = function() end
            PZOApi = { isEngineActive = function() return true end }
            PZOEngine = { modApi = function() return testBridge end }
            getActivatedMods = function()
                return { size = function() return #testMods end,
                    get = function(_, i) return testMods[i + 1] end }
            end
            testMods = {'MPOptimizer', 'ProjectALifeNPCs'}
            """);
        Object plugin = compile(Files.readString(bootstrap));
        call(plugin);
        if (env.rawget("PZOAmodOptimBridge") != null) throw new AssertionError("disabled mod bound");
        eval("testMods[3] = 'PZOAmodOptim'");
        call(plugin);
        if (env.rawget("PZOAmodOptimBridge") != bridge) throw new AssertionError("Lua bridge did not bind");
        System.out.println("Both guarded files compiled and the companion dependency gate worked");
    }
}
