package com.pzoptimizer.alife;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;

/**
 * Loads the installed A-Life flag, noise and square-queue files twice, once untouched and once patched with the Java
 * side bound, runs the same random work through both and checks they end in the same state.
 */
final class OffloadCheck {
    private final J2SEPlatform platform = J2SEPlatform.getInstance();
    private final KahluaTable env = platform.newEnvironment();
    private final KahluaThread lua = new KahluaThread(platform, env);

    private OffloadCheck(Path root, boolean patched) throws Exception {
        lua.debugOwnerThread = Thread.currentThread();
        ALifeExtension extension = new ALifeExtension();
        load("prelude", PRELUDE);
        if (patched) env.rawset("PZOAmodOptimBridge", extension.modApi("alife.bind", null, null, null));
        for (String file : new String[] {"shared/ProjectALife/Core/ALifeExperiments.lua",
                "shared/ProjectALife/Experimental/ALifeAnimTestData.lua", "shared/ProjectALife/Experimental/ALifeAnimTest.lua",
                "shared/ProjectALife/Core/ALifeHandlers.lua", "shared/ProjectALife/Core/ALifeSquareLoad.lua",
                "server/ProjectALife/Senses/ALifeInvestigation.lua"}) {
            String path = "media/lua/" + file;
            String source = Files.readString(root.resolve(path)).replace("\r\n", "\n");
            String text = patched ? extension.rewriteLuaSource(path, source) : source;
            if (text.lines().count() != source.lines().count()) throw new AssertionError("line numbers moved in " + file);
            if (patched && text.equals(source) != file.endsWith("Experiments.lua")
                    && !file.endsWith("Data.lua") && !file.endsWith("Handlers.lua")) throw new AssertionError("not patched: " + file);
            load(file, text);
        }
        load("setup", SETUP);
        if (patched) load("install", "assert(PZOAmodOptimBridge.installFlags(ProjectALife) == true, 'flag check not installed')\n"
            + "assert(PZOAmodOptimBridge.installFlags(ProjectALife) == false, 'flag check installed twice')\n"
            + "assert(type(ProjectALife.Experiments.enabled) == 'function')\n"
            + "for _, name in ipairs({'sweepMarks', 'echoMark', 'skipSquares'}) do local fn = PZOAmodOptimBridge[name]\n"
            + "PZOAmodOptimBridge[name] = function(...) local a, b = fn(...)\n"
            + "if a ~= nil and a ~= 0 and a ~= false then hits[name] = (hits[name] or 0) + 1 end return a, b end end");
    }

    private Object load(String name, String text) throws Exception {
        return call(LuaCompiler.loadis(new StringReader(text), name, env));
    }

    private Object call(Object fn, Object... args) {
        Object[] result = lua.pcall(fn, args);
        if (!Boolean.TRUE.equals(result[0])) throw new AssertionError(java.util.Arrays.toString(result));
        return result.length > 1 ? result[1] : null;
    }

