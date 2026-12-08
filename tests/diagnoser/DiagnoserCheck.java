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
