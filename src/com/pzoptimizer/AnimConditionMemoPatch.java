package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No game types here: this runs inside the transformer (see AnimConditionMemo for what the patch is for)
final class AnimConditionMemoPatch {
    private AnimConditionMemoPatch() {}

    private static final String PKG = "zombie/core/skinnedmodel/advancedanimation/";
    private static final String SOURCE = "L" + PKG + "IAnimationVariableSource;";

    /**
     * AnimState.getAnimNodes(source, nodes) starts with AnimConditionMemo.select and returns its list unless that's null.
     * Adds no members, so it also works as a retransform.
     */
    static boolean patchAnimState(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getAnimNodes", "(" + SOURCE + "Ljava/util/List;)Ljava/util/List;");
        if (m == null) return false;
        // The stock loop has the one condition check; anything else is a version I don't know
        int sites = 0;
        for (AbstractInsnNode insn : m.instructions) {
            if (insn instanceof MethodInsnNode mi && (PKG + "AnimNode").equals(mi.owner) && "checkConditions".equals(mi.name)) sites++;
        }
        if (sites != 1) return false;
        int result = m.maxLocals++;
        LabelNode stock = new LabelNode();
        InsnList head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new VarInsnNode(Opcodes.ALOAD, 1));
        head.add(new VarInsnNode(Opcodes.ALOAD, 2));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimConditionMemo", "select",
            "(L" + PKG + "AnimState;" + SOURCE + "Ljava/util/List;)Ljava/util/List;", false));
        head.add(new VarInsnNode(Opcodes.ASTORE, result));
        head.add(new VarInsnNode(Opcodes.ALOAD, result));
        head.add(new JumpInsnNode(Opcodes.IFNULL, stock));
        head.add(new VarInsnNode(Opcodes.ALOAD, result));
        head.add(new InsnNode(Opcodes.ARETURN));
        head.add(stock);
        m.instructions.insert(head);
        return true;
    }
}
