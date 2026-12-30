package com.pzoptimizer;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class DiagnoserCheck {
    private static final String PROFILER_ERROR = """
        ERROR: General      f:39592 st:98,738,039> FastJavaCalls.run> Exception thrown
        \tjava.lang.IllegalArgumentException: No enum constant zombie.characters.Capability.Admin at Enum.valueOf(null:-1). Message: access=Admin
        \tStack trace:
        \t\tzombie.Lua.LuaManager$GlobalObject.haveAccess(LuaManager.java:4058)
        \t\tcom.pzoptimizer.FastJavaCalls.run(FastJavaCalls.java:147)
        \t\tcom.pzoptimizer.FastJavaCalls.single(FastJavaCalls.java:106)
        \t\tse.krka.kahlua.integration.expose.LuaJavaInvoker.call(LuaJavaInvoker.java)
        \t\tLua((MOD:Project Zomboid Optimiser)).IsAdmin(MPOptim_Utils.lua:146)
        """;

    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        Path console = work.resolve("console.txt");
        Path engine = work.resolve("pzo_engine.log");
        Path crash = work.resolve("hs_err_pid200.log");
        Files.writeString(engine, "[PZO Rewrites] se.krka.kahlua.integration.expose.LuaJavaInvoker: call\n");
        Files.writeString(console, PROFILER_ERROR.repeat(30) + "LOG  : General> Client kept running\n");
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "");

        String stockTrace = PROFILER_ERROR
            .replace("FastJavaCalls.run> Exception thrown", "Lua((MOD:Project Zomboid Optimiser)).IsAdmin> Exception thrown")
            .replaceAll("(?m)^.*com\\.pzoptimizer\\.FastJavaCalls.*\n", "");
        Files.writeString(console, stockTrace);
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "");

        Files.writeString(console, PROFILER_ERROR + """
            ERROR: General> Something else> Exception thrown
            \tjava.lang.IllegalStateException: unrelated failure
            \tStack trace:
            \t\tcom.pzoptimizer.FastJavaCalls.run(FastJavaCalls.java:147)
            """);
        check(console, engine, List.of(), Diagnoser.Verdict.PZO, "pzo_frame_exception");

        Files.writeString(console, PROFILER_ERROR.replace("Project Zomboid Optimiser", "Other Mod"));
        check(console, engine, List.of(), Diagnoser.Verdict.PZO, "pzo_frame_exception");

        Files.writeString(console, PROFILER_ERROR);
        Files.writeString(crash, """
            # EXCEPTION_ACCESS_VIOLATION
            J 42 c2 com.pzoptimizer.FastJavaCalls.run()I
            """);
        check(console, engine, List.of(crash.toFile()), Diagnoser.Verdict.PZO, "pzo_frame_jvm_crash");

        // GitHub issue #104: an animal's fall, with only PZO's update wrapper on the stack
        String fixedStep = """
            \t\tzombie.gameStates.GameStateMachine.update(GameStateMachine.java:65)
            \t\tcom.pzoptimizer.FixedSimulation.updateState(FixedSimulation.java:198)
            \t\tzombie.GameWindow.logic(GameWindow.java:384)
            """;
        Files.writeString(console, """
            ERROR: General      f:465> IngameState.updateInternal> Exception thrown
            \tjava.lang.NullPointerException: Cannot invoke "zombie.core.skinnedmodel.visual.HumanVisual.setHole(zombie.characterTextures.BloodBodyPartType)" because "humanVisual" is null at BloodClothingType.addHole(BloodClothingType.java:205).
            \tStack trace:
            \t\tzombie.characters.IsoGameCharacter.fallenOnKnees(IsoGameCharacter.java:14936)
            """ + fixedStep);
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "game_animal_fall");

        Files.writeString(console, """
            ERROR: General      f:465> IngameState.updateInternal> Exception thrown
            \tjava.lang.IllegalStateException: some other game error
            \tStack trace:
            """ + fixedStep);
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "");

        // A room without a building: PZO's chunk hand-over only calls through
        String room = """
            ERROR: General      f:864> IngameState.updateInternal> Exception thrown
            \tjava.lang.NullPointerException: Cannot read field "def" because "building" is null at RandomizedBuildingBase.ChunkLoaded(RandomizedBuildingBase.java:173).
            \tStack trace:
            \t\tzombie.iso.IsoChunk.doLoadGridsquare(IsoChunk.java:4048)
            \t\tcom.pzoptimizer.GameThreadPatches.measuredChunkHandoff(GameThreadPatches.java:482)
            """ + fixedStep;
        Files.writeString(console, room);
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "game_room_without_building");
        Files.writeString(console, room.replace("measuredChunkHandoff(", "recordHandoff("));
        check(console, engine, List.of(), Diagnoser.Verdict.PZO, "pzo_frame_exception");

        // a real error inside the fixed step is still PZO's
        Files.writeString(console, fixedStep.replace("FixedSimulation.updateState(", "FixedSimulation.capture("));
        check(console, engine, List.of(), Diagnoser.Verdict.PZO, "pzo_frame_exception");

        // every error on the game thread goes through frameStep and logic, so those two say nothing about PZO (#108)
        Files.writeString(engine, "[PZO Rewrites] zombie.GameWindow: frameStep, logic, onRender, renderInternal, save\n");
        String uiError = """
            ERROR: General      f:0> GameWindow.frameStep> Exception thrown
            \tjava.lang.NullPointerException: "zombie.iso.IsoWorld.instance.currentCell" is null
            \tStack trace:
            \t\tzombie.ui.UIManager.update(UIManager.java:680)
            \t\tzombie.GameWindow.logic(GameWindow.java:341)
            \t\tzombie.GameWindow.frameStep(GameWindow.java:754)
            """;
        Files.writeString(console, uiError);
        check(console, engine, List.of(), Diagnoser.Verdict.UNKNOWN, "");
        Files.writeString(console, uiError.replace("zombie.ui.UIManager.update(", "zombie.GameWindow.save("));
        check(console, engine, List.of(), Diagnoser.Verdict.PZO_POSSIBLE, "rewritten_game_method");

        // a 2 GB card: the driver's warning, then a crash outside every DLL
        Files.writeString(console, "LOG  : General> fine\n");
        Files.writeString(engine, "");
        String warning = "Graphics memory warning 2026-12-21 02:42:16: NVIDIA OpenGL Driver event 2: high GPU memory usage";
        String died = "Windows crash record 2026-12-21 02:42:31: ProjectZomboid64.exe (pid 1) crashed in unknown 0.0.0.0, exception 0xc0000005";
        Diagnoser.Result low = Diagnoser.diagnose(console.toFile(), engine.toFile(), List.of(), List.of(died, warning));
        if (!low.ruleId.equals("low_video_memory")) throw new AssertionError(low.ruleId);
        Diagnoser.Result ahri = Diagnoser.diagnose(console.toFile(), engine.toFile(), List.of(),
            List.of(died, warning, AhriCrashGuard.NULL_CALL_NOTE));
        if (!ahri.ruleId.equals("ahri_null_call_crash") || !ahri.advice.contains("Threaded optimization to Off"))
            throw new AssertionError(ahri.ruleId + ": " + ahri.advice);

        if (args.length == 3) {
            check(Path.of(args[1]), Path.of(args[2]), List.of(), Diagnoser.Verdict.UNKNOWN, "");
        }
        System.out.println("Crash diagnosis checks passed");
    }

    private static void check(Path console, Path engine, List<File> crashes, Diagnoser.Verdict verdict, String rule) {
        Diagnoser.Result result = Diagnoser.diagnose(console.toFile(), engine.toFile(), crashes);
        if (result.verdict != verdict || !result.ruleId.equals(rule) || (rule.isEmpty() && !result.alsoSeen.isEmpty())) {
            throw new AssertionError("Expected " + verdict + " (" + rule + "), got "
                + result.headline() + " (" + result.ruleId + "), also seen: " + result.alsoSeen);
        }
    }
}
