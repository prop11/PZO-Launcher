package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;

final class BodyAtlasPrewarmPatch {
    private BodyAtlasPrewarmPatch() {}

    static boolean patchWindow(ClassNode node) {
        var frame = AsmSupport.findMethod(node, "frameStep", "()V");
        if (frame == null) return false;

        MethodInsnNode frameReady = null;
        for (var instruction : frame.instructions) {
            if (instruction instanceof MethodInsnNode call && call.desc.equals("()V")) {
                if (call.owner.equals("com/pzoptimizer/EngineThreadGovernor") && call.name.equals("prewarmBodyAtlas")) {
                    return false;
                }
                if (call.owner.equals("zombie/core/Core") && call.name.equals("DoFrameReady")) {
                    if (frameReady != null) return false;
                    frameReady = call;
                }
            }
        }
        if (frameReady == null) return false;

        // Frame rendering has finished and the stock PerformanceProfileFrameProbe is still open.
        frame.instructions.insert(frameReady, new MethodInsnNode(Opcodes.INVOKESTATIC,
            "com/pzoptimizer/EngineThreadGovernor", "prewarmBodyAtlas", "()V", false));
        return true;
    }
}
