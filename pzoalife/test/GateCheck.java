package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;

/**
 * Runs A-Life's own handler code (the real ALifeHandlers and ALifeSquareLoad files, and the zombie and square
 * handlers cut out of the installed sources) on random states, once through ALifeGate and once as stock Lua, and
 * checks both end in exactly the same state.
 */
final class GateCheck {
    private final J2SEPlatform platform = J2SEPlatform.getInstance();
    private final KahluaTable env = platform.newEnvironment();
    private final KahluaThread lua = new KahluaThread(platform, env);
    private int frame;

    private GateCheck() {
        lua.debugOwnerThread = Thread.currentThread();
        ALifeGate.host = new ALifeGate.Host() {
            @Override public int frame() { return frame; }
            @Override public KahluaTable env() { return env; }
            @Override public boolean isZombie(Object o) { return o instanceof KahluaTable t && t.rawget("isZombie") == Boolean.TRUE; }
            @Override public boolean isSquare(Object o) { return o instanceof KahluaTable t && t.rawget("isSquare") == Boolean.TRUE; }
            @Override public Object chunk(Object o) { return ((KahluaTable) o).rawget("chunk"); }
            @Override public boolean hasBuilding(Object o) { return ((KahluaTable) o).rawget("building") != null; }
            @Override public boolean hasBodies(Object o, boolean deadOnly) {
                return ((KahluaTable) ((KahluaTable) o).rawget("static")).len() > 0
                    && (!deadOnly || ((KahluaTable) o).rawget("dead") != null);
            }
            @Override public boolean hasTarget(Object z) { return ((KahluaTable) z).rawget("target") != null; }
        };
    }

    static void run(Path root) throws Exception {
        dispatch();
        new GateCheck().all(root);
    }

    private static void dispatch() throws Exception {
        ALifeExtension extension = new ALifeExtension();
        ALifeGate.reset();
        if (ALifeGate.handlesEvent("OnZombieUpdate")) throw new AssertionError("gate active before binding");
        extension.modApi("alife.bind", null, null, null);
        if (!ALifeGate.handlesEvent("OnZombieUpdate") || !ALifeGate.handlesEvent("LoadGridsquare")
                || ALifeGate.handlesEvent("OnTick") || ALifeGate.handlesEvent("OnPlayerUpdate")
                || ALifeGate.handlesEvent(null)) throw new AssertionError("event dispatch scope");
        extension.reset();
        if (ALifeGate.handlesEvent("LoadGridsquare")) throw new AssertionError("gate active after reset");

        String name = "zombie/Lua/Event";
        ClassLoader parent = GateCheck.class.getClassLoader();
        byte[] stock;
        try (var input = parent.getResourceAsStream(name + ".class")) {
            stock = input.readAllBytes();
        }
        var corePatch = com.pzoptimizer.LuaEventPatches.class.getDeclaredMethod("patchEvent", ClassNode.class);
        corePatch.setAccessible(true);
        byte[] pzo = AsmSupport.transform(stock, parent, "offline PZO Event", node -> (Boolean) corePatch.invoke(null, node));
        for (byte[] original : new byte[][] {stock, pzo}) {
            if (original == null) throw new AssertionError("missing Event bytes");
            byte[] patched = extension.transform(parent, name, original);
            if (patched == null) throw new AssertionError("A-Life Event patch did not apply");
            if (extension.transform(parent, name, patched) != null) throw new AssertionError("Event patched twice");
            class Verifier extends ClassLoader {
                Verifier() { super(parent); }
                Class<?> verify() { return defineClass("zombie.Lua.Event", patched, 0, patched.length); }
            }
            // Resolving the method verifies its bytecode without initializing the game class.
            new Verifier().verify().getDeclaredMethod("trigger", KahluaTable.class,
                se.krka.kahlua.integration.LuaCaller.class, Object[].class);
        }
        System.out.println("Scoped event dispatch verified against stock and PZO Event bytecode");
    }

