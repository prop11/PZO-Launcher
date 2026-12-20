package com.pzoptimizer;

import java.util.List;

/** A new player's launch, with and without a crash in the session before it. args: case, first or again */
public final class AhriCrashCheck {

    private static final List<LaunchOptimization> DRAWING = List.of(LaunchOptimization.SPRITE_OPENGL_BACKEND,
        LaunchOptimization.CHUNK_OPENGL_BACKEND, LaunchOptimization.AHRI_VBO_SUBMISSION, LaunchOptimization.AHRI_SPRITE_PACKING,
        LaunchOptimization.AHRI_SHADER_UNIFORMS, LaunchOptimization.AHRI_OPAQUE_MODELS, LaunchOptimization.AHRI_TREE_BATCHING);

    public static void main(String[] args) {
        boolean again = args[1].equals("again");
        // The first run ends by switching the card off and on, so the second one draws again
        boolean held = args[0].startsWith("held") && !again;
        check(LaunchOptimization.AHRI_RENDERER.enabled() && AhriGame.on(), "Ahri is on by default");
        check(LaunchOptimization.DRAW_PLAN.enabled() && LaunchOptimization.FIXED_SIMULATION.enabled(), "Ahri Game stays on");
        for (LaunchOptimization o : DRAWING) check(o.enabled() != held, o + " held=" + held);
        check(AhriCrashGuard.isHeld() == held && AhriCrashGuard.isDrawing() != held, "guard state");
        if (held) check("held".equals(ModApi.dispatch("ahri", null, null, null)), "state for the card");
        check(!AhriFramePresentation.requested(), "the frame generation probe needs its launch flag");

        CrashFlag.begin();
        if (held) {
            check(UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion()), "the hold is saved");
            LaunchOptimization.save("JVM_AhriRenderer", true);
            check(!PZOConfig.getAhriHeldVersion().isEmpty(), "the settings sent at every start don't lift the hold");
            LaunchOptimization.save("JVM_AhriRenderer", false);
            LaunchOptimization.save("JVM_AhriRenderer", true);
            check(PZOConfig.getAhriHeldVersion().isEmpty(), "switching the card off and on lifts it");
        }
        System.out.println("PASS ahricrash: " + args[0] + " " + args[1]);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
