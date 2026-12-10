package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of ZombieImpostor, free of game types. */
final class ZombieImpostorPatch {
    private ZombieImpostorPatch() {}

    /** IsoGameCharacter.render: legsSprite.renderActiveModel() -> ZombieImpostor.renderModel(legs, this, x, y, z). */
    static boolean patchCharacter(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "render",
            "(FFFLzombie/core/textures/ColorInfo;ZZLzombie/core/opengl/Shader;)V");
        if (m == null) return false;
        MethodInsnNode call = null;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKEVIRTUAL && c.name.equals("renderActiveModel")
                    && c.desc.equals("()V") && c.owner.equals("zombie/iso/sprite/IsoSprite")) {
                if (call != null) return false;
                call = c;
            }
        }
        if (call == null) return false;
        InsnList args = new InsnList();
        args.add(new VarInsnNode(Opcodes.ALOAD, 0));
        args.add(new VarInsnNode(Opcodes.FLOAD, 1));
        args.add(new VarInsnNode(Opcodes.FLOAD, 2));
        args.add(new VarInsnNode(Opcodes.FLOAD, 3));
        m.instructions.insertBefore(call, args);
        m.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ZombieImpostor", "renderModel",
            "(Lzombie/iso/sprite/IsoSprite;Lzombie/characters/IsoGameCharacter;FFF)V", false));
        return true;
    }
}