    private Object call(Object fn, Object... args) {
        Object[] result = lua.pcall(fn, args);
        if (!Boolean.TRUE.equals(result[0])) throw new AssertionError(java.util.Arrays.toString(result));
        return result.length > 1 ? result[1] : null;
    }

    private Object[] tryCall(Object fn, Object... args) {
        return lua.pcall(fn, args);
    }

    private void load(String name, String text) throws Exception {
        call(LuaCompiler.loadis(new StringReader(text), name, env));
    }

    private Object global(String name) {
        return env.rawget(name);
    }

    private static String cut(String source, String start) {
        int a = source.indexOf(start);
        int b = source.indexOf("\nend\n", a);
        if (a < 0 || b < 0) throw new AssertionError(start);
        return source.substring(a, b + 5);
    }

    private static String read(Path root, int file) throws Exception {
        String path = SourcePins.FILES[file];
        // The pinned names are lower case; the install keeps A-Life's own case
        try (var walk = Files.walk(root)) {
            Path hit = walk.filter(p -> SourcePins.of(root.relativize(p).toString()) == file).findFirst()
                .orElseThrow(() -> new AssertionError(path));
            return Files.readString(hit).replace("\r\n", "\n");
        }
    }

    private void all(Path root) throws Exception {
        ALifeExtension extension = new ALifeExtension();
        String[] sources = new String[SourcePins.FILES.length];
        for (int i = 0; i < sources.length; i++) {
            sources[i] = read(root, i);
            extension.rewriteLuaSource(SourcePins.FILES[i], sources[i]);
            if (!SourcePins.ok(i)) throw new AssertionError("installed A-Life does not match pin " + SourcePins.FILES[i]);
        }
        String horde = sources[SourcePins.HORDE];
        // The gate reads the beat table as upvalue 0 of betweenBeats; the cut below keeps that order
        if (!cut(horde, "function Horde.betweenBeats(zombie)").split("\n")[1].contains("local due = nextThinkAt[zombie]")) {
            throw new AssertionError("beat table is not upvalue 0 of betweenBeats");
        }

        load("prelude", PRELUDE);
        load("ALifeHandlers.lua", sources[SourcePins.HANDLERS]);
        load("ALifeSquareLoad.lua", sources[SourcePins.SQUARE_LOAD]);
        String fence = sources[SourcePins.FENCE];
        load("fence", "local Fence = ProjectALife.AIFence\nlocal function spectatorSide() work() return false end\n"
            + cut(fence, "local function onZombieUpdate(shell)") + "\n"
            + fence.substring(fence.indexOf("function Fence.handsRecheck(shell)"), fence.indexOf("\nfunction Fence.register()")));
        StringBuilder hordeParts = new StringBuilder("local Horde = ProjectALife.HordeRelations\n"
            + "local nextThinkAt = Horde.testThink\nlocal chaseMemory = {}\n"
            + "local function isAlive() work() return true end\nlocal function advanceBite() work() return false end\n");
        for (String fn : new String[] {"fastOn()", "fastEntry(guarded)", "guard(name, callback)", "zombieEntry(zombie)",
                "betweenBeats(zombie)", "onZombieUpdate(zombie)"}) {
            hordeParts.append(cut(horde, "function Horde." + fn)).append('\n');
        }
        load("horde", hordeParts.toString());
        load("seats", "local S = ProjectALife.DrivingSeats\n" + cut(sources[SourcePins.SEATS], "function S.guardCollision(npc)"));
        load("speed", "local Speed = ProjectALife.OutpostSpeed\n" + cut(sources[SourcePins.SPEED], "function Speed.onSquare(square)"));
        load("setup", SETUP);

        KahluaTable events = (KahluaTable) ((KahluaTable) ((KahluaTable) global("ProjectALife")).rawget("Handlers")).rawget("events");
        Object zombieRun = ((KahluaTable) events.rawget("OnZombieUpdate")).rawget("run");
        Object squareRun = ((KahluaTable) events.rawget("LoadGridsquare")).rawget("run");
        KahluaTable pa = (KahluaTable) global("ProjectALife");
        Object seatGuard = ((KahluaTable) pa.rawget("DrivingSeats")).rawget("guardCollision");
        Object speedSquare = ((KahluaTable) pa.rawget("OutpostSpeed")).rawget("onSquare");

        int[] zombies = compare("zombie", zombieRun, "setupZombie", 30000);
        int[] seat = compare("seat", seatGuard, "setupSeat", 3000);
        int[] speed = compare("speed", speedSquare, "setupSpeed", 3000);
        int[] squares = compare("square", squareRun, "setupSquare", 6000);
        if (zombies[0] < 500 || zombies[1] < 200 || seat[0] < 200 || speed[0] < 200 || squares[0] < 500) {
            throw new AssertionError("too few skips to trust the check");
        }
        System.out.printf("Update gate matched the installed Lua: zombie %d skipped / %d half / %d Lua, seat %d / %d,"
            + " outpost square %d / %d, square queue %d / %d%n", zombies[0], zombies[1], zombies[2], seat[0], seat[2],
            speed[0], speed[2], squares[0], squares[2]);
        Object zombie = call(global("setupZombie"), 3.0);
        load("replacement", """
            ProjectALife.Handlers.add("OnZombieUpdate", "ALifeHordeRelations", function() error("replacement") end, { safe = true })
            """);
        frame++;
        if (ALifeGate.route(zombieRun, new Object[] {zombie}) != zombieRun) throw new AssertionError("replacement was gated");
        benchmark(zombieRun);
    }

