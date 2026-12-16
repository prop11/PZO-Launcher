package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No game or Kahlua types here: this runs while zombie/Lua/Event itself is being defined
final class EventPatch {
    private static final String GATE = "com/pzoptimizer/alife/ALifeGate";
    private static final String CALLER = "se/krka/kahlua/integration/LuaCaller";
    private static final String STOCK_CALL =
        "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)V";
    private static final String GATE_CALL = "(L" + CALLER + ";" + STOCK_CALL.substring(1);
    private static final String PZO_CALL = GATE_CALL.substring(0, GATE_CALL.length() - 2) + "Ljava/lang/String;)V";

    private EventPatch() {}

    static boolean patch(ClassNode node) {
        MethodNode trigger = AsmSupport.findMethod(node, m -> m.name.equals("trigger")
            && m.desc.equals("(Lse/krka/kahlua/vm/KahluaTable;L" + CALLER + ";[Ljava/lang/Object;)Z"));
        if (trigger == null || node.fields.stream().noneMatch(f -> f.name.equals("name")
                && f.desc.equals("Ljava/lang/String;") && (f.access & Opcodes.ACC_STATIC) == 0)) return false;

        AbstractInsnNode[] instructions = trigger.instructions.toArray();
        for (AbstractInsnNode insn : instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(GATE) && call.name.equals("handlesEvent")) {
                return false;
            }
        }

        int enabled = trigger.maxLocals;
        boolean patched = false;
        for (AbstractInsnNode insn : instructions) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            boolean pzo = call.getOpcode() == Opcodes.INVOKESTATIC
                && call.owner.equals("com/pzoptimizer/LuaEventPatches") && call.name.equals("call")
                && call.desc.equals(PZO_CALL);
            boolean stock = call.getOpcode() == Opcodes.INVOKEVIRTUAL && call.owner.equals(CALLER)
                && call.name.equals("protectedCallVoid") && call.desc.equals(STOCK_CALL);
            if (!pzo && !stock) continue;

            // Both branches consume the same arguments already on the stack.
            LabelNode original = new LabelNode(), done = new LabelNode();
            InsnList branch = new InsnList();
            branch.add(new VarInsnNode(Opcodes.ILOAD, enabled));
            branch.add(new JumpInsnNode(Opcodes.IFEQ, original));
            branch.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GATE, pzo ? "callPzo" : "callStock",
                pzo ? PZO_CALL : GATE_CALL, false));
            branch.add(new JumpInsnNode(Opcodes.GOTO, done));
            branch.add(original);
            trigger.instructions.insertBefore(call, branch);
            trigger.instructions.insert(call, done);
            patched = true;
        }
        if (!patched) return false;

        InsnList entry = new InsnList();
        entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
        entry.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "name", "Ljava/lang/String;"));
        entry.add(new MethodInsnNode(Opcodes.INVOKESTATIC, GATE, "handlesEvent", "(Ljava/lang/String;)Z", false));
        entry.add(new VarInsnNode(Opcodes.ISTORE, enabled));
        trigger.instructions.insert(entry);
        trigger.maxLocals++;
        return true;
    }
}
