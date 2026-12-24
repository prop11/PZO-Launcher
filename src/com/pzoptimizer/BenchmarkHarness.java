package com.pzoptimizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import se.krka.kahlua.integration.LuaReturn;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.LuaClosure;
import zombie.iso.weather.ClimateManager;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.core.PerformanceSettings;
import zombie.core.opengl.RenderThread;
import zombie.iso.IsoCamera;
import zombie.ui.UIManager;

/**
 * Automated A/B benchmark, driven by bench/fsr_compare.py.
 *
 * Settings come from ~/Zomboid/Lua/pzo-bench.txt (key=value lines), written by the script before launch so I don't
 * depend on the launcher passing arguments through. The script also makes a throwaway copy of the bench save and puts
 * back everything it touched, so quitting normally is fine.
 *
 * Flow, all on the main thread (ticked from EngineThreadGovernor's main loop hook):
 *   MENU     Lua OnFETick handler waits out MainScreen's start-up delay, then continues the latest save
 *   LOADING  press "Click to Start" (GameLoadingState.forceDone) once loading is done
 *   WARMUP   god mode + invisible, note the start tile, uncap the framerate
 *   per zoom: SETTLE on the start tile -> ROUTE (fixed tiles/s, frame times sampled)
 *             -> SHOTS (paused on the start tile, screenshot without and then with UI)
 *   DONE     results.json, then Core.quitToDesktop() (halt if that hangs)
 *
 * plan=<segment>;<segment>;... runs several scenarios in one launch, each through every zoom. A segment is
 * name,route,tiles,speed,dir,time,weather,threat (e.g. horde_storm,square,40,8,W,12,storm,1). Between segments the
 * player goes back to the start tile and gets the next segment's time, weather and threat before settling.
 * An optional ninth field turns parts of Ahri off for that segment only, joined with +: stockmodels (characters drawn
 * by the game), streamedpalette (zombie bones uploaded one by one), heldbatch (a batch per character), stockworld (chunk, tree and
 * shared buffer draws the game's way). That compares both ways in one launch.
 *
 * parity=1 takes extra screenshots of the paused scene with Ahri on and off, so bench/ahri_parity.py can compare the
 * same frame drawn both ways. chase=1 lets zombies follow the player without
 * attacking. smooth=1 moves the route in fractions of a tile. fgcapture=N keeps N world images in a row per route (AhriFrameCapture). horde=N puts N extra zombies around the start tile,
 * vehicles=N rows of parked cars, previews=N character previews on screen.
 */
public final class BenchmarkHarness {

    private enum Phase { OFF, MENU, LOADING, WARMUP, SETTLE, ROUTE, SHOT_NOUI, PARITY, SHOT_UI, DONE }

    private static final String CONFIG_FILE = "pzo-bench.txt";
    private static final long WARMUP_NS = 15_000_000_000L;
    private static final long SETTLE_NS = 4_000_000_000L;
    private static final long SHOT_DELAY_NS = 1_500_000_000L;
    private static final long MENU_REQUEUE_NS = 20_000_000_000L;
    private static final long TIMEOUT_NS = 600_000_000_000L;
    private static final long PLAN_TIMEOUT_NS = 3_600_000_000_000L;
    // First settle of a segment: after a long line route the start area has to stream back in
    private static final long SEGMENT_SETTLE_NS = 10_000_000_000L;

    private static final class Segment {
        String name;
        boolean line, storm, threat;
        int tiles;
        float speed, time;
        char dir;
        String off = "";
    }

    private static final List<Segment> plan = new ArrayList<>();
    private static int segIndex;

    private static volatile Phase phase = Phase.OFF;
    private static File outDir;
    private static String label = "run";
    private static float[] zooms = {1.0f, 2.0f};
    private static int routeTiles = 40;
    private static float routeSpeed = 8.0f;
    // route=line: one straight leg of routeTiles in routeDir (fast travel, like driving through a town);
    // route=square (default): the 4-leg loop back to the start tile
    private static boolean lineRoute;
    private static boolean hordePending, captured;
    private static char routeDir = 'W';
    private static float timeOfDay = 12.0f;
    // weather=storm: heavy rain, full fog and cloud, strong wind, and a lightning flash every 2 s, all forced
    // through the climate admin overrides so every run sees the same weather
    private static boolean storm;
    private static long lastLightningNs;

    private static long phaseStart;
    private static long benchStart;
    private static long lastQueueAttempt;
    private static int zoomIndex;
    private static float startX, startY;
    // start=x,y[,z]: a fixed spot to test at instead of where the save left the player
    private static float forcedStartX = Float.NaN, forcedStartY = Float.NaN;
    private static int forcedStartZ;
    private static int startZ;
    private static long lastFrameNs;
    private static int lastFrameCount = -1;
    private static final List<Long> frameTimes = new ArrayList<>();
    private static final StringBuilder zoomJson = new StringBuilder();
    private static final List<String> notes = new ArrayList<>();

    private BenchmarkHarness() {}

    private static boolean presentationTest;