    // {all in Java, part in Java, all in Lua}
    private int[] compare(String what, Object closure, String setup, int trials) {
        int[] seen = new int[3];
        Object dump = global("dumpState");
        for (int seed = 1; seed <= trials; seed++) {
            Object arg = call(global(setup), (double) seed);
            frame++;
            ALifeGate.reset();
            Object run = ALifeGate.route(closure, new Object[] {arg});
            if (ALifeGate.broken) throw new AssertionError(what + " gate broke on seed " + seed);
            Object[] gated = run == null ? new Object[] {Boolean.TRUE} : tryCall(run, arg);
            ALifeGate.flushMetrics();
            String viaGate = gated[0] + " " + call(dump);
            seen[run == null ? 0 : run == closure ? 2 : 1]++;

            arg = call(global(setup), (double) seed);
            Object[] stock = tryCall(closure, arg);
            String viaLua = stock[0] + " " + call(dump);
            if (!viaGate.equals(viaLua)) {
                int at = 0;
                while (at < Math.min(viaGate.length(), viaLua.length()) && viaGate.charAt(at) == viaLua.charAt(at)) at++;
                int from = Math.max(0, at - 300);
                throw new AssertionError(what + " seed " + seed + " differs (route " + (run == null ? "skip" : run == closure ? "lua" : "part")
                    + ")\n gate: ..." + viaGate.substring(from, Math.min(viaGate.length(), at + 200))
                    + "\n  lua: ..." + viaLua.substring(from, Math.min(viaLua.length(), at + 200)));
            }
        }
        return seen;
    }

