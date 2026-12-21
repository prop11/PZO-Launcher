package com.pzoptimizer;

import java.util.List;

/** A new player's launch, with and without a crash in the session before it. args: case, first or again */
public final class AhriCrashCheck {

    private static final List<LaunchOptimization> DRAWING = List.of(LaunchOptimization.SPRITE_OPENGL_BACKEND,
        LaunchOptimization.CHUNK_OPENGL_BACKEND, LaunchOptimization.AHRI_VBO_SUBMISSION, LaunchOptimization.AHRI_SPRITE_PACKING,
        LaunchOptimization.AHRI_SHADER_UNIFORMS, LaunchOptimization.AHRI_OPAQUE_MODELS, LaunchOptimization.AHRI_TREE_BATCHING);

    public static void main(String[] args) {
        boolean nullCall = args[0].contains("null");
        String record = WindowsCrashEvents.CRASH + "2026-12-21 18:53:05: ProjectZomboid64.exe (pid 999999999) crashed in unknown 0.0.0.0,"
            + " exception 0xc0000005 (access violation), offset 0x" + (nullCall ? "0" : "1f2a4b1c2d3") + ", module unknown";
        if (nullCall || args[0].equals("other-old-hold")) AhriCrashGuard.records = (since, pid) -> new java.util.ArrayList<>(List.of(record));
        boolean again = args[1].equals("again");
        boolean held = args[0].startsWith("held") && !again;
        boolean gameHeld = args[0].equals("held-game") && !again;
        check(LaunchOptimization.AHRI_RENDERER.enabled(), "Ahri card is on by default");
        check(AhriGame.on() != gameHeld, "Ahri Game recovery");
        check(LaunchOptimization.DRAW_PLAN.enabled() != gameHeld && LaunchOptimization.FIXED_SIMULATION.enabled() != gameHeld,
            "game work follows the recovery stage");
        for (LaunchOptimization o : DRAWING) check(o.enabled() != held, o + " held=" + held);
        check(AhriCrashGuard.isHeld() == held && AhriCrashGuard.isDrawing() != held, "guard state");
        check(AhriCrashGuard.isGameHeld() == gameHeld, "game hold state");
        if (held) check("held".equals(ModApi.dispatch("ahri", null, null, null)), "state for the card");
        check(!AhriFramePresentation.requested(), "the frame generation probe needs its launch flag");

        boolean sticky = held && nullCall;
        check(AhriCrashGuard.heldUntilSwitched() == sticky, "only a null call holds through updates");
        boolean suspect = sticky && args[1].equals("first") && !args[0].endsWith("old-hold");
        check((AhriCrashGuard.crashNote() != null) == suspect, "Ahri named for the crash");
        if (suspect) checkWindow();
        if (args[0].equals("other-old-hold")) check(PZOConfig.getAhriHeldVersion().isEmpty(), "another crash's old hold is dropped");

        CrashFlag.begin();
        if (held) {
            check((sticky ? AhriCrashGuard.UNTIL_SWITCHED : UpdateChecker.CURRENT_VERSION).equals(PZOConfig.getAhriHeldVersion()), "the hold is saved");
            check(UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriGameHeldVersion()) == gameHeld, "game hold saved");
            LaunchOptimization.save("JVM_AhriRenderer", true);
            check(!PZOConfig.getAhriHeldVersion().isEmpty(), "the settings sent at every start don't lift the hold");
            if (args[1].equals("held-again")) {
                LaunchOptimization.save("JVM_AhriRenderer", false);
                LaunchOptimization.save("JVM_AhriRenderer", true);
                check(PZOConfig.getAhriHeldVersion().isEmpty() && PZOConfig.getAhriGameHeldVersion().isEmpty(),
                    "switching the card off and on lifts both holds");
            }
        }
        if (args[0].equals("fresh") && !again) checkFreezeWatch();
        System.out.println("PASS ahricrash: " + args[0] + " " + args[1]);
    }

    private static void checkWindow() {
        var none = new java.io.File("missing");
        var result = Diagnoser.diagnose(none, none, List.of(), List.of(AhriCrashGuard.records.apply(0L, "").get(0),
            DriverEvents.MEMORY + "2026-12-21 18:52:37: NVIDIA OpenGL Driver event 2: high GPU memory usage", AhriCrashGuard.crashNote()));
        check(result.ruleId.equals("ahri_null_call_crash") && result.verdict == Diagnoser.Verdict.PZO_POSSIBLE, "diagnosis: " + result.headline());
        String body = CrashWindow.body(new CrashFlag.Status(), result);
        check(body.contains("Please report this") && body.contains("also after PZO updates") && !body.contains("setup problem"), body);
        System.out.println(body);
    }

    private static void checkFreezeWatch() {
        var progress = new FreezeWatch.Progress();
        long limit = FreezeWatch.STALL_NS;
        check(!progress.stalled(false, 1, 0), "no monitoring in the menu");
        check(!progress.stalled(false, 1, limit * 2), "slow loading is ignored");
        check(!progress.stalled(true, 1, limit * 3), "entering game starts timer");
        check(!progress.stalled(true, 1, limit * 4 - 1), "short freeze is ignored");
        check(progress.stalled(true, 1, limit * 4), "stalled frame is captured");
        check(!progress.stalled(true, 1, limit * 5), "no repeated capture of the same frame");
        check(!progress.stalled(true, 2, limit * 5), "progress rearms monitor");
        check(progress.stalled(true, 2, limit * 6), "later freeze is captured");
        check(!progress.stalled(false, 2, limit * 7), "leaving gameplay resets monitor");
        System.out.println("PASS freeze monitor: progress, threshold, recovery, menus and one capture per stall");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
