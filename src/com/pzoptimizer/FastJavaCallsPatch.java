package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No Kahlua types here: it runs while LuaJavaInvoker and MultiLuaJavaInvoker are being defined
final class FastJavaCallsPatch {
    private static final String CALL = "(Lse/krka/kahlua/vm/LuaCallFrame;I)I";

    private FastJavaCallsPatch() {}

    /** LuaJavaInvoker: a field for its generated caller and "if fast path took it, return" at the top of call. */
    static boolean patchInvoker(ClassNode node) {
        if (!hook(node, "single")) return false;
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_TRANSIENT, "pzoFast", "Ljava/lang/Object;", null, null));
        return true;
    }

    static boolean patchMulti(ClassNode node) {
        boolean fixed = fixDoublePut(node);
        boolean hooked = hook(node, "multi");
        if (fixed) PZOLogger.info("[FastJavaCalls] MultiLuaJavaInvoker: no-match path no longer pools its arguments twice");
        return fixed || hooked;
    }

    /**
     * Stock bug: when no overload takes the arguments, call() ends with "methodArguments.assertValid();
     * MethodArguments.put(methodArguments);" on an object the loop before it already put back. The pool then holds it
     * twice: the next failed call leaves its failure in it, and a later valid call handed the duplicate fails with
     * that old message. Reaching that put always means the object is already in the pool (an invalid one not put
     * back yet throws in assertValid first), so the put is dropped and assertValid stays.
     */
    static boolean fixDoublePut(ClassNode node) {
        MethodNode call = AsmSupport.findMethod(node, "call", CALL);
        if (call == null) return false;
        String args = "se/krka/kahlua/integration/expose/MethodArguments";
        for (AbstractInsnNode insn = call.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode valid) || valid.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || !args.equals(valid.owner) || !"assertValid".equals(valid.name)) continue;
            AbstractInsnNode load = next(valid), put = load == null ? null : next(load);
            if (load instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && put instanceof MethodInsnNode mi
                    && mi.getOpcode() == Opcodes.INVOKESTATIC && args.equals(mi.owner) && "put".equals(mi.name)) {
                call.instructions.set(mi, new InsnNode(Opcodes.POP));
                return true;
            }
        }
        return false;
    }

    // The next real instruction, past labels, line numbers and frames
    private static AbstractInsnNode next(AbstractInsnNode insn) {
        AbstractInsnNode n = insn.getNext();
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    static boolean hook(ClassNode node, String target) {
        MethodNode call = AsmSupport.findMethod(node, "call", CALL);
        if (call == null) return false;
        LabelNode stock = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new VarInsnNode(Opcodes.ILOAD, 2));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FastJavaCalls", target,
            "(Ljava/lang/Object;Lse/krka/kahlua/vm/LuaCallFrame;I)I", false));
        pre.add(new InsnNode(Opcodes.DUP));
        pre.add(new JumpInsnNode(Opcodes.IFLT, stock));
        pre.add(new InsnNode(Opcodes.IRETURN));
        pre.add(stock);
        pre.add(new InsnNode(Opcodes.POP));
        call.instructions.insert(pre);
        return true;
    }
}