    private void benchmark(Object zombieRun) {
        Object setup = global("setupBench");
        KahluaTable list = (KahluaTable) call(setup, 2000.0);
        int n = list.len();
        Object[] zs = new Object[n];
        for (int i = 0; i < n; i++) zs[i] = list.rawget(i + 1);
        double[] stock = new double[5], gated = new double[5];
        for (int round = 0; round < 7; round++) {
            long a = System.nanoTime();
            for (int f = 0; f < 10; f++) for (Object z : zs) lua.pcall(zombieRun, new Object[] {z});
            long b = System.nanoTime();
            for (int f = 0; f < 10; f++) {
                frame++;
                for (Object z : zs) {
                    Object run = ALifeGate.route(zombieRun, new Object[] {z});
                    if (run != null) lua.pcall(run, new Object[] {z});
                }
            }
            long c = System.nanoTime();
            if (round >= 2) {
                stock[round - 2] = (b - a) / 1e6;
                gated[round - 2] = (c - b) / 1e6;
            }
        }
        java.util.Arrays.sort(stock);
        java.util.Arrays.sort(gated);
        System.out.printf(java.util.Locale.ROOT,
            "Offline zombie updates, 2000 plain zombies x 10 frames, median of 5: Lua %.1f ms, gate %.1f ms%n", stock[2], gated[2]);
    }

    private static final String PRELUDE = """
        ProjectALife = {}
        require = function() end
        print = function() end
        worked = 0
        function work() worked = worked + 1 end
        getTimestampMs = function() return 1000 end
        isGamePaused = function() return false end
        isClient = function() return true end
        isServer = function() return false end
        Events = setmetatable({}, { __index = function(t, k)
            local e = { Add = function() end, Remove = function() end }
            rawset(t, k, e)
            return e
        end })
        ProjectALife.Profiler = { sampling = false, handlerSampling = false, nowMs = function() return 1000 end,
            span = function() end, handlerSpan = function() end }
        ProjectALife.AIFence = { rejected = {}, owned = {}, fenced = {}, observeSkip = {}, perf = {}, metrics = {} }
        ProjectALife.HordeRelations = { fx = { out = {}, now = 1000 }, testThink = {} }
        ProjectALife.DrivingSeats = { records = {}, live = 0, idleOn = false, collisionGuards = {} }
        ProjectALife.OutpostSpeed = { waitCount = 0, waiting = {} }
        PZOAmodOptimBridge = {}
        """;