    static void run(Path root) throws Exception {
        // GateCheck's host reads test squares, which are tables
        OffloadCheck stock = new OffloadCheck(root, false), fast = new OffloadCheck(root, true);
        for (String what : new String[] {"flags", "marks", "squares"}) {
            for (int seed = 1; seed <= (what.equals("flags") ? 40 : 1500); seed++) {
                Object want = stock.call(stock.env.rawget(what), (double) seed);
                Object got = fast.call(fast.env.rawget(what), (double) seed);
                if (want.equals(got)) continue;
                String a = want.toString(), b = got.toString();
                int at = 0;
                while (at < Math.min(a.length(), b.length()) && a.charAt(at) == b.charAt(at)) at++;
                throw new AssertionError(what + " seed " + seed + " differs\n lua:  ..."
                    + a.substring(Math.max(0, at - 200), Math.min(a.length(), at + 200)) + "\n java: ..."
                    + b.substring(Math.max(0, at - 200), Math.min(b.length(), at + 200)));
            }
        }
        KahluaTable hits = (KahluaTable) fast.env.rawget("hits");
        for (String name : new String[] {"sweepMarks", "echoMark", "skipSquares"}) {
            if (!(hits.rawget(name) instanceof Double n) || n < 100) throw new AssertionError(name + " barely ran: " + hits.rawget(name));
        }
        System.out.println("Flag checks, noise marks and the square queue matched the installed Lua (" + hits.rawget("sweepMarks")
            + " sweeps, " + hits.rawget("echoMark") + " echoes, " + hits.rawget("skipSquares") + " square skips)");
        // Timed without the counting wrappers
        fast = new OffloadCheck(root, true);
        fast.load("unwrap", "PZOAmodOptimBridge.sweepMarks, PZOAmodOptimBridge.echoMark, PZOAmodOptimBridge.skipSquares = nil, nil, nil");
        KahluaTable bridge = (KahluaTable) fast.env.rawget("PZOAmodOptimBridge");
        KahluaTable clean = (KahluaTable) new ALifeExtension().modApi("alife.bind", null, null, null);
        for (String name : new String[] {"sweepMarks", "echoMark", "skipSquares"}) bridge.rawset(name, clean.rawget(name));
        for (String what : new String[] {"benchFlags", "benchMarks", "benchSquares"}) {
            double[] a = new double[5], b = new double[5];
            for (int round = -3; round < 5; round++) {
                double s = time(stock, what), f = time(fast, what);
                if (round >= 0) { a[round] = s; b[round] = f; }
            }
            java.util.Arrays.sort(a);
            java.util.Arrays.sort(b);
            System.out.printf(Locale.ROOT, "Offline %s, median of 5: Lua %.1f ms, Java %.1f ms%n", what, a[2], b[2]);
        }
    }

    private static double time(OffloadCheck check, String what) {
        Object fn = check.env.rawget(what);
        long start = System.nanoTime();
        check.call(fn);
        return (System.nanoTime() - start) / 1e6;
    }

    private static final String PRELUDE = """
        ProjectALife = { TestLab = {}, Catalog = {}, Perf = nil }
        require = function() end
        print = function() end
        clock = 1000000
        hits = {}
        getTimestampMs = function() return clock end
        SandboxVars = { ALife = {} }
        ProjectALife.Profiler = { sampling = false, handlerSampling = false, nowMs = function() return clock end,
            handlerSpan = function() end }
        ProjectALife.FeatureGate = { flag = function() return true end, number = function(_, default) return default end }
        """;

