package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Hooks FBORenderTrees for AhriTreeBatch. Only on the pinned 42.23 methods; anything else draws trees stock. */
final class AhriTreeBatchPatch {
    static final String TREES = "zombie/iso/fboRenderChunk/FBORenderTrees";
    private static final String TREE = TREES + "$Tree";
    private static final String BATCH = "com/pzoptimizer/AhriTreeBatch";
    static final String RENDER_PIN = "ee36bcccb1fb78e887426e2a5ffe8b12aa7ad19e0c44a4bf94bb954a2b1b65b7";
    static final String TREE_PIN = "dc89b08302dbdd0f3dea1daabe43b92dda1c7cc6954e8752e83a107efcf8156d";
    private static final String RENDER_TREE = "renderTree(L" + TREE + ";)V";

    private AhriTreeBatchPatch() {}

    static byte[] transform(byte[] stock, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!RENDER_PIN.equals(DrawPlanPatch.digest(node, "render()V"))
                || !TREE_PIN.equals(DrawPlanPatch.digest(node, RENDER_TREE))) {
            PZOLogger.info("[Ahri] Tree batching not installed: FBORenderTrees differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(stock, loader, "Ahri tree batching", AhriTreeBatchPatch::patch);
        if (patched != null) PZOLogger.success("[PZO Agent] ASM-patched FBORenderTrees: plain trees share VBO flushes (Ahri)");
        return patched;
    }

    static boolean patch(ClassNode trees) {
        MethodNode render = AsmSupport.findMethod(trees, "render", "()V");
        MethodNode tree = AsmSupport.findMethod(trees, "renderTree", "(L" + TREE + ";)V");
        if (render == null || tree == null) return false;
        MethodInsnNode depthMask = call(tree, Opcodes.INVOKESTATIC, "org/lwjgl/opengl/GL11", "glDepthMask");
        MethodInsnNode flush = call(tree, Opcodes.INVOKEVIRTUAL, "zombie/core/opengl/VBORenderer", "flush");
        MethodInsnNode pop = call(render, Opcodes.INVOKEVIRTUAL, "zombie/core/opengl/MatrixStack", "pop");
        if (depthMask == null || flush == null || pop == null) return false;
        AbstractInsnNode maskArg = previous(depthMask);
        AbstractInsnNode core = previous(previous(pop));
        if (maskArg == null || maskArg.getOpcode() != Opcodes.ICONST_1 || !(core instanceof MethodInsnNode c)
                || !c.owner.equals("zombie/core/Core") || !c.name.equals("getInstance")) return false;

        var ready = new InsnList();
        ready.add(new VarInsnNode(Opcodes.ALOAD, 1));
        ready.add(new FieldInsnNode(Opcodes.GETFIELD, TREE, "useStencil", "Z"));
        ready.add(new VarInsnNode(Opcodes.ALOAD, 1));
        ready.add(new FieldInsnNode(Opcodes.GETFIELD, TREE, "transparent", "Z"));
        ready.add(new VarInsnNode(Opcodes.ALOAD, 1));
        ready.add(new FieldInsnNode(Opcodes.GETFIELD, TREE, "objectRenderEffects", "Z"));
        ready.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BATCH, "treeReady", "(ZZZ)V", false));
        tree.instructions.insertBefore(maskArg, ready);
        tree.instructions.set(flush, new MethodInsnNode(Opcodes.INVOKESTATIC, BATCH, "treeDone",
            "(Lzombie/core/opengl/VBORenderer;)V", false));
        render.instructions.insertBefore(core, new MethodInsnNode(Opcodes.INVOKESTATIC, BATCH, "endTrees", "()V", false));
        return true;
    }

    private static MethodInsnNode call(MethodNode method, int opcode, String owner, String name) {
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode m && m.getOpcode() == opcode && m.owner.equals(owner) && m.name.equals(name)) return m;
        }
        return null;
    }

    private static AbstractInsnNode previous(AbstractInsnNode insn) {
        AbstractInsnNode p = insn == null ? null : insn.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p.getPrevious();
        return p;
    }
}
