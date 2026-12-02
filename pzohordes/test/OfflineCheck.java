package com.pzoptimizer.hordes;

import com.pzoptimizer.Extension;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import zombie.sandbox.CustomBooleanSandboxOption;
import zombie.sandbox.CustomIntegerSandboxOption;
import zombie.sandbox.CustomSandboxOptions;

public final class OfflineCheck {
    private static final int ANCHOR = 1_000;

    public static void main(String[] args) throws Exception {
        schedule();
        routes();
        behavior();
        lua(Path.of(args[0]));
        sandbox(Path.of(args[1]));
        Extension extension = new HordesExtension();
        require(extension.apiVersion() == Extension.API && extension.earlyTargets().isEmpty(), "extension contract");
        require(extension.modApi("other.operation", null, null, null) == Extension.UNHANDLED, "unhandled operation");
        Class.forName(HordesRuntime.class.getName(), false, OfflineCheck.class.getClassLoader());
        System.out.println("PZO Hordes offline checks passed.");
    }

    private static void schedule() {
        require(HordeSchedule.interval(null) == 48, "interval default");
        require(HordeSchedule.interval(0.0) == 24 && HordeSchedule.interval(200.0) == 168, "interval bounds");
        require(HordeSchedule.maxCount(Double.NaN) == 24, "count default");
        require(HordeSchedule.maxCount(-1.0) == 1 && HordeSchedule.maxCount(500.0) == 48, "count bounds");
        Random random = new Random(42);
        for (int i = 0; i < 1_000; i++) {
            double next = HordeSchedule.next(250.0, 48, random);
            require(next >= 286.0 && next < 310.0, "jitter and scheduling from current hour");
            int count = HordeSchedule.count(48, random);
            require(count >= 24 && count <= 48, "spawn cap");
            require(HordeSchedule.count(1, random) == 1, "single zombie");
        }
    }

    private static void routes() {
        Terrain open = new Terrain(HordeRoutes.Ground.OPEN, true, true);
        HordeRoutes.Route route = HordeRoutes.find(ANCHOR, ANCHOR, open, new Random(42), null);
        require(route != null, "open-ground fallback");
        require(open.groundQueries == 2 * HordeRoutes.MAX_ATTEMPTS, "bounded ground queries");
        require(open.spawnQueries == 1 && open.mapQueries == 3, "reuse first equal-scoring route");
        int x = route.spawnX() + HordeRoutes.SPAWN_SIZE / 2;
        int y = route.spawnY() + HordeRoutes.SPAWN_SIZE / 2;
        require(x % 8 == 4 && y % 8 == 4, "spawn area contained within one chunk");
        require(Math.hypot(x - ANCHOR, y - ANCHOR) >= 200.0, "distant origin");
        require(Math.hypot(route.targetX() - ANCHOR, route.targetY() - ANCHOR) >= 120.0, "offset destination");

        Terrain preferred = new Terrain(HordeRoutes.Ground.ROAD_OR_TOWN, true, true);
        require(HordeRoutes.find(ANCHOR, ANCHOR, preferred, new Random(42), null) != null, "preferred route");
        require(preferred.groundQueries == 2 && preferred.mapQueries == 3, "first preferred route wins");
        Terrain loaded = new Terrain(HordeRoutes.Ground.ROAD_OR_TOWN, false, true);
        require(HordeRoutes.find(ANCHOR, ANCHOR, loaded, new Random(42), null) == null, "reject loaded origins");
        require(loaded.spawnQueries == HordeRoutes.MAX_ATTEMPTS && loaded.mapQueries == 0, "bounded loaded-origin checks");
        Terrain outsideMap = new Terrain(HordeRoutes.Ground.ROAD_OR_TOWN, true, false);
        require(HordeRoutes.find(ANCHOR, ANCHOR, outsideMap, new Random(42), null) == null, "reject unmapped corridor");
        Terrain water = new Terrain(HordeRoutes.Ground.UNSUITABLE, true, true);
        require(HordeRoutes.find(ANCHOR, ANCHOR, water, new Random(42), null) == null && water.spawnQueries == 0,
                "reject unsuitable endpoints");

        HordeRoutes.Target noise = new HordeRoutes.Target(ANCHOR + 40, ANCHOR + 30);
        HordeRoutes.Route directed = HordeRoutes.find(ANCHOR, ANCHOR, preferred, new Random(42), noise);
        require(directed != null && directed.followingNoise()
                && directed.targetX() == noise.x() && directed.targetY() == noise.y(), "noise destination");
        x = directed.spawnX() + HordeRoutes.SPAWN_SIZE / 2;
        y = directed.spawnY() + HordeRoutes.SPAWN_SIZE / 2;
        require(Math.hypot(x - noise.x(), y - noise.y()) >= 128.0, "minimum noise route length");
        Terrain blocked = new Terrain(HordeRoutes.Ground.ROAD_OR_TOWN, false, true);
        require(HordeRoutes.find(ANCHOR, ANCHOR, blocked, new Random(42), noise) == null, "noise keeps spawn safety");
        require(blocked.spawnQueries <= HordeRoutes.MAX_ATTEMPTS, "noise shares total route budget");

        HordeRoutes.Terrain pond = new HordeRoutes.Terrain() {
            @Override public boolean canSpawn(int x, int y) { return true; }
            @Override public boolean isMapped(int x, int y) { return true; }
            @Override public HordeRoutes.Ground groundAt(int x, int y) {
                return Math.abs(x - noise.x()) <= 40 && Math.abs(y - noise.y()) <= 40
                        ? HordeRoutes.Ground.UNSUITABLE : HordeRoutes.Ground.ROAD_OR_TOWN;
            }
        };
        HordeRoutes.Route fallback = HordeRoutes.find(ANCHOR, ANCHOR, pond, new Random(42), noise);
        require(fallback != null && !fallback.followingNoise()
                && pond.groundAt(fallback.targetX(), fallback.targetY()) == HordeRoutes.Ground.ROAD_OR_TOWN,
                "ordinary route fallback when the sound and nearby ground are unsuitable");
    }

