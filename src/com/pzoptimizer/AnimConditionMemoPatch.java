package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No game types here: this runs inside the transformer (see AnimConditionMemo for what the patch is for)
final class AnimConditionMemoPatch {
    private AnimConditionMemoPatch() {}

    private static final String PKG = "zombie/core/skinnedmodel/advancedanimation/";
    private static final String SOURCE = "L" + PKG + "IAnimationVariableSource;";

    /**
     * AnimState.getAnimNodes(source, nodes): AnimConditionMemo.begin(source) first, and each
     * node.checkConditions(source) becomes AnimConditionMemo.check(node, source). Adds no members, so it also works
     * as a retransform.
     */
    static boolean patchAnimState(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getAnimNodes", "(" + SOURCE + "Ljava/util/List;)Ljava/util/List;");
        if (m == null) return false;
        int sites = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && (PKG + "AnimNode").equals(mi.owner) && "checkConditions".equals(mi.name)
                    && ("(" + SOURCE + ")Z").equals(mi.desc)) {
                MethodInsnNode repl = new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimConditionMemo", "check",
                    "(L" + PKG + "AnimNode;" + SOURCE + ")Z", false);
                m.instructions.set(mi, repl);
                insn = repl;
                sites++;
            }
        }
        // The stock method has the one call; anything else is a version I don't know
        if (sites != 1) return false;
        InsnList begin = new InsnList();
        begin.add(new VarInsnNode(Opcodes.ALOAD, 1));
        begin.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimConditionMemo", "begin", "(" + SOURCE + ")V", false));
        m.instructions.insert(begin);
        return true;
    }
}
