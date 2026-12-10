package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of ZoomEase, free of game types. */
final class ZoomEasePatch {
    private ZoomEasePatch() {}

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "update", "()V");
        if (m == null) return false;
        MethodInsnNode centre = null;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof MethodInsnNode call && call.name.equals("setCameraToCentre") && call.desc.equals("()V")
                    && call.owner.equals("zombie/core/textures/MultiTextureFBO2")) {
                if (centre != null) return false;
                centre = call;
            }
        }
        if (centre == null || centre.getPrevious() == null || centre.getPrevious().getOpcode() != Opcodes.ALOAD) return false;
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ZoomEase", "after", "(Lzombie/core/textures/MultiTextureFBO2;)V", false));
        m.instructions.insertBefore(centre.getPrevious(), hook);
        return true;
    }
}