    private static void behavior() {
        KahluaTable options = J2SEPlatform.getInstance().newTable();
        options.rawset("SoundX", 1_100.0);
        options.rawset("SoundY", 1_001.0);
        options.rawset("SoundHour", 40.0);
        require(HordeBehavior.noiseTarget(options, 43, ANCHOR, ANCHOR) == null, "noise disabled by default");
        options.rawset("FollowNoise", true);
        require(new HordeRoutes.Target(1_100, 1_001).equals(HordeBehavior.noiseTarget(options, 46, ANCHOR, ANCHOR)),
                "recent nearby noise is eligible");
        require(HordeBehavior.noiseTarget(options, 46.01, ANCHOR, ANCHOR) == null, "expired noise");
        require(HordeBehavior.noiseTarget(options, 39, ANCHOR, ANCHOR) == null, "noise from future after clock rewind");
        require(HordeBehavior.noiseTarget(options, 45, ANCHOR, ANCHOR + 500) == null, "ignore distant noise in MP");
        require(HordeBehavior.allowsStart(options, false), "default allows daytime");
        options.rawset("AfterDark", true);
        require(!HordeBehavior.allowsStart(options, false) && HordeBehavior.allowsStart(options, true),
                "night gate applies even with recent noise");

        HordeBehavior behavior = new HordeBehavior();
        for (int i = 0; i < 4; i++) behavior.recordDeath(ANCHOR + i, ANCHOR, 40 + i * 0.1);
        require(!behavior.recovering(ANCHOR, ANCHOR, 40.3), "small fight does not trigger recovery");
        behavior.recordDeath(ANCHOR + 4, ANCHOR, 40.5);
        require(behavior.recovering(ANCHOR, ANCHOR, 43.49), "five nearby kills trigger recovery");
        require(!behavior.recovering(ANCHOR + 500, ANCHOR, 42), "unrelated region can still migrate");
        require(!behavior.recovering(ANCHOR, ANCHOR, 43.5), "recovery ends at deadline");
        behavior.recordDeath(ANCHOR, ANCHOR, 44);
        require(!behavior.recovering(ANCHOR, ANCHOR, 44), "expired deaths do not count toward a new fight");
        for (int i = 0; i < 4; i++) behavior.recordDeath(ANCHOR, ANCHOR, 44);
        require(behavior.recovering(ANCHOR, ANCHOR, 44), "new fight can trigger recovery");
        behavior.clear();
        require(!behavior.recovering(ANCHOR, ANCHOR, 44), "world reset clears recovery");
        behavior.recordDeath(ANCHOR, ANCHOR, 45);
        for (int i = 0; i < 5; i++) behavior.recordDeath(ANCHOR, ANCHOR, 45.75 + i * 0.1);
        require(behavior.recovering(ANCHOR, ANCHOR, 46.15), "recovery uses a rolling one-hour window");
    }