    /** Called from PZOEntrypoint.main. Activates when the bench config file exists (or -pzo_bench=<dir> is passed). */
    public static void checkLaunchParams(String[] args) {
        Map<String, String> cfg = readConfig();
        if (args != null) {
            for (String a : args) {
                if (a != null && a.startsWith("-pzo_bench=")) {
                    cfg.put("out", a.substring("-pzo_bench=".length()).replace("\"", ""));
                }
            }
        }
        String out = cfg.get("out");
        if (out == null || out.isEmpty()) return;
        outDir = new File(out);
        outDir.mkdirs();
        label = cfg.getOrDefault("label", outDir.getName());
        presentationTest = "1".equals(cfg.get("presentation_test"));
        try {
            if (cfg.containsKey("zooms")) {
                String[] parts = cfg.get("zooms").split(",");
                zooms = new float[parts.length];
                for (int i = 0; i < parts.length; i++) zooms[i] = Float.parseFloat(parts[i].trim());
            }
            if (cfg.containsKey("route_tiles")) routeTiles = Integer.parseInt(cfg.get("route_tiles").trim());
            if (cfg.containsKey("route_speed")) routeSpeed = Float.parseFloat(cfg.get("route_speed").trim());
            threat = "1".equals(cfg.get("threat")) || "true".equalsIgnoreCase(cfg.get("threat"));
            lineRoute = "line".equalsIgnoreCase(cfg.get("route"));
            if (cfg.containsKey("route_dir")) routeDir = Character.toUpperCase(cfg.get("route_dir").trim().charAt(0));
            if (cfg.containsKey("time")) timeOfDay = Float.parseFloat(cfg.get("time").trim());
            storm = "storm".equalsIgnoreCase(cfg.get("weather"));
            if (cfg.containsKey("plan")) parsePlan(cfg.get("plan"));
            if ("0".equals(cfg.get("mod_paced")) || "false".equalsIgnoreCase(cfg.get("mod_paced"))) {
                LuaEventPatches.modPaced = false;
                notes.add("mod OnTick pacing disabled (mod_paced=0)");
            } else if ("1".equals(cfg.get("mod_paced")) || "true".equalsIgnoreCase(cfg.get("mod_paced"))) {
                LuaEventPatches.modPaced = true;
                notes.add("mod OnTick pacing enabled (mod_paced=1)");
            }
            if ("0".equals(cfg.get("zombie_lod")) || "false".equalsIgnoreCase(cfg.get("zombie_lod"))) {
                LuaEventPatches.zombieLod = false;
                notes.add("zombie script LOD disabled (zombie_lod=0)");
            } else if ("1".equals(cfg.get("zombie_lod")) || "true".equalsIgnoreCase(cfg.get("zombie_lod"))) {
                LuaEventPatches.zombieLod = true;
                notes.add("zombie script LOD enabled (zombie_lod=1)");
            }
            if ("0".equals(cfg.get("fsr")) || "false".equalsIgnoreCase(cfg.get("fsr"))) {
                WorldUpscalerGovernor.setUserEnabled(false);
                notes.add("fsr upscaler disabled (fsr=0)");
            } else if ("1".equals(cfg.get("fsr")) || "true".equalsIgnoreCase(cfg.get("fsr"))) {
                WorldUpscalerGovernor.setUserEnabled(true);
                notes.add("fsr upscaler enabled (fsr=1)");
            }
            if (cfg.containsKey("fsr_scale")) {
                try {
                    int sc = Integer.parseInt(cfg.get("fsr_scale").trim());
                    WorldUpscalerGovernor.setUserScale(sc / 100.0f);
                    notes.add("fsr scale set to " + sc + "%");
                } catch (NumberFormatException ignored) {}
            }
            if (cfg.containsKey("fsr_sharpness")) {
                try {
                    int sh = Integer.parseInt(cfg.get("fsr_sharpness").trim());
                    WorldUpscalerGovernor.setSharpness(sh / 100.0f);
                    notes.add("fsr sharpness set to " + sh + "%");
                } catch (NumberFormatException ignored) {}
            }
            if ("0".equals(cfg.get("fsr_dynamic")) || "false".equalsIgnoreCase(cfg.get("fsr_dynamic"))) {
                WorldUpscalerGovernor.setDynamicScaleActive(false);
                notes.add("fsr dynamic resolution disabled (fsr_dynamic=0)");
            } else if ("1".equals(cfg.get("fsr_dynamic")) || "true".equalsIgnoreCase(cfg.get("fsr_dynamic"))) {
                WorldUpscalerGovernor.setDynamicScaleActive(true);
                notes.add("fsr dynamic resolution enabled (fsr_dynamic=1)");
            }
            if ("0".equals(cfg.get("simcap"))) {
                UnseenZombieSimGovernor.setActive(false);
                notes.add("unseen zombie simulation cap disabled (simcap=0)");
            }
            if ("0".equals(cfg.get("palette"))) {
                PaletteBuffers.active = false;
                heldOff.add("JVM_PaletteBulkCopy");
                notes.add("bulk matrix palette copy disabled (palette=0)");
            }
            if ("0".equals(cfg.get("mvcheck"))) {
                MatrixCheck.active = false;
                heldOff.add("JVM_MatrixCheck");
                notes.add("camera matrix bit compare disabled (mvcheck=0)");
            }
            if ("0".equals(cfg.get("tsort"))) {
                TranslucentSort.active = false;
                heldOff.add("JVM_TranslucentSort");
                notes.add("translucent square sort disabled (tsort=0)");
            }
            if ("0".equals(cfg.get("bonemap"))) {
                BoneMapCache.active = false;
                heldOff.add("JVM_BoneMapCache");
                notes.add("bone map cache disabled (bonemap=0)");
            }
            if ("0".equals(cfg.get("mapcell"))) {
                MapCellCheck.active = false;
                heldOff.add("JVM_MapCellCheck");
                notes.add("direct explored-area test disabled (mapcell=0)");
            }
            if ("0".equals(cfg.get("lamplight"))) {
                LampLightCheck.active = false;
                heldOff.add("JVM_LampLightCheck");
                notes.add("one-pass lamp light check disabled (lamplight=0)");
            }
            if ("0".equals(cfg.get("scriptcache"))) {
                ScriptLookupCache.active = false;
                ScriptLookupCache.invalidate();
                notes.add("script item lookup memo disabled (scriptcache=0)");
            }
            if ("0".equals(cfg.get("newfixes"))) {
                FliesSoundFix.active = false;
                ChunkMipLimit.active = false;
                notes.add("flies fix and chunk mip cap disabled (newfixes=0)");
            }
            if (cfg.containsKey("firstbake")) {
                FirstBakeBudget.active = "1".equals(cfg.get("firstbake"));
                notes.add("first bake budget " + (FirstBakeBudget.active ? "on" : "off") + " (firstbake=" + cfg.get("firstbake") + ")");
            }
            if (cfg.containsKey("luaic")) {
                luaInlineForced = "1".equals(cfg.get("luaic"));
                LuaInlineCache.active = luaInlineForced;
                notes.add("compiled Lua inline caches " + (luaInlineForced ? "on" : "off") + " (luaic=" + cfg.get("luaic") + ")");
            }
            if (cfg.containsKey("luajit")) {
                luaJitForced = "1".equals(cfg.get("luajit"));
                LuaJit.active = luaJitForced;
                notes.add("Lua compiler " + (luaJitForced ? "on" : "off") + " (luajit=" + cfg.get("luajit") + ")");
            }
            if (cfg.containsKey("methodcache")) {
                methodCacheForced = "1".equals(cfg.get("methodcache"));
                LuaLookupCache.active = methodCacheForced;
                notes.add("Lua method lookup cache " + (methodCacheForced ? "on" : "off") + " (methodcache=" + cfg.get("methodcache") + ")");
            }
            alifeScene = "1".equals(cfg.get("alife_scene"));
            parity = "1".equals(cfg.get("parity"));
            if (parity && AhriCompositionPatch.ON) {
                PARITY_SHOTS = Arrays.copyOf(WORLD_SHOTS, WORLD_SHOTS.length + UI_SHOTS.length);
                System.arraycopy(UI_SHOTS, 0, PARITY_SHOTS, WORLD_SHOTS.length, UI_SHOTS.length);
            }
            if (cfg.containsKey("fgcapture")) captureFrames = Integer.parseInt(cfg.get("fgcapture").trim());
            smooth = "1".equals(cfg.get("smooth"));
            chase = "1".equals(cfg.get("chase"));
            if (cfg.containsKey("horde")) horde = Integer.parseInt(cfg.get("horde").trim());
            if (cfg.containsKey("vehicles")) vehicles = Integer.parseInt(cfg.get("vehicles").trim());
            if (cfg.containsKey("previews")) previews = Integer.parseInt(cfg.get("previews").trim());
            if (parity && previews > 0) {
                int at = PARITY_SHOTS.length;
                PARITY_SHOTS = Arrays.copyOf(PARITY_SHOTS, at + PREVIEW_SHOTS.length);
                System.arraycopy(PREVIEW_SHOTS, 0, PARITY_SHOTS, at, PREVIEW_SHOTS.length);
            }
            if ("1".equals(cfg.get("luasample"))) {
                long us = cfg.containsKey("luasample_us") ? Long.parseLong(cfg.get("luasample_us").trim()) : 1000L;
                LuaSampler.start(us);
                notes.add("Lua sampler every " + us + " us during routes (luasample=1)");
            }
            if (cfg.containsKey("luadirect")) {
                luaDirectForced = "1".equals(cfg.get("luadirect"));
                LuaJit.directCalls = luaDirectForced;
                notes.add("Lua-to-Lua direct calls " + (luaDirectForced ? "on" : "off") + " (luadirect=" + cfg.get("luadirect") + ")");
            }
            if (cfg.containsKey("treebake")) {
                TreeBake.active = "1".equals(cfg.get("treebake"));
                notes.add("tree bake " + (TreeBake.active ? "on" : "off") + " (treebake=" + cfg.get("treebake") + ")");
            }
            if (cfg.containsKey("treepause")) {
                try {
                    benchTreePauseKmh = Math.max(0, Integer.parseInt(cfg.get("treepause").trim()));
                    TreeBake.pauseKmh = benchTreePauseKmh;
                    notes.add("tree bake pause at " + benchTreePauseKmh + " km/h (treepause=" + cfg.get("treepause") + ")");
                } catch (NumberFormatException e) {
                    notes.add("treepause=" + cfg.get("treepause") + " is not a number, ignored");
                }
            }
            if (cfg.containsKey("start")) {
                String[] p = cfg.get("start").split(",");
                forcedStartX = Float.parseFloat(p[0].trim()) + 0.5f;
                forcedStartY = Float.parseFloat(p[1].trim()) + 0.5f;
                forcedStartZ = p.length > 2 ? Integer.parseInt(p[2].trim()) : 0;
            }
            if ("0".equals(cfg.get("tsprites"))) {
                FoliageLod.spritesActive = false;
                notes.add("distant translucent sprite baking disabled (tsprites=0)");
            }
            if ("0".equals(cfg.get("upkeep"))) {
                SilentZombieAudio.active = false;
                CrowdEdgeMemo.active = false;
                ZombieArrivalQueue.active = false;
                ZombieTravelTally.active = false;
                FarThumpCadence.active = false;
                NoiseListSweep.active = false;
                upkeepForcedOff = true;
                notes.add("zombie upkeep patches disabled (upkeep=0)");
            }
            if ("0".equals(cfg.get("new18"))) {
                new18ForcedOff = true;
                UsingPlayerTracker.active = false;
                PersistentSpriteVbo.enabled = false;
                FoliageLod.nearSprites = false;
                LightInfoOnce.active = false;
                CollapseMemo.setActive(false);
                CutawayVisitTrim.active = false;
                FogWalkSkip.active = false;
                FirstBakeBudget.active = false;
                notes.add("options new in 1.8 disabled (new18=0); puddle floor cache stays, it's part of the puddle cache");
            }
            if ("0".equals(cfg.get("rebake"))) {
                RoomIdCheckSkip.active = false;
                CutawayRebakeFilter.active = false;
                OcclusionReuse.setActive(false);
                rebakeFixesForcedOff = true;
                notes.add("room ID skip, cutaway re-bake filter and occlusion reuse disabled (rebake=0)");
            }
            if ("0".equals(cfg.get("puddles"))) {
                PuddleFrameCache.active = false;
                PuddleRedraw.filterActive = false;
                PuddleRedraw.setPacing(false);
                puddleFixesForcedOff = true;
                notes.add("puddle frame cache and low-quality puddle redraw filter/pacing disabled (puddles=0)");
            }
            if (cfg.get("chunks") != null) {
                try {
                    ChunkLoadDistance.force(Integer.parseInt(cfg.get("chunks").trim()));
                    notes.add("chunk load distance forced (chunks=" + cfg.get("chunks").trim() + ")");
                } catch (NumberFormatException ignored) {}
            }
            if ("0".equals(cfg.get("foliage"))) {
                FoliageLod.active = false;
                notes.add("distant foliage baking disabled (foliage=0)");
            }
            if ("0".equals(cfg.get("skins"))) {
                BoneBatch.skinPrecompute = false;
                notes.add("skin transform precompute disabled (skins=0)");
            }
            if ("0".equals(cfg.get("puddleworkers"))) {
                PuddleFrameCache.useWorkers = false;
                puddleWorkersForcedOff = true;
                notes.add("puddles built on the game thread only (puddleworkers=0)");
            }
            if ("0".equals(cfg.get("animmemo"))) {
                AnimConditionMemo.active = false;
                animMemoForcedOff = true;
                notes.add("animation node picks done the stock way (animmemo=0)");
            }
            if ("0".equals(cfg.get("bones"))) {
                BoneBatch.setActive(false);
                notes.add("zombie bone batch disabled (bones=0)");
            }
        } catch (NumberFormatException e) {
            notes.add("bad config value: " + e.getMessage());
        }
        phase = Phase.MENU;
        benchStart = System.nanoTime();
        phaseStart = benchStart;
        lastTickNs = benchStart;
        startWatchdog();
        PZOLogger.success("[BenchmarkHarness] Benchmark mode '" + label + "': output -> " + outDir.getAbsolutePath()
            + " zooms=" + Arrays.toString(zooms) + " route=" + routeTiles + " tiles @ " + routeSpeed + " tiles/s");
    }

