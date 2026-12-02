package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

// No game or Kahlua types here: this runs while zombie/Lua/Event itself is being defined
final class EventPatch {
    private static final String GATE = "com/pzoptimizer/alife/ALifeGate";
    private static final String CALL =
        "(Lse/krka/kahlua/integration/LuaCaller;Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)V";

    private EventPatch() {}

    static boolean patch(ClassNode node) {
        MethodNode trigger = AsmSupport.findMethod(node, m -> m.name.equals("trigger") && m.desc.endsWith("[Ljava/lang/Object;)Z"));
        if (trigger == null) return false;
        int n = 0;
        for (AbstractInsnNode insn = trigger.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                    && "com/pzoptimizer/LuaEventPatches".equals(mi.owner) && "call".equals(mi.name) && CALL.equals(mi.desc)) {
                MethodInsnNode c = new MethodInsnNode(Opcodes.INVOKESTATIC, GATE, "callPzo", CALL, false);
                trigger.instructions.set(mi, c);
                insn = c;
                n++;
            }
        }
        if (n == 0) {
            n = AsmSupport.redirectCalls(trigger, "se/krka/kahlua/integration/LuaCaller", "protectedCallVoid",
                "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)V", GATE, "callStock", CALL);
        }
        return n > 0;
    }
}