    private static final String SETUP = """
        local function lcg(seed)
            local s = seed % 2147483646 + 1
            return function(n)
                s = (s * 16807) % 2147483647
                return s % n
            end
        end
        local function wipe(t) for k in pairs(t) do t[k] = nil end end
        local function falsy() work() return false end

        function dump(v, seen, depth)
            local t = type(v)
            if t == "table" then
                if rawget(v, "__id") ~= nil then return "<" .. tostring(v.__id) .. ">" end
                if seen[v] or depth > 7 then return "<cut>" end
                seen[v] = true
                local parts = {}
                for k, value in pairs(v) do parts[#parts + 1] = dump(k, seen, depth + 1) .. "=" .. dump(value, seen, depth + 1) end
                table.sort(parts)
                seen[v] = nil
                return "{" .. table.concat(parts, ",") .. "}"
            elseif t == "function" then
                return "fn"
            end
            return t .. ":" .. tostring(v)
        end

        function dumpState()
            local pa = ProjectALife
            return dump({ F = pa.AIFence, H = pa.HordeRelations, sim = pa.ShellSimulation, car = pa.ZombieCarAttack,
                lab = pa.AnimationLab, ex = pa.Executor, S = pa.DrivingSeats, P = pa.DrivingPassengers, Sp = pa.OutpostSpeed,
                SL = pa.SquareLoad, prof = pa.Profiler, worked = worked }, {}, 0)
        end

        local Handlers = ProjectALife.Handlers
        local F, H = ProjectALife.AIFence, ProjectALife.HordeRelations
        local hordeEntry = H.fastEntry(H.guard("onZombieUpdate", H.zombieEntry))
        H.pzoAmodZombieCallback = hordeEntry
        for _, name in ipairs({ "tkReset", "lungeGuard", "clearNativeActorTarget", "shoveStep", "nearGate", "capHold", "think",
                "stopAggro", "dropSprint", "tkBegin", "steerSeed" }) do H[name] = work end
        for _, name in ipairs({ "foreignBody", "mutantBusy", "steersHere", "qaOn" }) do H[name] = falsy end
        for _, name in ipairs({ "lower", "ownedEntry", "releaseBody", "untrack" }) do F[name] = work end
        F.marksOwned = falsy
        F.callSide = function() work() return { client = true } end

        local function arrange(variant)
            Handlers.remove("OnZombieUpdate", "ALifeAIFence")
            Handlers.remove("OnZombieUpdate", "ALifeHordeRelations")
            if variant == 1 then Handlers.add("OnZombieUpdate", "ALifeHordeRelations", hordeEntry, { safe = true }) end
            Handlers.add("OnZombieUpdate", "ALifeAIFence", F.zombieEntry)
            if variant == 0 then Handlers.add("OnZombieUpdate", "ALifeHordeRelations", hordeEntry, { safe = true }) end
        end

        local function zombie(r)
            local z = { __id = "Z", isZombie = true, getTarget = function(self) return self.target end }
            if r(4) == 0 then z.target = {} end
            return z
        end

        local function pick(r, a, b, c, d)
            local n = r(4)
            if n == 0 then return a elseif n == 1 then return b elseif n == 2 then return c end
            return d
        end

        function setupZombie(seed)
            local r = lcg(seed)
            arrange(seed % 3)
            worked = 0
            local z = zombie(r)
            local p = ProjectALife.Profiler
            p.sampling, p.handlerSampling = r(10) == 0, r(12) == 0

            F.rejected, F.owned, F.fenced, F.observeSkip, F.metrics = {}, {}, {}, {}, {}
            F.rejected[z] = pick(r, true, true, true, nil)
            if r(5) == 0 then F.owned[z] = true end
            if r(6) == 0 then F.fenced[z] = 1 end
            F.callShell = r(8) == 0 and z or nil
            F.quietReady, F.observersLive = r(2) == 0, r(3) ~= 0
            F.perf = { aifence = r(5) ~= 0, perfb = r(5) ~= 0, frame = r(2) == 0, p13 = r(2) == 0 }
            local skip = r(8)
            if skip > 0 then F.observeSkip[z] = skip - 2 end
            F.observeEvery = 30
            ProjectALife.ShellSimulation = r(4) == 0 and { retireUntilMs = pick(r, 5, nil, nil, nil),
                removeRetired = falsy, drive = work } or nil
            ProjectALife.AnimationLab = r(3) == 0 and { zombieHooked = r(2) == 0, active = falsy, onUpdate = work } or nil
            ProjectALife.Executor = r(2) == 0 and { started = true, observe = work, executes = falsy } or nil
            ProjectALife.AnimationClient = { observe = work }
            ProjectALife.TraversalHands = { prepare = work }

            H.enabled = r(8) ~= 0
            wipe(H.fx.out)
            H.fx.now = 1000
            H.fx.out[z] = pick(r, nil, nil, 900, 1100)
            H.bites, H.shoves, H.farSkip = {}, {}, {}
            if r(8) == 0 then H.bites[z] = {} end
            if r(8) == 0 then H.shoves[z] = {} end
            H.farSkip[z] = pick(r, nil, nil, 900, 1100)
            H.guardDisabled = { onZombieUpdate = r(10) == 0 or nil }
            H.guardFailures = { onZombieUpdate = r(10) == 0 and 1 or nil }
            H.guardRetryMs = { onZombieUpdate = r(10) == 0 and 30000 or nil }
            H.guardDisabledAt, H.guardLimit = {}, 3
            H.frameNowMs = r(10) ~= 0 and 1000 or nil
            H.fastFlagAt = pick(r, nil, 500, 2000, 8000)
            H.fastFlag = r(3) ~= 0
            H.tk = { zombie = r(10) == 0 and z or nil }
            H.perf = { fastPath = r(4) ~= 0 }
            H.zh = { near = false }
            wipe(H.testThink)
            H.testThink[z] = pick(r, nil, 900, 1100, 1100)
            H.headScope = r(2) == 0 and "scope" or nil
            H.headData = r(2) == 0 and {} or nil
            H.headUses = pick(r, 0, 0, 3, nil)
            H.targetScope = r(2) == 0 and z or nil
            H.scopeTarget = r(3) == 0 and z or nil
            H.metrics = { farSkipped = r(2) == 0 and 4 or nil }
            local car = nil
            if r(3) == 0 then
                car = { live = r(2), strikes = r(2) == 0 and {} or nil }
                if car.strikes ~= nil and r(2) == 0 then car.strikes[z] = true end
            end
            ProjectALife.ZombieCarAttack = car
            return z
        end

        function setupBench(count)
            arrange(0)
            local p = ProjectALife.Profiler
            p.sampling, p.handlerSampling = false, false
            F.rejected, F.owned, F.fenced, F.observeSkip, F.callShell = {}, {}, {}, {}, nil
            F.quietReady, F.observersLive, F.observeEvery = true, true, 30
            F.perf = { aifence = true, perfb = true, frame = true }
            ProjectALife.ShellSimulation, ProjectALife.ZombieCarAttack = nil, nil
            ProjectALife.Executor = { started = true, observe = function() end, executes = function() return false end }
            H.enabled, H.fx.now, H.frameNowMs, H.fastFlagAt, H.fastFlag = true, 1000, 1000, 2000, true
            wipe(H.fx.out)
            wipe(H.testThink)
            H.bites, H.shoves, H.farSkip, H.guardDisabled, H.guardFailures, H.guardRetryMs = {}, {}, {}, {}, {}, {}
            H.tk, H.perf, H.metrics = {}, { fastPath = true }, {}
            local list = {}
            for i = 1, count do
                local z = { isZombie = true, getTarget = function() return nil end }
                F.rejected[z] = true
                F.observeSkip[z] = 1000000
                if i % 2 == 0 then H.farSkip[z] = 1e12 else H.testThink[z] = 1e12 end
                list[i] = z
            end
            return list
        end

        function setupSeat(seed)
            local r = lcg(seed)
            worked = 0
            local S = ProjectALife.DrivingSeats
            S.idleOn = r(3) ~= 0
            S.live = pick(r, 0, 0, -1, 1)
            S.records, S.collisionGuards = {}, {}
            S.perfbOn = function() work() return true end
            S.record = function() work() return nil end
            ProjectALife.DrivingPassengers = r(2) == 0 and { seatLatch = r(2) == 0, collisionSeat = falsy } or nil
            local z = zombie(r)
            z.hasModData = falsy
            z.isDead = falsy
            return z
        end

        function setupSpeed(seed)
            local r = lcg(seed)
            worked = 0
            local Sp = ProjectALife.OutpostSpeed
            Sp.waitCount = pick(r, -1, 0, 0, 2)
            Sp.waiting = {}
            Sp.on = falsy
            Sp.wake = work
            return { __id = "Q", isSquare = true, getX = function() work() return 0 end, getY = function() work() return 0 end }
        end

        function setupSquare(seed)
            local r = lcg(seed)
            worked = 0
            local SL = ProjectALife.SquareLoad
            SL.consumers, SL.consumerCount = {}, 0
            if r(5) ~= 0 then SL.add("Test", function() work() end) end
            SL.enabled = r(6) ~= 0
            SL.capacity = 8
            SL.count = r(10)
            SL.head, SL.tail = 1, r(8) + 1
            SL.ring = {}
            SL.metrics = { queued = r(100), drained = 0, inline = 0, stale = 0, overflow = 0, frames = 0, peak = r(10),
                faults = 0, spentMs = 0, inlineGated = 0, inlineMs = 0 }
            return { __id = "Q", isSquare = true }
        end

        arrange(0)
        """;
}