    /**
     * stock=1: a vanilla baseline. No patches or governors, PZO only drives the harness, so the same route and sampling
     * can be compared against a normal PZO run.
     */
    /** True while a benchmark config is in place (the harness will run this launch). */
    // Early callers (premain, transforms) use BenchConfig directly; see there why
    public static boolean isConfigured() {
        return BenchConfig.isConfigured();
    }

    public static boolean isStockBaselineRequested() {
        return BenchConfig.isStockBaselineRequested();
    }

    private static Map<String, String> readConfig() {
        return BenchConfig.read();
    }

    public static boolean isActive() {
        return phase != Phase.OFF;
    }

    // upkeep=0: the settings screen's values for those patches are ignored for the run
    static volatile boolean upkeepForcedOff = false;
    static volatile boolean rebakeFixesForcedOff = false;
    // new18=0: the options new in 1.8 held off, for a with/without comparison. The sprite buffer key isn't in the list:
    // through the bridge it would write the player's pzo_config.json, so it's switched off here directly instead
    static volatile boolean new18ForcedOff = false;
    // Card keys a bench config switched off; the Lua settings sync arrives later and mustn't turn them back on
    static final java.util.Set<String> heldOff = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Set by treepause= in pzo-bench.txt; the F10 value is ignored while a bench sets it
    static volatile int benchTreePauseKmh = -1;
    // luaic=0/1: compiled Lua's inline caches held off or on, like luajit
    public static volatile Boolean luaInlineForced;
    // luajit=0/1: the Lua compiler held off or on whatever the Lua settings send; null when the run doesn't say
    static volatile Boolean luaJitForced = null;
    static volatile Boolean methodCacheForced = null;
    static volatile Boolean luaDirectForced = null;
    static final java.util.Set<String> NEW_18_KEYS = java.util.Set.of("JVM_UsingPlayerTrack", "JVM_TranslucentNearBake",
        "JVM_LightInfoOnce", "JVM_CollapseMemo", "JVM_CutawayVisitTrim", "JVM_FogWalkSkip", "JVM_FirstBakeBudget");
    static volatile boolean puddleFixesForcedOff = false;
    static volatile boolean puddleWorkersForcedOff = false, animMemoForcedOff = false;
    private static volatile long lastTickNs;
    private static final long MAIN_STALL_NS = 45_000_000_000L;
    private static final long PHASE_STALL_NS = 240_000_000_000L;