    private static final String SETUP = """
        local function lcg(seed)
            local s = seed % 2147483646 + 1
            return function(n)
                s = (s * 16807) % 2147483647
                return s % n
            end
        end
        local function show(v, depth)
            if type(v) ~= "table" then return tostring(v) end
            if v.__id ~= nil then return "<" .. v.__id .. ">" end
            if depth > 3 then return "<cut>" end
            local parts = {}
            for k, value in pairs(v) do
                if type(value) ~= "function" then parts[#parts + 1] = show(k, depth + 1) .. "=" .. show(value, depth + 1) end
            end
            table.sort(parts)
            return "{" .. table.concat(parts, ",") .. "}"
        end

        local lab, T = ProjectALife.Experiments, ProjectALife.AnimTest
        local names = {}
        for name in pairs(lab.features) do names[#names + 1] = name end
        table.sort(names)
        names[#names + 1] = "no_such_row"
        T.scopers[1] = { name = "x", forced = { anim4_look = true, talk_refresh_once = true }, on = function() return true end }
        T.data.forced = T.data.forced or {}
        T.data.forced.sleep_pace = true

        function flags(seed)
            local r, out = lcg(seed), {}
            SandboxVars.ALife.Feature_CustomAnimations = r(2) == 0
            clock = clock + 1
            T.scope = nil
            if r(3) == 0 then
                T.scope = { __id = "shell" }
                T.kinds[T.scope] = r(2) == 0 and "test" or "x"
            end
            T.retired = r(2) == 0
            T.mainIds[1] = true
            ProjectALife.Catalog.MOD_ID = 1
            ProjectALife.TestLab.devBuild = function() return false end
            for index = 1, #names do
                local row = lab.features[names[index]]
                if row ~= nil and r(5) == 0 then row.enabled = r(2) == 0 end
                out[index] = tostring(lab.enabled(names[index]))
            end
            out[#out + 1] = tostring(lab.enabled(nil == 1)) .. tostring(T.metrics.forced)
            T.scope = nil
            return table.concat(out, ",")
        end

        local I = ProjectALife.Investigation
        function marks(seed)
            local r = lcg(seed)
            if seed % 25 == 1 then I.reset() I.sequence = 0 end
            lab.features.perf14_sound_hooks.enabled = seed % 50 < 25
            local kinds = { "noise", "noise", "noise", "contact", "shout", "glass" }
            local out = {}
            for _ = 1, 8 do
                clock = clock + r(150)
                local x, y, z = r(6) * 45 - 90, r(3) * 60, r(2)
                if r(3) == 0 then out[#out + 1] = tostring(I.onWorldSound(x, y, z, 10 + r(40), 5, nil))
                else
                    out[#out + 1] = tostring(I.note(x, y, z, 10 + r(30), 500 + r(9000), r(2) == 0 and "g" .. r(3) or nil,
                        kinds[r(6) + 1], nil, nil))
                end
            end
            return table.concat(out, ",") .. show(I.marks, 0)
        end

        local L = ProjectALife.SquareLoad
        local calls
        local chunks = {}
        for i = 1, 5 do chunks[i] = { __id = "chunk" .. i } end
        local function consumer(name, opts)
            L.add(name, function(square)
                calls[#calls + 1] = name .. square.id
                clock = clock + square.cost
                if square.fails == name then error("planted", 0) end
                if L.gated and square.done then return L.SKIP_CHUNK end
            end, opts)
        end
        consumer("fire")
        consumer("safe")
        consumer("picked", { need = "building" })
        consumer("anim", { need = "body" })
        consumer("uses", { need = "body" })
        local function square(id, r)
            local s = { __id = "s" .. id, id = id, isSquare = true, static = {}, cost = r(12) == 0 and 1 or 0, done = r(8) ~= 0 }
            s.chunk = r(15) ~= 0 and chunks[math.floor(id / 24) % 5 + 1] or nil
            if r(9) == 0 then s.building = { __id = "b" } end
            if r(10) == 0 then s.static[1] = { __id = "body" } if r(2) == 0 then s.dead = s.static[1] end end
            if r(60) == 0 then s.fails = "safe" end
            s.static.size = nil
            s.getChunk = function(self) return self.chunk end
            s.getBuilding = function(self) return self.building end
            s.getDeadBody = function(self) return self.dead end
            s.getStaticMovingObjects = function(self)
                local n = #self.static
                return { size = function() return n end }
            end
            return s
        end
        function squares(seed)
            local r = lcg(seed)
            calls = {}
            lab.features.perfh_square_ctx.enabled = true
            lab.features.perfh_square_bodies.enabled = r(2) == 0
            lab.features.perf18_square_gate.enabled = r(8) ~= 0
            ProjectALife.Profiler.sampling = r(10) == 0
            for id = 1, r(160) do L.onSquare(square(id, r)) end
            local out = {}
            for _ = 1, 3 do
                local ok, done = pcall(L.drain, r(6) == 0)
                out[#out + 1] = tostring(ok) .. tostring(done)
            end
            local state = {}
            for _, key in ipairs({ "head", "tail", "count", "round", "stamp", "timedCalls", "lastError", "current", "bodyList", "chunk" }) do
                state[key] = L[key]
            end
            return table.concat(out, ",") .. table.concat(calls, ",") .. show(state, 0) .. show(L.ring, 0) .. show(L.metrics, 0)
        end

        function benchFlags()
            local c = #names
            for i = 1, 200000 do lab.enabled(names[i % c + 1]) end
        end
        function benchMarks()
            I.reset()
            for i = 1, 20000 do
                clock = clock + 50
                I.onWorldSound(i % 40 * 37, i % 7 * 90, 0, 20, 5, nil)
            end
        end
        function benchSquares()
            calls = {}
            lab.features.perfh_square_ctx.enabled = true
            lab.features.perfh_square_bodies.enabled, lab.features.perf18_square_gate.enabled = true, true
            ProjectALife.Profiler.sampling = false
            local quiet = function(n) return n == 8 and 1 or 5 end
            for frame = 1, 300 do
                for id = 1, 128 do
                    benchPool = benchPool or {}
                    benchPool[id] = benchPool[id] or square(id, quiet)
                    L.onSquare(benchPool[id])
                end
                L.drain(true)
                calls = {}
            end
        end
        """;
}