    private static void lua(Path path) throws Exception {
        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread lua = new KahluaThread(platform, env);
        lua.debugOwnerThread = Thread.currentThread();
        eval(lua, env, """
                client = true
                calls = 0
                warnings = 0
                local hour = 100
                clockReads = 0
                function isClient() return client end
                function print(_) warnings = warnings + 1 end
                function instanceof(source, kind) return source == "zombie" and kind == "IsoZombie" end
                function getGameTime()
                    clockReads = clockReads + 1
                    return { getWorldAgeHours = function() return hour end }
                end
                Events = {
                    EveryTenMinutes = { Add = function(callback) tick = callback end },
                    OnInitGlobalModData = { Add = function(callback) worldInit = callback end },
                    OnWorldSound = {
                        Add = function(callback) sound = callback end,
                        Remove = function(callback) assert(sound == callback); sound = nil end,
                    },
                    OnZombieDead = {
                        Add = function(callback) death = callback end,
                        Remove = function(callback) assert(death == callback); death = nil end,
                    },
                }
                SandboxVars = { PZOHordes = { Enabled = true, IntervalHours = 48, MaxZombies = 24 } }
                """);
        String bootstrap = Files.readString(path);
        eval(lua, env, bootstrap);
        eval(lua, env, "assert(tick == nil); client = false");
        eval(lua, env, bootstrap);
        eval(lua, env, """
                deaths = 0
                resets = 0
                PZOEngine = { modApi = function(op, interval, limit, inputs)
                    if op == "hordes.death" then
                        assert(interval == "killed-zombie")
                        deaths = deaths + 1
                        return true
                    end
                    if op == "hordes.clearCombat" then
                        resets = resets + 1
                        return true
                    end
                    assert(op == "hordes.pulse" and interval == 48 and limit == 24)
                    lastInputs = inputs
                    calls = calls + 1
                    return true
                end }
                worldInit()
                tick()
                assert(sound == nil and death == nil)
                assert(not lastInputs.FollowNoise and not lastInputs.AfterDark and not lastInputs.BreathingRoom)
                client = true
                tick()
                client = false
                SandboxVars.PZOHordes.Enabled = false
                tick()
                assert(calls == 1 and warnings == 0)
                SandboxVars.PZOHordes.Enabled = true
                SandboxVars.PZOHordes.FollowNoise = true
                SandboxVars.PZOHordes.AfterDark = true
                SandboxVars.PZOHordes.BreathingRoom = true
                worldInit()
                sound(1000, 1000, 0, 49, 150)
                sound(1000, 1000, 0, 150, 150, "zombie")
                assert(clockReads == 0)
                sound(1001, 1002, 0, 50, 100)
                sound(1001, 1002, 0, 150, 150)
                assert(clockReads == 1)
                death("killed-zombie")
                tick()
                assert(deaths == 1 and calls == 2 and lastInputs.AfterDark and lastInputs.BreathingRoom)
                assert(lastInputs.FollowNoise and lastInputs.SoundX == 1001 and lastInputs.SoundY == 1002)
                assert(lastInputs.SoundHour == 100)
                worldInit()
                assert(lastInputs.SoundHour == nil and resets == 1)
                SandboxVars.PZOHordes.FollowNoise = false
                SandboxVars.PZOHordes.BreathingRoom = false
                tick()
                assert(sound == nil and death == nil and resets == 2 and lastInputs.SoundHour == nil)
                PZOEngine = nil
                tick()
                tick()
                assert(warnings == 1)
                """);
    }

    private static void sandbox(Path path) throws Exception {
        CustomSandboxOptions options = new CustomSandboxOptions();
        Method parse = CustomSandboxOptions.class.getDeclaredMethod("parse", String.class);
        parse.setAccessible(true);
        parse.invoke(options, Files.readString(path));
        Field values = CustomSandboxOptions.class.getDeclaredField("options");
        values.setAccessible(true);
        List<?> list = (List<?>) values.get(options);
        require(list.size() == 6, "sandbox options parsed");
        require(list.get(0) instanceof CustomBooleanSandboxOption enabled && enabled.defaultValue, "enabled default");
        require(list.get(1) instanceof CustomIntegerSandboxOption interval && interval.defaultValue == 48
                && interval.min == 24 && interval.max == 168, "sandbox interval");
        require(list.get(2) instanceof CustomIntegerSandboxOption limit && limit.defaultValue == 24
                && limit.min == 1 && limit.max == 48, "sandbox limit");
        String[] toggles = {"FollowNoise", "AfterDark", "BreathingRoom"};
        for (int i = 0; i < toggles.length; i++) {
            require(list.get(i + 3) instanceof CustomBooleanSandboxOption toggle && !toggle.defaultValue
                    && ("PZOHordes." + toggles[i]).equals(toggle.id), "opt-in toggle " + toggles[i]);
        }
    }

    private static void eval(KahluaThread lua, KahluaTable env, String source) throws Exception {
        Object closure = LuaCompiler.loadis(new StringReader(source), "PZOHordesOffline.lua", env);
        Object[] result = lua.pcall(closure, new Object[0]);
        require(Boolean.TRUE.equals(result[0]), Arrays.toString(result));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Terrain implements HordeRoutes.Terrain {
        private final HordeRoutes.Ground ground;
        private final boolean canSpawn;
        private final boolean mapped;
        int groundQueries;
        int spawnQueries;
        int mapQueries;

        Terrain(HordeRoutes.Ground ground, boolean canSpawn, boolean mapped) {
            this.ground = ground;
            this.canSpawn = canSpawn;
            this.mapped = mapped;
        }

        @Override public boolean canSpawn(int x, int y) { spawnQueries++; return canSpawn; }
        @Override public HordeRoutes.Ground groundAt(int x, int y) { groundQueries++; return ground; }
        @Override public boolean isMapped(int x, int y) { mapQueries++; return mapped; }
    }
}