    // A hung main thread never ticks again, so stalls are detected and documented from a separate thread
    private static void startWatchdog() {
        Thread t = new Thread(() -> {
            while (phase != Phase.DONE) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.nanoTime();
                String why = null;
                if (now - lastTickNs > MAIN_STALL_NS) {
                    why = "main thread stopped ticking for " + (now - lastTickNs) / 1_000_000_000L + "s in phase " + phase;
                } else if (now - phaseStart > PHASE_STALL_NS) {
                    why = "phase " + phase + " stalled for " + (now - phaseStart) / 1_000_000_000L + "s (state " + stateName() + ")";
                }
                if (why != null) {
                    PZOLogger.warn("[BenchmarkHarness] " + why + " - writing thread dump");
                    dumpThreads(why);
                    notes.add(why + " (see threads.txt)");
                    finish(false);
                    return;
                }
            }
        }, "PZO-BenchWatchdog");
        t.setDaemon(true);
        t.start();
    }

    private static void dumpThreads(String why) {
        try (PrintWriter w = new PrintWriter(new FileWriter(new File(outDir, "threads.txt")))) {
            w.println(why);
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread th = e.getKey();
                w.println();
                w.println("\"" + th.getName() + "\" state=" + th.getState() + " daemon=" + th.isDaemon());
                for (StackTraceElement el : e.getValue()) w.println("    at " + el);
            }
        } catch (Throwable ignored) {}
    }

    private static void parsePlan(String text) {
        for (String part : text.split(";")) {
            String[] f = part.trim().split(",");
            if (f.length < 8) continue;
            Segment g = new Segment();
            g.name = f[0].trim();
            g.line = "line".equalsIgnoreCase(f[1].trim());
            g.tiles = Integer.parseInt(f[2].trim());
            g.speed = Float.parseFloat(f[3].trim());
            g.dir = Character.toUpperCase(f[4].trim().charAt(0));
            g.time = Float.parseFloat(f[5].trim());
            g.storm = "storm".equalsIgnoreCase(f[6].trim());
            g.threat = "1".equals(f[7].trim()) || "true".equalsIgnoreCase(f[7].trim());
            if (f.length > 8) g.off = f[8].trim().toLowerCase(Locale.ROOT);
            plan.add(g);
        }
        if (!plan.isEmpty()) applySegment(plan.get(0));
    }

    private static void applySegment(Segment g) {
        lineRoute = g.line;
        routeTiles = g.tiles;
        routeSpeed = g.speed;
        routeDir = g.dir;
        timeOfDay = g.time;
        storm = g.storm;
        threat = g.threat;
        List<String> off = List.of(g.off.split("\\+"));
        AhriBenchSwitches.stockModels = off.contains("stockmodels");
        AhriBenchSwitches.streamedPalette = off.contains("streamedpalette");
        AhriBenchSwitches.slotBatches = off.contains("heldbatch");
        AhriBenchSwitches.stockWorld = off.contains("stockworld");
        AhriBenchSwitches.stockComposition = off.contains("stockcomposition");
    }

    private static String segmentName() {
        return plan.isEmpty() ? null : plan.get(segIndex).name;
    }

    private static void enter(Phase p) {
        phase = p;
        LuaSampler.measuring = p == Phase.ROUTE;
        phaseStart = System.nanoTime();
        PZOLogger.info("[BenchmarkHarness] -> " + p + (p == Phase.SETTLE ? " (zoom " + zooms[zoomIndex]
            + (plan.isEmpty() ? "" : ", segment " + segmentName()) + ")" : ""));
    }

    private static String stateName() {
        Object s = GameWindow.states != null ? GameWindow.states.current : null;
        return s == null ? "" : s.getClass().getSimpleName();
    }

    // alife_scene=1: Project A-Life's own perf lab scene (fixed seed: 100 zombies and 8 NPCs in a ring around the
    // player), so every launch measures the same fight. The lab only opens with A-Life's Diagnostics option on, so its
    // permission check is passed over for this one call; the save is a throwaway bench copy.
    private static boolean alifeScene;

    private static void startALifeScene() {
        try {
            Object[] r = runLua("local lab = ProjectALife and ProjectALife.PerfLab "
                + "if lab == nil or type(lab.sceneStart) ~= 'function' then return 'no A-Life perf lab' end "
                + "local allowed = lab.allowed "
                + "lab.allowed = function() return true end "
                + "local ok, ran, why = pcall(lab.sceneStart) "
                + "lab.allowed = allowed "
                + "if not ok then return 'error: ' .. tostring(ran) end "
                + "return tostring(ran) .. ' ' .. tostring(why)");
            notes.add("A-Life perf scene: " + (r.length > 0 ? r[0] : "?"));
        } catch (Throwable t) {
            notes.add("A-Life perf scene failed: " + t);
        }
    }

    // Every other shot is Ahri's own, so what moves by itself while paused shows up as the noise level
    private static final String[] WORLD_SHOTS = {"ahri0", "ahri1", "stockmodels", "ahri2", "stockworld", "ahri3", "stock", "ahri4"};
    private static final String[] UI_SHOTS = {"ui_ahri0", "ui_ahri1", "ui_stockcomposition", "ui_ahri2"};
    private static final String[] PREVIEW_SHOTS = {"ui_ahri3", "ui_ahri4", "ui_stockmodels", "ui_ahri5"};
    private static String[] PARITY_SHOTS = WORLD_SHOTS;
    private static int captureFrames;
    private static boolean parity, smooth, chase;
    private static int parityStep, horde, vehicles, previews;

    private static String parityShot(int step) {
        return shotName(false).replace("_noui.png", "_parity_" + PARITY_SHOTS[step] + ".png");
    }

    private static void applyParityStep(int step) {
        String shot = PARITY_SHOTS[step];
        AhriBenchSwitches.stockModels = shot.endsWith("stockmodels") || shot.equals("stock");
        AhriBenchSwitches.stockWorld = shot.equals("stockworld") || shot.equals("stock");
        AhriBenchSwitches.stockComposition = shot.equals("ui_stockcomposition");
        UIManager.setVisibleAllUI(shot.startsWith("ui_"));
    }

    // The same models in the same places every run; damage and colour still vary by launch
    private static void spawnVehicles() {
        try {
            Object[] r = runLua("local kinds = {'Base.CarNormal', 'Base.PickUpTruck', 'Base.Van', 'Base.SUV', 'Base.CarStationWagon', "
                + "'Base.SportsCar', 'Base.StepVan', 'Base.CarLightsPolice'} "
                + "local n, i, cell = 0, 0, getCell() "
                + "for ring = 0, 30 do for col = -3, 3 do if n < " + vehicles + " and i < 400 then i = i + 1 "
                + "local y = (ring % 2 == 0 and 1 or -1) * (4 + 6 * math.floor(ring / 2)) "
                + "local sq = cell:getGridSquare(" + (int) startX + " + col * 5, " + (int) startY + " + y, 0) "
                + "if sq then local ok, v = pcall(addVehicleDebug, kinds[n % #kinds + 1], IsoDirections.N, 0, sq) "
                + "if ok and v then n = n + 1 end end end end end "
                + "return n");
            notes.add("extra vehicles: " + (r.length > 0 ? r[0] : "?"));
        } catch (Throwable t) {
            notes.add("extra vehicles failed: " + t);
        }
    }

    private static void showPreviews() {
        try {
            runLua("for i = 0, " + (previews - 1) + " do "
                + "local p = ISUI3DModel:new(40 + (i % 8) * 260, 60 + math.floor(i / 8) * 420, 240, 400) "
                + "p:initialise() p:instantiate() p:setState('idle') p:setCharacter(getPlayer()) "
                + "p:setDirection(i % 2 == 0 and IsoDirections.S or IsoDirections.E) p:setIsometric(i % 4 > 1) p:addToUIManager() end "
                + "return true");
            notes.add("character previews: " + previews);
        } catch (Throwable t) {
            notes.add("character previews failed: " + t);
        }
    }

    private static void spawnHorde() {
        try {
            Object[] r = runLua("local n = 0 "
                + "for i = 1, " + horde + " do "
                + "local a, d = i * 2.399963, 3 + 11 * math.sqrt(i / " + horde + ") "
                + "local z = addZombiesInOutfit(math.floor(" + startX + " + math.cos(a) * d), math.floor(" + startY
                + " + math.sin(a) * d), " + startZ + ", 1, nil, 50) "
                + "if z then n = n + z:size() end end "
                + "return n");
            notes.add("extra zombies: " + (r.length > 0 ? r[0] : "?"));
        } catch (Throwable t) {
            notes.add("extra zombies failed: " + t);
        }
    }

    private static Object[] runLua(String code) throws Exception {
        LuaClosure closure = LuaCompiler.loadstring(code, "PZOBench", LuaManager.env);
        LuaReturn ret = LuaManager.caller.protectedCall(LuaManager.thread, closure);
        if (!ret.isSuccess()) {
            throw new IllegalStateException("Lua error: " + ret.getErrorString());
        }
        Object[] out = new Object[ret.size()];
        for (int i = 0; i < out.length; i++) out[i] = ret.get(i);
        return out;
    }

    private static java.lang.reflect.Field forceDoneField;

    // "Click to Start": GameLoadingState only continues once forceDone is set by a click; it still checks
    // done / streamer / animation loading itself before acting on it, so this cannot cut the load short
    private static void pressClickToStart() throws Exception {
        Object state = GameWindow.states.current;
        if (forceDoneField == null) {
            forceDoneField = state.getClass().getDeclaredField("forceDone");
            forceDoneField.setAccessible(true);
        }
        forceDoneField.setBoolean(state, true);
    }

    private static void applyZoom() {
        Core.getInstance().offscreenBuffer.autoZoom[0] = false;
        Core.getInstance().offscreenBuffer.setZoomAndTargetZoom(0, zooms[zoomIndex]);
    }

    // Same light and weather in every run: noon, no rain or fog, no wounds or infection progressing
    private static void normalizeScene() throws Exception {
        runLua(
            "pcall(function() getGameTime():setTimeOfDay(" + timeOfDay + ") end)\n"
            + "pcall(function() getClimateManager():stopWeatherAndThunder() end)\n"
            + "local p = getPlayer()\n"
            + "if p then pcall(function() p:getBodyDamage():RestoreToFullHealth() end) end\n"
            + "return true\n");
        applyWeather();
    }

    private static void applyWeather() {
        ClimateManager cm = ClimateManager.getInstance();
        float[][] storming = {
            {ClimateManager.FLOAT_PRECIPITATION_INTENSITY, 1.0f},
            {ClimateManager.FLOAT_FOG_INTENSITY, 1.0f},
            {ClimateManager.FLOAT_CLOUD_INTENSITY, 1.0f},
            {ClimateManager.FLOAT_WIND_INTENSITY, 0.8f},
        };
        for (float[] f : storming) {
            ClimateManager.ClimateFloat cf = cm.getClimateFloat((int) f[0]);
            cf.setAdminValue(f[1]);
            cf.setEnableAdmin(storm);
        }
        // Ground water pinned too: dry when clear, soaked in a storm, so a clear segment after a storm is not wet
        zombie.iso.IsoPuddles puddles = zombie.iso.IsoPuddles.getInstance();
        for (int id : new int[] {zombie.iso.IsoPuddles.FLOAT_WETGROUND, zombie.iso.IsoPuddles.FLOAT_MUDDYPUDDLES,
                zombie.iso.IsoPuddles.FLOAT_PUDDLESSIZE}) {
            zombie.iso.IsoPuddles.PuddlesFloat pf = puddles.getPuddlesFloat(id);
            if (pf == null) continue;
            pf.setAdminValue(storm ? 1.0f : 0.0f);
            pf.setEnableAdmin(true);
        }
    }

    // Lightning at the player on a fixed cadence: the flash relights the scene, which is part of the storm's cost
    private static void stormTick(long now) {
        if (!storm || now - lastLightningNs < 2_000_000_000L) return;
        lastLightningNs = now;
        IsoPlayer p = IsoPlayer.players[0];
        if (p != null) {
            ClimateManager.getInstance().getThunderStorm().triggerThunderEvent((int) p.getX(), (int) p.getY(), false, true, true);
        }
    }

    private static void setPaused(boolean paused) throws Exception {
        runLua(paused ? "setGameSpeed(0)\nsetShowPausedMessage(false)\nreturn true\n" : "setGameSpeed(1)\nreturn true\n");
    }

    private static BenchFrameEvent frameEvent;
    // Simulation-level counters at the first measured frame, so loading and warmup are excluded
    private static long[] simBase;
    private static long simFrameBase;

    private static long gameWaitNs;
    private static int gameWaitFrames;

    private static void sampleFrame(long now) {
        int fc = IsoCamera.frameState.frameCount;
        if (fc == lastFrameCount) return;
        if (simBase == null) {
            simBase = new long[UnseenZombieSimGovernor.zombiesPerLevel.length + 1];
            for (int i = 0; i < simBase.length - 1; i++) simBase[i] = UnseenZombieSimGovernor.zombiesPerLevel[i].get();
            simBase[simBase.length - 1] = UnseenZombieSimGovernor.zombiesCapped.get();
            simFrameBase = zombie.MovingObjectUpdateScheduler.instance.getFrameCounter();
        }
        if (lastFrameCount != -1) {
            frameTimes.add(now - lastFrameNs);
            // How long the last frame hand-off waited for the render thread to free a slot
            gameWaitNs += zombie.core.SpriteRenderer.getWaitTime();
            gameWaitFrames++;
        }
        // An unfocused window is scheduled differently by Windows (no foreground boost, often efficiency cores)
        if (!org.lwjglx.opengl.Display.isActive()) unfocusedFrames++;
        lastFrameCount = fc;
        lastFrameNs = now;
        if (frameEvent != null) frameEvent.commit();
        frameEvent = new BenchFrameEvent();
        frameEvent.zoom = zooms[zoomIndex];
        frameEvent.begin();
    }

    // Square loop E, S, W, N back to the start tile, or route=line: straight out in routeDir
    private static boolean moveAlongRoute(long elapsedNs) {
        IsoPlayer p = IsoPlayer.players[0];
        if (p == null) return true;
        float d = routeSpeed * (elapsedNs / 1e9f);
        if (lineRoute) {
            if (d >= routeTiles) {
                GameCompat.teleport(p, startX, startY, startZ);
                return true;
            }
            float lx = startX, ly = startY;
            switch (routeDir) {
                case 'E': lx += d; break;
                case 'N': ly -= d; break;
                case 'S': ly += d; break;
                default: lx -= d; break;
            }
            place(p, lx, ly);
            return false;
        }
        float total = routeTiles * 4.0f;
        if (d >= total) {
            GameCompat.teleport(p, startX, startY, startZ);
            return true;
        }
        int leg = (int) (d / routeTiles);
        float o = d - leg * routeTiles;
        float x = startX, y = startY;
        switch (leg) {
            case 0: x += o; break;
            case 1: x += routeTiles; y += o; break;
            case 2: x += routeTiles - o; y += routeTiles; break;
            default: y += routeTiles - o; break;
        }
        place(p, x, y);
        return false;
    }

    // teleportTo only knows whole tiles, so the camera jumps a tile at a time. smooth=1 walks in between
    private static void place(IsoPlayer p, float x, float y) {
        if (smooth) {
            FixedSimulation.beforeStep = () -> placeExactly(p, x, y);
            return;
        }
        GameCompat.teleport(p, x, y, startZ);
    }

    private static void placeExactly(IsoPlayer p, float x, float y) {
        if (phase != Phase.ROUTE) return;
        GameCompat.teleport(p, x, y, startZ);
        p.setX(x);
        p.setY(y);
        p.setLastX(x);
        p.setLastY(y);
    }

    private static String shotName(boolean ui) {
        String seg = segmentName();
        return "pzo_bench_" + label + (seg == null ? "" : "_" + seg) + "_z" + Math.round(zooms[zoomIndex] * 100)
            + (ui ? "_ui" : "_noui") + ".png";
    }

    public static void tick() {
        if (phase == Phase.OFF || phase == Phase.DONE) return;
        long now = System.nanoTime();
        lastTickNs = now;
        try {
            if (now - benchStart > (plan.isEmpty() ? TIMEOUT_NS : PLAN_TIMEOUT_NS)) {
                notes.add("timeout in phase " + phase + " (state " + stateName() + ")");
                finish(false);
                return;
            }
            String state = stateName();
            // Re-asserted every frame while measuring: a mouse-wheel scroll would otherwise change the scene
            if (phase == Phase.SETTLE || phase == Phase.ROUTE || phase == Phase.SHOT_NOUI || phase == Phase.PARITY || phase == Phase.SHOT_UI) {
                applyZoom();
            }
            if (phase.ordinal() >= Phase.WARMUP.ordinal()) {
                IsoPlayer p = IsoPlayer.players[0];
                // Heal first: several zombie hits in one frame can push BodyDamage health below zero before the
                // game's own god-mode restore runs, and isDead() reads that transient value
                if (p != null) protectPlayer(p);
                // A dead player swaps the scene for the death screen (no vision cone, no lighting falloff), which
                // makes the run incomparable. Only a death that sticks after healing counts.
                if (p != null && p.isDead() && !p.isOnDeathDone()) {
                    deadTicks++;
                } else {
                    deadTicks = 0;
                }
                if (p == null || p.isOnDeathDone() || deadTicks > 30) {
                    notes.add("player died in phase " + phase + " - the bench save's character is not viable");
                    finish(false);
                    return;
                }
                // The screenshots pause the game themselves
                if (phase.ordinal() < Phase.SHOT_NOUI.ordinal()) keepUnpaused(now);
            }
            switch (phase) {
                case MENU:
                    if (!"MainScreenState".equals(state)) {
                        if (state.contains("Loading")) enter(Phase.LOADING);
                        break;
                    }
                    // Lua resets (for the save's mod set) drop the handler, so it is re-queued while still on the menu
                    if (now - lastQueueAttempt > MENU_REQUEUE_NS || lastQueueAttempt == 0) {
                        lastQueueAttempt = now;
                        runLua(
                            "if PZOBenchHandler then Events.OnFETick.Remove(PZOBenchHandler) end\n"
                            + "PZOBenchHandler = function()\n"
                            + "  local ms = MainScreen and MainScreen.instance\n"
                            // MainScreen ignores menu actions while its start-up delay runs
                            + "  if not ms or (ms.delay and ms.delay > 0) or not MainScreen.latestSaveWorld then return end\n"
                            + "  if ms.checkSavefileModal then\n"
                            + "    print('[PZOBench] auto-accepting savefile conversion modal')\n"
                            + "    ms.checkSavefileModal:destroy()\n"
                            + "    ms.checkSavefileModal = nil\n"
                            + "    MainScreen.continueLatestSaveAux(false, false)\n"
                            + "    Events.OnFETick.Remove(PZOBenchHandler)\n"
                            + "    PZOBenchHandler = nil\n"
                            + "    return\n"
                            + "  end\n"
                            + "  Events.OnFETick.Remove(PZOBenchHandler)\n"
                            + "  PZOBenchHandler = nil\n"
                            + "  print('[PZOBench] continuing ' .. tostring(MainScreen.latestSaveWorld) .. ' (' .. tostring(MainScreen.latestSaveGameMode) .. ')')\n"
                            + "  MainScreen.continueLatestSave(MainScreen.latestSaveGameMode, MainScreen.latestSaveWorld)\n"
                            + "  if ms.checkSavefileModal then\n"
                            + "    print('[PZOBench] auto-accepting savefile conversion modal post-call')\n"
                            + "    ms.checkSavefileModal:destroy()\n"
                            + "    ms.checkSavefileModal = nil\n"
                            + "    MainScreen.continueLatestSaveAux(false, false)\n"
                            + "  end\n"
                            + "end\n"
                            + "Events.OnFETick.Add(PZOBenchHandler)\n"
                            + "return true\n");
                    }
                    break;
                case LOADING:
                    if ("GameLoadingState".equals(state)) {
                        pressClickToStart();
                    }
                    if ("IngameState".equals(state) && IsoPlayer.players[0] != null) {
                        IsoPlayer p = IsoPlayer.players[0];
                        protectPlayer(p);
                        // The start tile comes straight from the save on the first in-game frame and the player is
                        // pinned there from now on, so stray input or a moving vehicle cannot shift the scene
                        p.ensureNotInVehicle();
                        startX = (int) p.getX() + 0.5f;
                        startY = (int) p.getY() + 0.5f;
                        startZ = (int) p.getZ();
                        if (!Float.isNaN(forcedStartX)) {
                            startX = forcedStartX;
                            startY = forcedStartY;
                            startZ = forcedStartZ;
                        }
                        notes.add(String.format(Locale.ROOT, "start tile %.0f,%.0f,%d", startX, startY, startZ));
                        // God mode doesn't hold with every mod in a save, and one drag-down puts up the death screen for the
                        // rest of the run. Only the bench copy of the save sees this
                        zombie.SandboxOptions.instance.lore.zombiesDragDown.setValue(false);
                        normalizeScene();
                        enter(Phase.WARMUP);
                        if (alifeScene) startALifeScene();
                        hordePending = horde > 0 || vehicles > 0 || previews > 0;
                    }
                    break;
                case WARMUP:
                    GameCompat.teleport(IsoPlayer.players[0], startX, startY, startZ);
                    // The squares around a forced start tile have to stream in first
                    if (hordePending && now - phaseStart > WARMUP_NS / 2) {
                        hordePending = false;
                        if (vehicles > 0) spawnVehicles();
                        if (horde > 0) spawnHorde();
                        if (previews > 0) showPreviews();
                    }
                    if (now - phaseStart > WARMUP_NS) {
                        if (presentationTest) {
                            PerformanceSettings.instance.setFramerate(60);
                            notes.add("Presentation test: 60 FPS real-frame cap, VSync enabled");
                        }
                        PerformanceSettings.instance.setFramerateUncapped(!presentationTest);
                        RenderThread.invokeOnRenderContext(() -> org.lwjglx.opengl.Display.setVSyncEnabled(presentationTest));
                        zoomIndex = 0;
                        applyZoom();
                        enter(Phase.SETTLE);
                    }
                    break;
                case SETTLE:
                    GameCompat.teleport(IsoPlayer.players[0], startX, startY, startZ);
                    if (now - phaseStart < 100_000_000L) {
                        normalizeScene();
                    }
                    if (now - phaseStart > (zoomIndex == 0 && !plan.isEmpty() ? SEGMENT_SETTLE_NS : SETTLE_NS)) {
                        frameTimes.clear();
                        unfocusedFrames = 0;
                        lastFrameCount = -1;
                        gameWaitNs = 0;
                        gameWaitFrames = 0;
                        GpuFrameTimer.start();
                        if (LaunchOptimization.AHRI_FRAME_GENERATION.enabled()) AhriFrameGeneration.startMeasuring();
                        captured = false;
                        enter(Phase.ROUTE);
                    }
                    break;
                case ROUTE:
                    stormTick(now);
                    sampleFrame(now);
                    if (captureFrames > 0 && !captured && now - phaseStart > 3_000_000_000L) {
                        captured = true;
                        String seg = segmentName();
                        AhriFrameCapture.start(new File(outDir, "frames_" + (seg == null ? "" : seg + "_") + "z"
                            + Math.round(zooms[zoomIndex] * 100)), captureFrames);
                    }
                    if (moveAlongRoute(now - phaseStart)) {
                        frameEvent = null;
                        recordZoom();
                        IsoPlayer shown = IsoPlayer.players[0];
                        if (shown.isDead() || shown.isPlayingDeathSound()) notes.add("character died during " + shotName(false));
                        setPaused(true);
                        UIManager.setVisibleAllUI(false);
                        enter(Phase.SHOT_NOUI);
                    }
                    break;
                case SHOT_NOUI:
                    GameCompat.teleport(IsoPlayer.players[0], startX, startY, startZ);
                    if (now - phaseStart > SHOT_DELAY_NS) {
                        notes.add(String.format(Locale.ROOT, "zoom %.2f: camera zoom at screenshot %.3f, player %.1f,%.1f",
                            zooms[zoomIndex], Core.getInstance().getZoom(0), IsoPlayer.players[0].getX(), IsoPlayer.players[0].getY()));
                        Core.getInstance().TakeFullScreenshot(shotName(false));
                        if (parity) {
                            parityStep = 0;
                            applyParityStep(0);
                            enter(Phase.PARITY);
                        } else {
                            UIManager.setVisibleAllUI(true);
                            enter(Phase.SHOT_UI);
                        }
                    }
                    break;
                case PARITY:
                    GameCompat.teleport(IsoPlayer.players[0], startX, startY, startZ);
                    if (now - phaseStart > 400_000_000L) {
                        if (parityStep == 0) notes.add("parity shots paused: " + zombie.GameTime.isGamePaused());
                        Core.getInstance().TakeFullScreenshot(parityShot(parityStep));
                        if (++parityStep < PARITY_SHOTS.length) {
                            applyParityStep(parityStep);
                            enter(Phase.PARITY);
                        } else {
                            if (!plan.isEmpty()) applySegment(plan.get(segIndex));
                            else applyParityStep(0);
                            UIManager.setVisibleAllUI(true);
                            enter(Phase.SHOT_UI);
                        }
                    }
                    break;
                case SHOT_UI:
                    if (now - phaseStart > SHOT_DELAY_NS) {
                        Core.getInstance().TakeFullScreenshot(shotName(true));
                        setPaused(false);
                        zoomIndex++;
                        if (zoomIndex < zooms.length) {
                            applyZoom();
                            enter(Phase.SETTLE);
                        } else if (segIndex + 1 < plan.size()) {
                            segIndex++;
                            applySegment(plan.get(segIndex));
                            protectPlayer(IsoPlayer.players[0]);
                            GameCompat.teleport(IsoPlayer.players[0], startX, startY, startZ);
                            zoomIndex = 0;
                            applyZoom();
                            enter(Phase.SETTLE);
                        } else {
                            finish(true);
                        }
                    }
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            notes.add("error in phase " + phase + ": " + t);
            PZOLogger.warn("[BenchmarkHarness] " + t);
            if (phase != Phase.MENU) {
                finish(false);
            }
        }
    }

    private static void recordZoom() {
        String render = GpuFrameTimer.stopJson();
        long[] ft = new long[frameTimes.size()];
        for (int i = 0; i < ft.length; i++) ft[i] = frameTimes.get(i);
        Arrays.sort(ft);
        double avgMs = 0;
        for (long v : ft) avgMs += v / 1e6;
        avgMs = ft.length > 0 ? avgMs / ft.length : 0;
        double p99 = ft.length > 0 ? ft[Math.min(ft.length - 1, (int) (ft.length * 0.99))] / 1e6 : 0;
        // 1% low = average of the slowest 1% of frames
        int n1 = Math.max(1, ft.length / 100);
        double low = 0;
        for (int i = Math.max(0, ft.length - n1); i < ft.length; i++) low += ft[i] / 1e6;
        low = ft.length > 0 ? low / n1 : 0;
        double unfocusedPct = ft.length > 0 ? 100.0 * unfocusedFrames / ft.length : 0;
        if (unfocusedFrames > 0) {
            notes.add(String.format(Locale.ROOT, "zoom %.2f: window unfocused for %.1f%% of measured frames", zooms[zoomIndex], unfocusedPct));
        }
        unfocusedFrames = 0;
        if (zoomJson.length() > 0) zoomJson.append(",\n");
        String seg = segmentName();
        zoomJson.append(String.format(Locale.ROOT,
            "    {" + (seg == null ? "" : "\"segment\": \"" + esc(seg) + "\", \"weather\": \"" + (storm ? "storm" : "clear")
                + "\", \"threat\": " + threat + ", \"off\": \"" + esc(plan.get(segIndex).off) + "\", ") + "\"zoom\": %.2f, \"frames\": %d, \"avg_ms\": %.3f, \"avg_fps\": %.1f, \"p99_ms\": %.3f, \"low1_fps\": %.1f, "
                + "\"unfocused_pct\": %.1f, \"render_thread\": %s, \"game_thread\": {\"wait_ms\": %.3f}, \"shot_noui\": \"%s\", \"shot_ui\": \"%s\"}",
            zooms[zoomIndex], ft.length, avgMs, avgMs > 0 ? 1000.0 / avgMs : 0, p99, low > 0 ? 1000.0 / low : 0, unfocusedPct,
            render == null ? "null" : render, gameWaitFrames > 0 ? gameWaitNs / 1e6 / gameWaitFrames : 0.0, shotName(false), shotName(true)));
    }

    // threat=1: zombies see, chase and attack the player (only death is prevented), so AI, pathfinding and
    // combat cost show up the way they do in real play. Default runs keep the player invisible.
    private static boolean threat;
    private static int unfocusedFrames;
    private static int deadTicks;
    private static long lastUnpauseCheck;
    private static boolean pauseNoted;

    // The Survival Guide (shown on load when its option is on) and other modal panels pause single player, and a
    // paused world renders far faster than a running one, which would make the run meaningless
    private static void keepUnpaused(long now) {
        if (now - lastUnpauseCheck < 250_000_000L) return;
        lastUnpauseCheck = now;
        try {
            Object[] r = runLua(
                "local fixed = false\n"
                + "if SurvivalGuide and SurvivalGuide.instance and SurvivalGuide.instance:isVisible() then SurvivalGuide.instance:setVisible(false) fixed = true end\n"
                + "if isGamePaused() then setGameSpeed(1) fixed = true end\n"
                + "return fixed\n");
            if (r.length > 0 && Boolean.TRUE.equals(r[0]) && !pauseNoted) {
                pauseNoted = true;
                notes.add("closed a pausing panel / unpaused in phase " + phase);
            }
        } catch (Throwable ignored) {}
    }

    // A recording started with -XX:StartFlightRecording is only written on a clean JVM exit, and the quit below can
    // end in Runtime.halt, so every running recording is dumped into the run folder first
    private static void dumpFlightRecordings() {
        try {
            int i = 0;
            for (jdk.jfr.Recording r : jdk.jfr.FlightRecorder.getFlightRecorder().getRecordings()) {
                if (r.getState() != jdk.jfr.RecordingState.RUNNING) continue;
                File out = new File(outDir, i == 0 ? "profile.jfr" : "profile-" + i + ".jfr");
                r.dump(out.toPath());
                PZOLogger.info("[BenchmarkHarness] Flight recording written to " + out.getAbsolutePath());
                i++;
            }
        } catch (Throwable t) {
            PZOLogger.warn("[BenchmarkHarness] Could not dump flight recording: " + t);
        }
    }

    // Re-applied every tick: a Lua mod or save script can switch god mode off, and wounds, infection or a fall
    // inherited from the save would otherwise kill the character mid-route and void the run
    private static void protectPlayer(IsoPlayer p) {
        try {
            // The unforced setters check a debug/admin role capability and switch the cheat OFF without it
            if (!p.isGodMod()) GameCompat.setBenchmarkCheat(p, true, true);
            boolean seen = threat || chase;
            if (p.isInvisible() == seen) GameCompat.setBenchmarkCheat(p, false, !seen);
            if (p.isZombiesDontAttack() == threat) p.getCheats().set(zombie.characters.CheatType.ZOMBIES_DONT_ATTACK, !threat);
            if (p.getBodyDamage() != null && (p.getBodyDamage().isInfected() || p.getBodyDamage().getHealth() < 90.0f)) {
                p.getBodyDamage().setInfected(false);
                p.getBodyDamage().RestoreToFullHealth();
            }
            if (p.getHealth() < 1.0f && !p.isOnDeathDone()) p.setHealth(1.0f);
            p.setDeathDragDown(false);
        } catch (Throwable ignored) {}
    }

    // Average zombies per scheduler frame at each level (SIXTEENTH .. FULL) and how many were capped
    private static String simLevelsJson() {
        if (simBase == null) return "null";
        long frames = Math.max(1, zombie.MovingObjectUpdateScheduler.instance.getFrameCounter() - simFrameBase);
        String[] names = {"sixteenth", "eighth", "quarter", "half", "full"};
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < names.length && i < simBase.length - 1; i++) {
            long n = UnseenZombieSimGovernor.zombiesPerLevel[i].get() - simBase[i];
            sb.append('"').append(names[i]).append("\": ").append(String.format(java.util.Locale.ROOT, "%.1f", n / (double) frames)).append(", ");
        }
        long capped = UnseenZombieSimGovernor.zombiesCapped.get() - simBase[simBase.length - 1];
        sb.append("\"capped\": ").append(String.format(java.util.Locale.ROOT, "%.1f", capped / (double) frames));
        sb.append(", \"frames\": ").append(frames).append('}');
        return sb.toString();
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static synchronized void finish(boolean ok) {
        if (phase == Phase.DONE) return;
        phase = Phase.DONE;
        String luaSampler = LuaSampler.finish(outDir);
        try (PrintWriter w = new PrintWriter(new FileWriter(new File(outDir, "results.json")))) {
            StringBuilder ns = new StringBuilder();
            for (String n : notes) {
                if (ns.length() > 0) ns.append(", ");
                ns.append('"').append(esc(n)).append('"');
            }
            w.println("{");
            w.println("  \"label\": \"" + esc(label) + "\",");
            w.println("  \"ok\": " + ok + ",");
            w.println("  \"screen\": [" + Core.getInstance().getScreenWidth() + ", " + Core.getInstance().getScreenHeight() + "],");
            w.println("  \"route\": {\"tiles\": " + routeTiles + ", \"tiles_per_s\": " + routeSpeed + ", \"shape\": \""
                + (lineRoute ? "line " + routeDir : "square") + "\"},");
            w.println("  \"scene\": {\"weather\": \"" + (storm ? "storm" : "clear") + "\", \"time\": " + timeOfDay + "},");
            w.println("  \"threat\": " + threat + ",");
            w.println("  \"fsr_requested\": " + WorldUpscalerGovernor.isRequestedAtLaunch() + ",");
            if (Boolean.getBoolean("pzo.ahriModelDiagnostics")) {
                w.println("  \"ahri_models\": " + AhriOpaqueModelPass.diagnosticJson() + ",");
                w.println("  \"ahri_submission\": " + AhriModelSubmission.diagnosticJson() + ",");
            }
            if (AhriCompositionPatch.ON) {
                w.println("  \"ahri_composition\": " + AhriComposition.diagnosticJson() + ",");
                if (LaunchOptimization.AHRI_FRAME_GENERATION.enabled()) {
                    w.println("  \"frame_generation\": " + AhriFrameGeneration.diagnosticJson() + ",");
                }
            }
            if (LaunchOptimization.AHRI_SPRITE_SHADER.enabled()) {
                w.println("  \"ahri_sprite_shader\": " + AhriSpriteShader.diagnosticJson() + ",");
            }
            if (AhriWorldStatsPatch.wanted()) {
                w.println("  \"ahri_world\": " + AhriWorldStats.diagnosticJson() + ",");
            }
            w.println("  \"fsr_active\": " + WorldUpscalerGovernor.isActive() + ",");
            w.println("  \"fsr_hooks_installed\": " + WorldRenderScale.isInstalled() + ",");
            w.println("  \"fsr_render_scale\": " + WorldRenderScale.getRenderThreadScale() + ",");
            w.println("  \"fsr_frames_upscaled\": " + WorldUpscalerGovernor.framesUpscaled.get() + ",");
            w.println("  \"fsr_shaders_rewritten\": " + WorldRenderScale.shadersRewritten + ",");
            w.println("  \"vehicle_anim_updates_skipped\": " + VehicleAnimSkipGovernor.updatesSkipped.get() + ",");
            w.println("  \"vehicle_anim_updates_run\": " + VehicleAnimSkipGovernor.updatesRun.get() + ",");
            w.println("  \"vehicle_los_tests_rejected\": " + VehicleLosGovernor.testsRejected.get() + ",");
            w.println("  \"vehicle_los_tests_run\": " + VehicleLosGovernor.testsRun.get() + ",");
            w.println("  \"vehicle_box_checks\": " + VehicleLosGovernor.boxChecks.get() + ",");
            w.println("  \"vehicle_box_mismatches\": " + VehicleLosGovernor.boxMismatches.get() + ",");
            w.println("  \"spotted_lookups_hashed\": " + SpottedListGovernor.lookupsHashed.get() + ",");
            w.println("  \"spotted_mirror_rebuilds\": " + SpottedListGovernor.rebuilds.get() + ",");
            w.println("  \"zombie_sim_levels_per_frame\": " + simLevelsJson() + ",");
            w.println("  \"textures_downscaled_off_main\": " + TextureDownscaleGovernor.texturesDownscaled.get() + ",");
            w.println("  \"burn_loop_forced_removals\": " + BurnLoopGuard.forcedRemovals.get() + ",");
            w.println("  \"light_switch_cache_hits\": " + GameThreadPatches.lightSwitchHits.get() + ",");
            w.println("  \"chunk_handoffs_deferred\": " + GameThreadPatches.handoffsDeferred.get() + ",");
            w.println("  \"weather_tiles_built\": " + WeatherTileBatcher.tilesBuilt.get() + ",");
            w.println("  \"weather_tile_draws\": " + WeatherTileBatcher.tileDraws.get() + ",");
            w.println("  \"action_zombies_deferred\": " + ActionParallel.deferred.get() + ",");
            w.println("  \"action_values_pre_read\": " + ActionParallel.preRead.get() + ",");
            w.println("  \"action_pre_read_hits\": " + ActionParallel.preReadHits.get() + ",");
            w.println("  \"action_pre_read_checks\": " + ActionParallel.checks.get() + ",");
            w.println("  \"action_pre_read_mismatches\": " + ActionParallel.mismatches.get() + ",");
            w.println("  \"anim_condition_walks\": " + AnimConditionMemo.calls + ",");
            w.println("  \"anim_nodes_skipped\": " + AnimConditionMemo.skipped + ",");
            w.println("  \"anim_condition_checks\": " + AnimConditionMemo.checks.get() + ",");
            w.println("  \"anim_condition_mismatches\": " + AnimConditionMemo.mismatches.get() + ",");
            w.println("  \"chunk_bakes_held\": " + ChunkBakeBudget.bakesHeld.get() + ",");
            w.println("  \"puddle_shader_units_rewritten\": " + ShaderEarlyDepth.unitsRewritten.get() + ",");
            w.println("  \"bone_batch_zombies\": " + BoneBatch.deferred.get() + ",");
            w.println("  \"bone_batch_batches\": " + BoneBatch.batches.get() + ",");
            w.println("  \"skins_precomputed\": " + BoneBatch.skinsPrecomputed.sum() + ",");
            w.println("  \"skin_checks\": " + BoneBatch.checks.get() + ",");
            w.println("  \"skin_mismatches\": " + BoneBatch.mismatches.get() + ",");
            w.println("  \"frame_workers\": " + FrameWorkers.workerCount() + ",");
            w.println("  \"foliage_chunk_flips\": " + FoliageLod.chunkFlips.get() + ",");
            w.println("  \"script_lookup_hits\": " + ScriptLookupCache.hits.sum() + ",");
            w.println("  \"luajit_active\": " + LuaJit.active + ",");
            w.println("  \"luajit_direct_calls\": " + LuaJit.directCalls + ",");
            w.println("  \"luajit_compiled\": " + LuaJit.compiled.sum() + ",");
            w.println("  \"luajit_promoted\": " + LuaJit.promoted.sum() + ",");
            w.println("  \"luajit_numeric_blocks\": " + LuaJit.numericBlocks.sum() + ",");
            w.println("  \"luajit_promotion_failures\": " + LuaJit.promotionFailed.sum() + ",");
            w.println("  \"luajit_numeric_hits\": " + LuaJit.numericHits.sum() + ",");
            w.println("  \"luajit_numeric_misses\": " + LuaJit.numericMisses.sum() + ",");
            w.println("  \"luajit_interpreted\": " + LuaJit.failed.sum() + ",");
            w.println("  \"luajit_split\": " + LuaJit.split.sum() + ",");
            w.println("  \"luajit_pieces\": " + LuaJit.pieces.sum() + ",");
            w.println("  \"luajit_too_big\": " + LuaJit.tooBigCount.sum() + ",");
            w.println("  \"luajit_largest_method\": " + LuaJit.largestPiece.get() + ",");
            w.println("  \"luajit_hot_requested\": " + LuaJitHot.requested + ",");
            w.println("  \"luajit_hot_samples\": " + LuaJitHot.samples + ",");
            w.println("  \"luajit_excluded\": " + LuaJit.excluded.sum() + ",");
            w.println("  \"luajit_errors_skipped\": " + LuaJit.errorsSkipped.sum() + ",");
            w.println("  \"lua_handler_ms\": " + LuaEventPatches.report(40) + ",");
            w.println("  \"lua_sampler\": " + luaSampler + ",");
            w.println("  \"fast_java_calls\": \"" + esc(FastJavaCalls.report()) + "\",");
            w.println("  \"lua_method_cache\": \"" + esc(LuaLookupCache.report()) + "\",");
            w.println("  \"lua_inline_cache\": \"" + esc(LuaInlineCache.report()) + "\",");
            w.println("  \"zombie_impostors\": \"" + esc(LaunchOptimization.ZOMBIE_IMPOSTORS.enabled() ? ZombieImpostor.report() : "off") + "\",");
            w.println("  \"zombie_frame_palettes\": \"" + esc(LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()
                ? ZombieFramePalette.report() : "off") + "\",");
            w.println("  \"zombie_baked_poses\": \"" + esc(ZombieBakedPose.enabled() ? ZombieBakedPose.report() : "off") + "\",");
            w.println("  \"zombie_bone_updates_held\": " + ZombieAnimationLod.heldUpdates() + ",");
            w.println("  \"translucent_draws_by_reason\": " + TranslucentStats.reasonsJson() + ",");
            w.println("  \"translucent_draws_by_sprite\": " + TranslucentStats.spritesJson() + ",");
            w.println("  \"script_lookup_fills\": " + ScriptLookupCache.fills.sum() + ",");
            w.println("  \"foliage_far_classifications\": " + FoliageLod.objectsBaked.get() + ",");
            w.println("  \"translucent_sprites_baked\": " + FoliageLod.spritesBaked.get() + ",");
            w.println("  \"translucent_two_pass_bakes\": " + TranslucentBake.twoPassBakes.get() + ",");
            w.println("  \"translucent_kept_per_frame\": " + TranslucentBake.keptPerFrame.get() + ",");
            w.println("  \"flies_toggles_avoided\": " + FliesSoundFix.togglesAvoided.get() + ",");
            w.println("  \"chunk_grid_width\": " + zombie.iso.IsoChunkMap.chunkGridWidth + ",");
            w.println("  \"silent_zombie_audio_skips\": " + SilentZombieAudio.skipped.get() + ",");
            w.println("  \"crowd_edge_hits\": " + CrowdEdgeMemo.hits.get() + ",");
            w.println("  \"crowd_edge_misses\": " + CrowdEdgeMemo.misses.get() + ",");
            w.println("  \"zombie_arrivals_queued\": " + ZombieArrivalQueue.queued.get() + ",");
            w.println("  \"zombie_arrivals_immediate\": " + ZombieArrivalQueue.immediate.get() + ",");
            w.println("  \"travel_stats_folded\": " + ZombieTravelTally.folded.get() + ",");
            w.println("  \"far_thump_probes_skipped\": " + FarThumpCadence.skipped.get() + ",");
            w.println("  \"noise_sweeps_skipped\": " + NoiseListSweep.framesSkipped.get() + ",");
            w.println("  \"timed_handlers_deferred\": " + LuaEventPatches.timedDeferred + ",");
            w.println("  \"timed_handlers_run\": " + LuaEventPatches.timedRun + ",");
            w.println("  \"timed_queue_max\": " + LuaEventPatches.timedMaxQueue + ",");
            w.println("  \"timed_queue_flushes\": " + LuaEventPatches.timedFlushes + ",");
            w.println("  \"room_id_checks_skipped\": " + RoomIdCheckSkip.skipped.get() + ",");
            w.println("  \"bone_name_throws_avoided\": " + ModelLoadFixes.boneThrowsAvoided.get() + ",");
            w.println("  \"texture_path_failures_repeated\": " + ModelLoadFixes.textureFailuresRepeated.get() + ",");
            w.println("  \"lua_cache_hits\": " + LuaCompileCache.hits.get() + ",");
            w.println("  \"lua_cache_misses\": " + LuaCompileCache.misses.get() + ",");
            w.println("  \"lua_cache_hit_ms\": " + LuaCompileCache.hitNanos.get() / 1_000_000 + ",");
            w.println("  \"lua_compile_ms\": " + LuaCompileCache.compileNanos.get() / 1_000_000 + ",");
            w.println("  \"comment_chars_stripped\": " + ScriptCommentStrip.charsStripped.get() + ",");
            w.println("  \"duplicate_vehicle_zones_removed\": " + MapLoadFixes.duplicateZonesRemoved.get() + ",");
            w.println("  \"zombie_intensity_lookups_saved\": " + MapLoadFixes.intensityLookupsSaved.get() + ",");
            w.println("  \"chunk_textures_kept\": " + ChunkTextureKeep.kept.get() + ",");
            w.println("  \"chunk_textures_reused\": " + ChunkTextureKeep.reused.get() + ",");
            w.println("  \"chunk_textures_redrawn\": " + ChunkTextureKeep.redrawn.get() + ",");
            w.println("  \"chunk_textures_evicted\": " + ChunkTextureKeep.evicted.get() + ",");
            w.println("  \"cutaway_rebakes_kept\": " + CutawayRebakeFilter.rebakesKept.get() + ",");
            w.println("  \"cutaway_rebakes_skipped\": " + CutawayRebakeFilter.rebakesSkipped.get() + ",");
            w.println("  \"occlusion_rebuilds\": " + OcclusionReuse.rebuilds.get() + ",");
            w.println("  \"occlusion_rebuilds_skipped\": " + OcclusionReuse.rebuildsSkipped.get() + ",");
            w.println("  \"puddle_squares_drawn\": " + PuddleFrameCache.squaresDrawn.get() + ",");
            w.println("  \"puddle_worker_frames\": " + PuddleFrameCache.workerFrames.get() + ",");
            w.println("  \"puddle_levels_rebuilt\": " + PuddleFrameCache.levelsRebuilt.get() + ",");
            w.println("  \"puddle_light_refreshes\": " + PuddleFrameCache.lightRefreshes.get() + ",");
            w.println("  \"puddle_depth_refreshes\": " + PuddleFrameCache.depthRefreshes.get() + ",");
            w.println("  \"puddle_redraw_levels\": " + PuddleRedraw.levelsRedrawn.get() + ",");
            w.println("  \"puddle_redraw_skipped\": " + PuddleRedraw.levelsSkipped.get() + ",");
            w.println("  \"puddle_redraw_paced\": " + PuddleRedraw.levelsPaced.get() + ",");
            w.println("  \"screenshot_dir\": \"" + esc(ZomboidFileSystem.instance.getScreenshotDir()) + "\",");
            w.println("  \"notes\": [" + ns + "],");
            w.println("  \"zooms\": [");
            w.println(zoomJson);
            w.println("  ]");
            w.println("}");
        } catch (Throwable t) {
            PZOLogger.warn("[BenchmarkHarness] Could not write results: " + t);
        }
        dumpFlightRecordings();
        PZOLogger.success("[BenchmarkHarness] Benchmark finished (ok=" + ok + "), quitting to desktop");
        // The save is a disposable bench copy, so a normal quit is fine; escalate if it does not happen
        try {
            Core.getInstance().quitToDesktop();
        } catch (Throwable ignored) {}
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(30_000L);
                PZOLogger.warn("[BenchmarkHarness] Still running 30s after quit request; halting");
                Runtime.getRuntime().halt(0);
            } catch (InterruptedException ignored) {}
        }, "PZO-BenchQuit");
        t.setDaemon(true);
        t.start();
    }
}
