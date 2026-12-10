package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of LightInfoGate, free of game types. */
final class LightInfoGatePatch {
    private LightInfoGatePatch() {}

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "prepareChunkForUpdating", "(ILzombie/iso/IsoChunk;I)V");
        if (m == null) return false;
        int n = 0;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL && call.owner.equals("zombie/iso/IsoGridSquare")
                    && call.name.equals("cacheLightInfo") && call.desc.equals("()V")) {
                m.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LightInfoGate", "cache",
                    "(Lzombie/iso/IsoGridSquare;)V", false));
                n++;
            }
        }
        return n == 1;
    }
}
