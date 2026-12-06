package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/**
 * With -debug, luaMainloop asks breakpointMap.containsKey(file) before every Lua instruction, which was 4.3% of the
 * game thread in a -debug profile. With no breakpoints set the answer is always no, so an empty map now jumps
 * straight to where a "no" would have gone. Same behaviour; normal (non -debug) games never reach this code.
 *
 * No game type is named here, so loading this class while KahluaThread is being defined is safe.
 */
public final class LuaBreakpointSkip {

    private LuaBreakpointSkip() {}

    private static AbstractInsnNode prevReal(AbstractInsnNode n) {
        do {
            n = n.getPrevious();
        } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode n) {
        do {
            n = n.getNext();
        } while (n != null && n.getOpcode() < 0);
        return n;
    }

    static boolean patchThread(ClassNode node) {
        if (!"se/krka/kahlua/vm/KahluaThread".equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "luaMainloop", "()V");
        if (m == null) return false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKEVIRTUAL || !"java/util/HashMap".equals(mi.owner)
                    || !"containsKey".equals(mi.name)) continue;
            // aload_0, getfield breakpointMap, aload callFrame, getfield closure, getfield prototype, getfield origin,
            // invokevirtual filename, containsKey, ifeq
            AbstractInsnNode start = mi;
            for (int i = 0; i < 6 && start != null; i++) start = prevReal(start);
            AbstractInsnNode field = prevReal(start);
            if (!(start instanceof FieldInsnNode f) || f.getOpcode() != Opcodes.GETFIELD || !"breakpointMap".equals(f.name)
                    || !(field instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD || v.var != 0) continue;
            if (!(nextReal(mi) instanceof JumpInsnNode no) || no.getOpcode() != Opcodes.IFEQ) return false;
            InsnList c = new InsnList();
            c.add(new VarInsnNode(Opcodes.ALOAD, 0));
            c.add(new FieldInsnNode(Opcodes.GETFIELD, f.owner, f.name, f.desc));
            c.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "isEmpty", "()Z", false));
            c.add(new JumpInsnNode(Opcodes.IFNE, no.label));
            m.instructions.insertBefore(field, c);
            return true;
        }
        return false;
    }
}
