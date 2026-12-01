package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No Kahlua types here: it runs while KahluaTableImpl and KahluaThread are being defined
final class LuaLookupPatch {
    private LuaLookupPatch() {}

    /** KahluaTableImpl: a watched flag, and every write that could change a lookup bumps the epoch when it is set. */
    static boolean patchTable(ClassNode node) {
        String[][] writes = {
            {"rawset", "(Ljava/lang/Object;Ljava/lang/Object;)V"},
            {"setMetatable", "(Lse/krka/kahlua/vm/KahluaTable;)V"},
            {"wipe", "()V"},
            {"setRewriteTable", "(Ljava/lang/Object;)V"},
        };
        MethodNode[] found = new MethodNode[writes.length];
        for (int i = 0; i < writes.length; i++) {
            found[i] = AsmSupport.findMethod(node, writes[i][0], writes[i][1]);
            if (found[i] == null) return false;
        }
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_TRANSIENT, "pzoWatched", "Z", null, null));
        for (MethodNode m : found) {
            LabelNode skip = new LabelNode();
            InsnList pre = new InsnList();
            pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
            pre.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "pzoWatched", "Z"));
            pre.add(new JumpInsnNode(Opcodes.IFEQ, skip));
            pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaLookupEpoch", "bump", "()V", false));
            pre.add(skip);
            m.instructions.insert(pre);
        }
        return true;
    }

    /** KahluaThread.tableget: "r = LuaLookupCache.get(this, table, key); if (r != MISS) return r;" first. */
    static boolean patchThread(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "tableget", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        if (m == null) return false;
        int r = m.maxLocals;
        m.maxLocals = r + 1;
        LabelNode stock = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 2));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaLookupCache", "get",
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false));
        pre.add(new VarInsnNode(Opcodes.ASTORE, r));
        pre.add(new VarInsnNode(Opcodes.ALOAD, r));
        pre.add(new FieldInsnNode(Opcodes.GETSTATIC, "com/pzoptimizer/LuaLookupCache", "MISS", "Ljava/lang/Object;"));
        pre.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, stock));
        pre.add(new VarInsnNode(Opcodes.ALOAD, r));
        pre.add(new InsnNode(Opcodes.ARETURN));
        pre.add(stock);
        m.instructions.insert(pre);
        return true;
    }
}
