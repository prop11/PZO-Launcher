package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.Type;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/**
 * Bytecode for LuaCost. No game types here: KahluaThread loads early (ZombieBuddy and others) and is retransformed,
 * so these patches only add calls inside existing methods, never fields or methods.
 */
final class LuaCostPatch {
    private static final String COST = "com/pzoptimizer/LuaCost";

    private LuaCostPatch() {}

    /**
     * KahluaThread: every pcall(fn, ...) / pcallvoid / pcallBoolean that Java uses to call Lua gets
     * token = LuaCost.enter(fn) at the start and LuaCost.exit(token) on every return and every exception. pcall(int),
     * the one Lua's own pcall uses, is left alone.
     */
    static boolean patchThread(ClassNode node) {
        int n = 0;
        for (MethodNode m : node.methods) {
            boolean family = "pcall".equals(m.name) || "pcallvoid".equals(m.name) || "pcallBoolean".equals(m.name);
            if (family && m.desc.startsWith("(Ljava/lang/Object;") && (m.access & Opcodes.ACC_STATIC) == 0) {
                wrap(m);
                n++;
            } else if ("flushErrorMessage".equals(m.name) && "()V".equals(m.desc)) {
                beforeReturns(m, "luaErrorTrace");
            } else if ("debugException".equals(m.name) && "(Ljava/lang/Throwable;)V".equals(m.desc)) {
                beforeReturns(m, "luaErrorException");
            }
        }
        return n > 0;
    }

    private static void beforeReturns(MethodNode m, String target) {
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                m.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, COST, target, "()V", false));
            }
        }
    }

    private static void wrap(MethodNode m) {
        int token = m.maxLocals;
        m.maxLocals += 2;
        LabelNode start = new LabelNode(), end = new LabelNode(), handler = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, COST, "enter", "(Ljava/lang/Object;)J", false));
        pre.add(new VarInsnNode(Opcodes.LSTORE, token));
        pre.add(start);
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            int op = insn.getOpcode();
            if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
                m.instructions.insertBefore(insn, exitCall(token));
            }
        }
        m.instructions.insert(pre);
        m.instructions.add(end);
        // Exception on the stack: close the entry and throw it on
        m.instructions.add(handler);
        m.instructions.add(exitCall(token));
        m.instructions.add(new InsnNode(Opcodes.ATHROW));
        // Last in the table, so the method's own handlers still come first
        m.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, null));
    }

    private static InsnList exitCall(int token) {
        InsnList l = new InsnList();
        l.add(new VarInsnNode(Opcodes.LLOAD, token));
        l.add(new MethodInsnNode(Opcodes.INVOKESTATIC, COST, "exit", "(J)V", false));
        return l;
    }

    /** LuaManager.init(): a loading report starts with the new Lua state. */
    static boolean patchLuaInit(ClassNode node) {
        return callAtStart(node, "init", "()V", "luaInit", true);
    }

    /** GameLoadingState.enter(): a save is loading. */
    static boolean patchGameLoading(ClassNode node) {
        return callAtStart(node, "enter", "()V", "gameLoadBegin", false);
    }

    private static boolean callAtStart(ClassNode node, String name, String desc, String target, boolean isStatic) {
        for (MethodNode m : node.methods) {
            if (name.equals(m.name) && desc.equals(m.desc) && ((m.access & Opcodes.ACC_STATIC) != 0) == isStatic) {
                m.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, COST, target, "()V", false));
                return true;
            }
        }
        return false;
    }

    /**
     * LuaManager$GlobalObject.sendClientCommand / sendServerCommand (every overload): LuaCost.netSent(module,
     * command) first. The module and command are the two String arguments in a row.
     */
    static boolean patchSendCommands(ClassNode node) {
        int n = 0;
        for (MethodNode m : node.methods) {
            if (!"sendClientCommand".equals(m.name) && !"sendServerCommand".equals(m.name)) continue;
            if ((m.access & Opcodes.ACC_STATIC) == 0) continue;
            Type[] args = Type.getArgumentTypes(m.desc);
            int slot = 0, moduleSlot = -1;
            for (int i = 0; i + 1 < args.length; i++) {
                if ("Ljava/lang/String;".equals(args[i].getDescriptor()) && "Ljava/lang/String;".equals(args[i + 1].getDescriptor())) {
                    moduleSlot = slot;
                    break;
                }
                slot += args[i].getSize();
            }
            if (moduleSlot < 0) continue;
            InsnList pre = new InsnList();
            pre.add(new VarInsnNode(Opcodes.ALOAD, moduleSlot));
            pre.add(new VarInsnNode(Opcodes.ALOAD, moduleSlot + 1));
            pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, COST, "netSent", "(Ljava/lang/String;Ljava/lang/String;)V", false));
            m.instructions.insert(pre);
            n++;
        }
        return n > 0;
    }
}
