package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/** Bytecode side of RelativePathFast, kept apart so no game class loads while ZomboidFileSystem is being defined. */
final class RelativePathFastPatch {
    private RelativePathFastPatch() {}

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getRelativeFile", "(Ljava/lang/String;)Ljava/lang/String;");
        if (m == null) return false;
        int r = m.maxLocals;
        m.maxLocals = r + 1;
        LabelNode stock = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/RelativePathFast", "relative",
            "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", false));
        pre.add(new VarInsnNode(Opcodes.ASTORE, r));
        pre.add(new VarInsnNode(Opcodes.ALOAD, r));
        pre.add(new JumpInsnNode(Opcodes.IFNULL, stock));
        pre.add(new VarInsnNode(Opcodes.ALOAD, r));
        pre.add(new InsnNode(Opcodes.ARETURN));
        pre.add(stock);
        m.instructions.insert(pre);
        return true;
    }
}
