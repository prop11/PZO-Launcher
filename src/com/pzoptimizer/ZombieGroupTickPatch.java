package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of ZombieGroupTick, kept free of game types so loading it inside the transform loads none. */
final class ZombieGroupTickPatch {
    private static final String OWNER = "zombie/ai/ZombieGroupManager";
    private static final String HELPER = "com/pzoptimizer/ZombieGroupTick";

    private ZombieGroupTickPatch() {}

    static boolean patchManager(ClassNode node) {
        MethodNode pre = AsmSupport.findMethod(node, "preupdate", "()V");
        MethodNode update = AsmSupport.findMethod(node, "update", "(Lzombie/characters/IsoZombie;)V");
        if (pre == null || update == null) return false;
        AbstractInsnNode wrap = null;
        for (AbstractInsnNode insn : pre.instructions.toArray()) {
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && isTick(f)
                    && f.getPrevious() != null && f.getPrevious().getOpcode() == Opcodes.FCONST_0) {
                if (wrap != null) return false;
                wrap = insn;
            }
        }
        FieldInsnNode read = null;
        for (AbstractInsnNode insn : update.instructions.toArray()) {
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && isTick(f)) {
                if (read != null) return false;
                read = f;
            }
        }
        if (wrap == null || read == null) return false;
        pre.instructions.insert(wrap, new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "ticked", "()V", false));
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 1));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "tickCount", "(FLzombie/characters/IsoZombie;)F", false));
        update.instructions.insert(read, hook);
        return true;
    }

    private static boolean isTick(FieldInsnNode f) {
        return OWNER.equals(f.owner) && "tickCount".equals(f.name) && "F".equals(f.desc);
    }
}
