package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of ChunkRecalcPool, free of game types. */
final class ChunkRecalcPoolPatch {
    private static final String POOL = "com/pzoptimizer/ChunkRecalcPool";
    // Without the ordered hand-over a worker's chunk could overtake the ones before it, so nothing is offloaded then
    static volatile boolean streamerReady;

    private ChunkRecalcPoolPatch() {}

    /** IsoChunk.loadInWorldStreamerThread: after the property pass, return early if a worker took the rest. */
    static boolean patchChunk(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "loadInWorldStreamerThread", "()V");
        if (m == null) return false;
        AbstractInsnNode at = null;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals("zombie/iso/IsoChunk")
                    && (f.name.equals("chunkGetter") || f.name.equals("$assertionsDisabled"))) {
                at = insn;
                break;
            }
        }
        if (at == null) return false;
        // The property pass must be done by then: it is the only loop before the getter is set
        int loops = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != at; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call && call.name.equals("RecalcProperties") && call.desc.equals("()V")) loops++;
        }
        if (loops != 1) return false;
        LabelNode go = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, POOL, "offload", "(Lzombie/iso/IsoChunk;)Z", false));
        hook.add(new JumpInsnNode(Opcodes.IFEQ, go));
        hook.add(new InsnNode(Opcodes.RETURN));
        hook.add(go);
        m.instructions.insertBefore(at, hook);
        return true;
    }

    /** WorldStreamer: chunk hand-overs go through the pool's line, and isBusy counts chunks still in it. */
    static boolean patchStreamer(ClassNode node) {
        int adds = 0;
        for (MethodNode m : node.methods) {
            for (AbstractInsnNode insn : m.instructions.toArray()) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                        && call.owner.equals("zombie/util/CappedConcurrentQueue") && call.name.equals("add")
                        && call.desc.equals("(Ljava/lang/Object;)Z")) {
                    m.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, POOL, "publish",
                        "(Lzombie/util/CappedConcurrentQueue;Ljava/lang/Object;)Z", false));
                    adds++;
                }
            }
        }
        MethodNode busy = AsmSupport.findMethod(node, "isBusy", "()Z");
        if (adds == 0 || busy == null) return false;
        for (AbstractInsnNode insn : busy.instructions.toArray()) {
            if (insn.getOpcode() == Opcodes.IRETURN) {
                busy.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, POOL, "busy", "(Z)Z", false));
            }
        }
        return true;
    }
}
