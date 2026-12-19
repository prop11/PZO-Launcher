package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Adds the step 3.0 counter call to the start of RingBuffer.render(). Runs last, after every other ring patch. */
final class AhriWorldStatsPatch {
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    static final String RENDER_PIN = "5e77eef32f1598255b12bdc4edfeae34aa62ed2906a10992941dabc520c3e1dc";

    private AhriWorldStatsPatch() {}

    static boolean wanted() {
        return Boolean.getBoolean("pzo.ahriWorldDiagnostics");
    }

    /** stock is the class as the game shipped it, current is what earlier patches made of it (or null). */
    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!RENDER_PIN.equals(DrawPlanPatch.digest(node, "render()V"))) {
            PZOLogger.info("[Ahri] World counters not installed: the sprite ring differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader, "Ahri world counters",
            AhriWorldStatsPatch::patch);
        if (patched != null) PZOLogger.info("[Ahri] World counters armed");
        return patched;
    }

    static boolean patch(ClassNode ring) {
        var render = AsmSupport.findMethod(ring, "render", "()V");
        if (render == null) return false;
        var call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "stateRun", "[L" + RING + "$StateRun;"));
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "numRuns", "I"));
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AhriWorldStats", "runs",
            "([Ljava/lang/Object;I)V", false));
        render.instructions.insert(call);
        return true;
    }
}
