package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.TypeInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// No Kahlua types here, unlike LuaJit: this runs inside the transformer, and a class loaded there (linking LuaJit
// pulled in Prototype) skips every transformer and stays stock
final class LuaJitPatch {
    private LuaJitPatch() {}

    // Prototype was loaded before my transformer, so it has no pzoJit field: luaMainloop must not read it directly.
    // Set by the agent before any retransform; tests set it to check the call-only hook.
    static volatile boolean prototypeStock = Boolean.getBoolean("pzo.luajit.callHook");
    // Which hook the last patch of luaMainloop put in, for the log and the tests
    static volatile boolean inlineHook;


    /** Prototype: the compiled function (or its state), as a plain field. */
    static boolean patchPrototype(ClassNode node) {
        for (FieldNode f : node.fields) {
            if (f.name.equals("pzoJit")) return false;
        }
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_VOLATILE, "pzoJit", "Ljava/lang/Object;", null, null));
        return true;
    }

    /**
     * luaMainloop: right before "int op = opcodes[callFrame.pc++]", which is inside the method's try (anything a
     * compiled function throws is handled like an error in that instruction):
     *   if (callFrame.closure != null && callFrame.closure.prototype.pzoJit instanceof LuaJit.Fn) LuaJit.enter(this, callFrame)
     * The check is written into the loop because luaMainloop is far too big for C2 to inline a call into it, and a
     * real call per instruction cost ~4% of the game thread. Without the Prototype field (prototypeStock) it's the
     * plain call, which checks the field through a VarHandle.
     */
    static boolean patchThread(ClassNode node) {
        MethodNode loop = AsmSupport.findMethod(node, "luaMainloop", "()V");
        if (loop == null) return false;
        int sites = 0;
        for (AbstractInsnNode insn = loop.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            // ALOAD opcodes, ALOAD callFrame, DUP, GETFIELD LuaCallFrame.pc, DUP_X1, ICONST_1, IADD, PUTFIELD pc, IALOAD
            if (!(insn instanceof VarInsnNode codes) || codes.getOpcode() != Opcodes.ALOAD) continue;
            AbstractInsnNode n1 = next(codes), n2 = next(n1), n3 = next(n2);
            if (!(n1 instanceof VarInsnNode frame) || frame.getOpcode() != Opcodes.ALOAD) continue;
            if (n2 == null || n2.getOpcode() != Opcodes.DUP) continue;
            if (!(n3 instanceof FieldInsnNode pc) || pc.getOpcode() != Opcodes.GETFIELD
                    || !"se/krka/kahlua/vm/LuaCallFrame".equals(pc.owner) || !"pc".equals(pc.name)) continue;
            AbstractInsnNode n = n3;
            for (int k = 0; k < 5 && n != null; k++) n = next(n);
            if (n == null || n.getOpcode() != Opcodes.IALOAD) continue;
            // SETLIST and CLOSURE fetch extra words the same way; the main fetch is the one that feeds the 38-way switch
            AbstractInsnNode sw = n;
            for (int k = 0; k < 8 && sw != null && sw.getOpcode() != Opcodes.TABLESWITCH; k++) sw = next(sw);
            if (!(sw instanceof com.pzoptimizer.shaded.asm.tree.TableSwitchInsnNode ts) || ts.max - ts.min < 30) continue;
            InsnList hook = new InsnList();
            LabelNode skip = new LabelNode();
            if (!prototypeStock) {
                String cf = "se/krka/kahlua/vm/LuaCallFrame", cl = "se/krka/kahlua/vm/LuaClosure";
                hook.add(new VarInsnNode(Opcodes.ALOAD, frame.var));
                hook.add(new FieldInsnNode(Opcodes.GETFIELD, cf, "closure", "L" + cl + ";"));
                hook.add(new JumpInsnNode(Opcodes.IFNULL, skip));
                hook.add(new VarInsnNode(Opcodes.ALOAD, frame.var));
                hook.add(new FieldInsnNode(Opcodes.GETFIELD, cf, "closure", "L" + cl + ";"));
                hook.add(new FieldInsnNode(Opcodes.GETFIELD, cl, "prototype", "Lse/krka/kahlua/vm/Prototype;"));
                hook.add(new FieldInsnNode(Opcodes.GETFIELD, "se/krka/kahlua/vm/Prototype", "pzoJit", "Ljava/lang/Object;"));
                hook.add(new TypeInsnNode(Opcodes.INSTANCEOF, "com/pzoptimizer/LuaJit$Fn"));
                hook.add(new JumpInsnNode(Opcodes.IFEQ, skip));
            }
            hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(new VarInsnNode(Opcodes.ALOAD, frame.var));
            hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "enter",
                "(Lse/krka/kahlua/vm/KahluaThread;Lse/krka/kahlua/vm/LuaCallFrame;)V", false));
            hook.add(skip);
            inlineHook = !prototypeStock;
            loop.instructions.insertBefore(codes, hook);
            sites++;
            insn = n;
        }
        // No new members here: KahluaThread is often loaded before my agent (ZombieBuddy mods), so this has to work
        // as a retransform
        if (sites != 1) return false;
        return redirectReporting(loop);
    }

    // The Throwable handler of luaMainloop starts with ExceptionLogger.logException(e), debugException(e) and
    // doStacktraceProper(callFrame); those go through report* so each error is reported once
    private static boolean redirectReporting(MethodNode loop) {
        String thread = "se/krka/kahlua/vm/KahluaThread", self = "com/pzoptimizer/LuaJit";
        for (com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode tc : loop.tryCatchBlocks) {
            if (!"java/lang/Throwable".equals(tc.type)) continue;
            int done = 0;
            AbstractInsnNode insn = tc.handler;
            for (int k = 0; k < 20 && insn != null && done < 3; k++, insn = insn.getNext()) {
                if (!(insn instanceof MethodInsnNode mi)) continue;
                MethodInsnNode repl = null;
                if (mi.getOpcode() == Opcodes.INVOKESTATIC && "zombie/core/logger/ExceptionLogger".equals(mi.owner)
                        && "logException".equals(mi.name) && "(Ljava/lang/Throwable;)V".equals(mi.desc)) {
                    repl = new MethodInsnNode(Opcodes.INVOKESTATIC, self, "reportLog", "(Ljava/lang/Throwable;)V", false);
                } else if (thread.equals(mi.owner) && "debugException".equals(mi.name)) {
                    repl = new MethodInsnNode(Opcodes.INVOKESTATIC, self, "reportDebug",
                        "(L" + thread + ";Ljava/lang/Throwable;)V", false);
                } else if (thread.equals(mi.owner) && "doStacktraceProper".equals(mi.name)
                        && "(Lse/krka/kahlua/vm/LuaCallFrame;)V".equals(mi.desc)) {
                    repl = new MethodInsnNode(Opcodes.INVOKESTATIC, self, "reportStack",
                        "(L" + thread + ";Lse/krka/kahlua/vm/LuaCallFrame;)V", false);
                }
                if (repl != null) {
                    loop.instructions.set(mi, repl);
                    insn = repl;
                    done++;
                }
            }
            if (done == 3) return true;
        }
        return false;
    }

    private static AbstractInsnNode next(AbstractInsnNode insn) {
        AbstractInsnNode n = insn == null ? null : insn.getNext();
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }
}
