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

/**
 * LuaManager$GlobalObject.getFileWriter (and 42.22's getModFileWriter): asks DiskIOPacer first and returns its writer
 * to nowhere when it has one. Kept apart from DiskIOPacer so the transform touches no game class.
 */
final class DiskIOPacerPatch {

    private static final String PACER = "com/pzoptimizer/DiskIOPacer";
    private static final String WRITER = "Lzombie/Lua/LuaManager$GlobalObject$LuaFileWriter;";

    private DiskIOPacerPatch() {}

    static boolean patchFileWriters(ClassNode node) {
        int n = 0;
        for (MethodNode m : node.methods) {
            if ((m.access & Opcodes.ACC_STATIC) == 0) continue;
            InsnList pre = new InsnList();
            if ("getFileWriter".equals(m.name) && ("(Ljava/lang/String;ZZ)" + WRITER).equals(m.desc)) {
                pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
                pre.add(new VarInsnNode(Opcodes.ILOAD, 2));
                pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PACER, "throttled", "(Ljava/lang/String;Z)" + WRITER, false));
            } else if ("getModFileWriter".equals(m.name) && ("(Ljava/lang/String;Ljava/lang/String;ZZ)" + WRITER).equals(m.desc)) {
                pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
                pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
                pre.add(new VarInsnNode(Opcodes.ILOAD, 3));
                pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PACER, "throttledMod",
                    "(Ljava/lang/String;Ljava/lang/String;Z)" + WRITER, false));
            } else {
                continue;
            }
            LabelNode open = new LabelNode();
            pre.add(new InsnNode(Opcodes.DUP));
            pre.add(new JumpInsnNode(Opcodes.IFNULL, open));
            pre.add(new InsnNode(Opcodes.ARETURN));
            pre.add(open);
            pre.add(new InsnNode(Opcodes.POP));
            m.instructions.insert(pre);
            n++;
        }
        return n > 0;
    }
}
