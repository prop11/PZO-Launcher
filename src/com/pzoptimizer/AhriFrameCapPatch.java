package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.util.Set;

/**
 * Points the game loop, and the code that scales chances and timers by the FPS limit, at AhriFrameCap. The options
 * screen and the options file keep reading the player's own limit.
 */
final class AhriFrameCapPatch {
    private static final String SETTINGS = "zombie/core/PerformanceSettings", CAP = "com/pzoptimizer/AhriFrameCap";
    private static final String WINDOW = "zombie/GameWindow";
    static final Set<String> TARGETS = Set.of(WINDOW, "zombie/core/random/RandInterface", "zombie/GameTime",
        "zombie/characters/IsoZombie", "zombie/characters/IsoGameCharacter", "zombie/ai/states/ThumpState");

    private AhriFrameCapPatch() {}

    static boolean patch(ClassNode node) {
        boolean window = node.name.equals(WINDOW);
        int limits = 0, uncapped = 0;
        for (MethodNode method : node.methods) {
            if (window && !method.name.equals("mainThreadStep")) continue;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(SETTINGS)) continue;
                if (call.name.equals("getLockFPS") && call.desc.equals("()I")) {
                    method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, CAP, "lockFps", "()I", false));
                    limits++;
                } else if (window && call.name.equals("isFramerateUncapped") && call.desc.equals("()Z")) {
                    method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, CAP, "uncapped", "(L" + SETTINGS + ";)Z", false));
                    uncapped++;
                }
            }
        }
        return limits > 0 && (!window || uncapped == 1);
    }
}
