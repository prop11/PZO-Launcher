package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

final class FootstepPatch {
    private static final String GUARD = "com/pzoptimizer/alife/NativeFootsteps";
    private static final String ZOMBIE = "Lzombie/characters/IsoZombie;";

    private FootstepPatch() {}

    static boolean patch(ClassNode node) {
        MethodNode play = AsmSupport.findMethod(node, m -> m.name.equals("playSound") && m.desc.equals("(" + ZOMBIE + ")V")
            && (m.access & Opcodes.ACC_STATIC) == 0);
        if (play == null) return false;
        for (var insn : play.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(GUARD)) return false;
        }

        LabelNode original = new LabelNode();
        InsnList entry = new InsnList();
        entry.add(new VarInsnNode(Opcodes.ALOAD, 1));
        entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GUARD, "overlaps", "(" + ZOMBIE + ")Z", false));
        entry.add(new JumpInsnNode(Opcodes.IFEQ, original));
        entry.add(new InsnNode(Opcodes.RETURN));
        entry.add(original);
        play.instructions.insert(entry);
        return true;
    }
}
