package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Hooks FBORenderShadows.addShadow and renderMain for AhriShadowPrep on the pinned 42.23 bytecode. */
final class AhriShadowPrepPatch {
    static final String SHADOWS = "zombie/iso/fboRenderChunk/FBORenderShadows";
    private static final String PREP = "com/pzoptimizer/AhriShadowPrep";
    private static final String ADD_DESC = "(FFFFFFFFFFFFFFFLzombie/core/textures/Texture;Z)V";
    private static final String RENDER_MAIN_DESC = "(I)V";
    static final String ADD_PIN = "1b33ba9447c060e1a9d17e59066cd6f15c1abf9ce1aaec96891ecf74c38e3d49";
    static final String RENDER_MAIN_PIN = "12d48515da14a1b724ce40af09ef8ae079440b5bce63a2a61097eff94655b9a6";

    private AhriShadowPrepPatch() {}

    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!ADD_PIN.equals(DrawPlanPatch.digest(node, "addShadow" + ADD_DESC))
                || !RENDER_MAIN_PIN.equals(DrawPlanPatch.digest(node, "renderMain" + RENDER_MAIN_DESC))) {
            PZOLogger.info("[Ahri] Shadow prep not installed: FBORenderShadows differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri shadow preparation", AhriShadowPrepPatch::patch);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched FBORenderShadows: O(N) shadow compaction and worker depth prep (Ahri)");
        }
        return patched;
    }

    static boolean patch(ClassNode node) {
        MethodNode add = AsmSupport.findMethod(node, "addShadow", ADD_DESC);
        MethodNode main = AsmSupport.findMethod(node, "renderMain", RENDER_MAIN_DESC);
        if (add == null || main == null) return false;

        var addHead = new InsnList();
        var addFallback = new LabelNode();
        addHead.add(new VarInsnNode(Opcodes.ALOAD, 0));
        for (int i = 1; i <= 15; i++) addHead.add(new VarInsnNode(Opcodes.FLOAD, i));
        addHead.add(new VarInsnNode(Opcodes.ALOAD, 16));
        addHead.add(new VarInsnNode(Opcodes.ILOAD, 17));
        addHead.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "addShadow",
            "(L" + SHADOWS + ";FFFFFFFFFFFFFFFLzombie/core/textures/Texture;Z)Z", false));
        addHead.add(new JumpInsnNode(Opcodes.IFEQ, addFallback));
        addHead.add(new InsnNode(Opcodes.RETURN));
        addHead.add(addFallback);
        add.instructions.insert(addHead);

        var mainHead = new InsnList();
        var mainFallback = new LabelNode();
        mainHead.add(new VarInsnNode(Opcodes.ALOAD, 0));
        mainHead.add(new VarInsnNode(Opcodes.ILOAD, 1));
        mainHead.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "renderMain",
            "(L" + SHADOWS + ";I)Z", false));
        mainHead.add(new JumpInsnNode(Opcodes.IFEQ, mainFallback));
        mainHead.add(new InsnNode(Opcodes.RETURN));
        mainHead.add(mainFallback);
        main.instructions.insert(mainHead);
        return true;
    }
}
