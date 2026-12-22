package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Hooks SpriteRenderer$RingBuffer.render() for AhriSpriteShader (Stage 3.4) on pinned 42.23 bytecode.
 * Stacks cleanly with SpriteOpenGLBackendPatch, AhriHeldBatchPatch, AhriWorldStatsPatch, and ModelDrawCounts.
 */
final class AhriSpriteShaderPatch {
    static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final String RUN = RING + "$StateRun";
    private static final String SHADER = "com/pzoptimizer/AhriSpriteShader";

    private AhriSpriteShaderPatch() {}

    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(RING) || ZombieBuddyCompat.keepClassShape(RUN)) return null;
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!AhriWorldStatsPatch.RENDER_PIN.equals(DrawPlanPatch.digest(node, "render()V"))) {
            PZOLogger.info("[Ahri] World sprite shader not installed: SpriteRenderer$RingBuffer differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri world sprite shader", AhriSpriteShaderPatch::patch);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer$RingBuffer: owned 8-texture world sprite shader (Ahri)");
        }
        return patched;
    }

    static boolean patch(ClassNode ring) {
        var render = AsmSupport.findMethod(ring, "render", "()V");
        if (render == null) return false;
        MethodInsnNode replay = null;
        for (var insn : render.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(RUN)
                    && call.name.equals("render") && call.desc.equals("()V")) {
                if (replay != null) return false;
                replay = call;
            }
        }
        if (replay == null) return false;
        // Find the loop counter iinc immediately following replay
        AbstractInsnNode after = replay.getNext();
        while (after != null && after.getOpcode() < 0) after = after.getNext();
        if (!(after instanceof IincInsnNode iinc) || iinc.incr != 1) return false;
        int indexVar = iinc.var;

        var stockLabel = new LabelNode();
        var nextLabel = new LabelNode();

        var before = new InsnList();
        before.add(new VarInsnNode(Opcodes.ALOAD, 0));
        before.add(new VarInsnNode(Opcodes.ILOAD, indexVar));
        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SHADER, "tryMerge",
            "(L" + RING + ";I)I", false));
        before.add(new InsnNode(Opcodes.DUP));
        before.add(new JumpInsnNode(Opcodes.IFLT, stockLabel));
        before.add(new VarInsnNode(Opcodes.ISTORE, indexVar));
        before.add(new InsnNode(Opcodes.POP)); // discard unused StateRun
        before.add(new JumpInsnNode(Opcodes.GOTO, nextLabel));
        before.add(stockLabel);
        before.add(new InsnNode(Opcodes.POP)); // discard -1, leaving StateRun on stack
        render.instructions.insertBefore(replay, before);
        render.instructions.insert(replay, nextLabel);
        return true;
    }
}
