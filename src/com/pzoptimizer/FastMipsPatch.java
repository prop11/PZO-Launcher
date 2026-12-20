package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of FastMips, free of game types: each ImageData method asks FastMips first. */
final class FastMipsPatch {
    private static final String IMAGE = "zombie/core/textures/ImageData", LEVEL = "Lzombie/core/textures/MipMapLevel;";

    private FastMipsPatch() {}

    static boolean patch(ClassNode node) {
        MethodNode max = AsmSupport.findMethod(node, "scaleMipLevelMaxAlpha", "(" + LEVEL + LEVEL + "I)V");
        MethodNode average = AsmSupport.findMethod(node, "scaleMipLevelAverage", "(" + LEVEL + LEVEL + "I)V");
        MethodNode multiply = AsmSupport.findMethod(node, "performPreMultipliedAlpha", "(" + LEVEL + ")V");
        if (max == null || average == null || multiply == null) return false;
        ask(max, 2, true, "maxAlpha", "(" + LEVEL + LEVEL + "Z)Z");
        ask(average, 2, false, "average", "(" + LEVEL + LEVEL + ")Z");
        ask(multiply, 1, false, "multiplyAlpha", "(" + LEVEL + ")Z");
        return true;
    }

    private static void ask(MethodNode m, int levels, boolean keepTransparent, String name, String desc) {
        InsnList in = new InsnList();
        LabelNode stock = new LabelNode();
        for (int i = 1; i <= levels; i++) in.add(new VarInsnNode(Opcodes.ALOAD, i));
        if (keepTransparent) {
            in.add(new VarInsnNode(Opcodes.ALOAD, 0));
            in.add(new FieldInsnNode(Opcodes.GETFIELD, IMAGE, "preserveTransparentColor", "Z"));
        }
        in.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FastMips", name, desc, false));
        in.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        in.add(new InsnNode(Opcodes.RETURN));
        in.add(stock);
        m.instructions.insert(in);
    }
}
