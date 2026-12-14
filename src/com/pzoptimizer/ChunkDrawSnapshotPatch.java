package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;

final class ChunkDrawSnapshotPatch {
    static final boolean CHECK = Boolean.getBoolean("pzo.worldDrawCheck");
    private static final String SELF = "com/pzoptimizer/ChunkDrawSnapshot";
    private static final String CHUNK = "zombie/iso/fboRenderChunk/FBORenderChunk";
    private ChunkDrawSnapshotPatch() {}

    static boolean patch(ClassNode node) {
        var endFrame = AsmSupport.findMethod(node, "endFrame", "()V");
        if (endFrame == null || AsmSupport.redirectCalls(endFrame, CHUNK, "renderInWorldMainThread", "()V",
                SELF, "draw", "(L" + CHUNK + ";)V") != 2) return false;
        for (var instruction : endFrame.instructions.toArray()) {
            if (instruction.getOpcode() == Opcodes.RETURN) endFrame.instructions.insertBefore(instruction, call("finish"));
        }
        AsmSupport.prependCall(endFrame, SELF, "begin", "(L" + node.name + ";)V");
        return true;
    }

    private static MethodInsnNode call(String name) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, name, "()V", false);
    }
}
