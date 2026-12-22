package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Hooks FBORenderShadows.render(ArrayList) for AhriShadowBatch on the pinned 42.23 bytecode. */
final class AhriShadowBatchPatch {
    static final String SHADOWS = "zombie/iso/fboRenderChunk/FBORenderShadows";
    private static final String BATCH = "com/pzoptimizer/AhriShadowBatch";
    private static final String RENDER = "render(Ljava/util/ArrayList;)V";
    static final String RENDER_PIN = "e522b0761d9d45862467ba68492aacc9f08e509050b04b4f120ee680e22c6c08";

    private AhriShadowBatchPatch() {}

    static byte[] transform(byte[] stock, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!RENDER_PIN.equals(DrawPlanPatch.digest(node, RENDER))) {
            PZOLogger.info("[Ahri] Shadow batching not installed: FBORenderShadows differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(stock, loader, "Ahri shadow batching", AhriShadowBatchPatch::patch);
        if (patched != null) PZOLogger.success("[PZO Agent] ASM-patched FBORenderShadows: ground shadows share VBO runs (Ahri)");
        return patched;
    }

    static boolean patch(ClassNode node) {
        MethodNode render = AsmSupport.findMethod(node, "render", "(Ljava/util/ArrayList;)V");
        if (render == null) return false;
        var head = new InsnList();
        var fallback = new LabelNode();
        head.add(new VarInsnNode(Opcodes.ALOAD, 1));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BATCH, "render", "(Ljava/util/ArrayList;)Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, fallback));
        head.add(new InsnNode(Opcodes.RETURN));
        head.add(fallback);
        render.instructions.insert(head);
        return true;
    }
}
