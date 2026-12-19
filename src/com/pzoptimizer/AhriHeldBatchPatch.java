package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Tells the character pass what the sprite ring replays next, so one batch can run over a whole horde. Every other run
 * ends the batch first, and so does the end of the ring. Goes on after the other ring patches.
 */
final class AhriHeldBatchPatch {
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final String RUN = RING + "$StateRun";
    private static final String PASS = "com/pzoptimizer/AhriOpaqueModelPass";

    private AhriHeldBatchPatch() {}

    /** stock is the class as the game shipped it, current is what earlier patches made of it (or null). */
    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(RING) || ZombieBuddyCompat.keepClassShape(RUN)) return null;
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!AhriWorldStatsPatch.RENDER_PIN.equals(DrawPlanPatch.digest(node, "render()V"))) {
            PZOLogger.info("[Ahri] Character batches end with each character: the sprite ring differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader, "Ahri held character batch",
            AhriHeldBatchPatch::patch);
        if (patched != null) PZOLogger.info("[Ahri] Character batches can span a horde");
        return patched;
    }

    static boolean patch(ClassNode ring) {
        var render = AsmSupport.findMethod(ring, "render", "()V");
        if (render == null) return false;
        MethodInsnNode replay = null;
        for (var insn : render.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(RUN) && call.name.equals("render")
                    && call.desc.equals("()V")) {
                if (replay != null) return false;
                replay = call;
            }
        }
        if (replay == null) return false;
        var next = new InsnList();
        next.add(new InsnNode(Opcodes.DUP));
        next.add(new FieldInsnNode(Opcodes.GETFIELD, RUN, "ops", "Ljava/util/ArrayList;"));
        next.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "beforeRun", "(Ljava/util/ArrayList;)V", false));
        render.instructions.insertBefore(replay, next);
        for (var insn : render.instructions.toArray()) {
            if (insn.getOpcode() == Opcodes.RETURN) render.instructions.insertBefore(insn, end());
        }
        // Only matters after a replay that threw with a batch still open
        render.instructions.insert(end());
        return true;
    }

    private static MethodInsnNode end() {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "endRuns", "()V", false);
    }
}
