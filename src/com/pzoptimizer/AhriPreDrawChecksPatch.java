package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Ahri Game Step 3.6: pre-draw check trim on FBORenderCell.
 *
 * In Build 42.23, FBORenderCell.isTreeRenderedEveryFrame(IsoObject) unconditionally returns
 * (object instanceof IsoTree), so checkTreeTranslucency's per-square loop never executes its body
 * and always returns false while scanning every tree square on screen each frame. Pin both methods
 * so any future build or mod that changes either one falls back to stock untouched.
 */
final class AhriPreDrawChecksPatch {
    static final String RENDER_CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    private static final String CHECK_DESC = "(ILzombie/iso/fboRenderChunk/FBORenderLevels;)Z";
    private static final String EVERY_FRAME_DESC = "(Lzombie/iso/IsoObject;)Z";
    static final String CHECK_PIN = "12ec54bc07478ff91a079183592ae87841bd7a95c2eaaf8626163db99a1c14ef";
    static final String EVERY_FRAME_PIN = "a113f074cf3d23bc654f3175d0f9dc0dff0b58c137f6ce63aff9cfc077243202";

    private AhriPreDrawChecksPatch() {}

    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!CHECK_PIN.equals(DrawPlanPatch.digest(node, "checkTreeTranslucency" + CHECK_DESC))
                || !EVERY_FRAME_PIN.equals(DrawPlanPatch.digest(node, "isTreeRenderedEveryFrame" + EVERY_FRAME_DESC))) {
            PZOLogger.info("[Ahri] Tree translucency check trim not installed: FBORenderCell differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri pre-draw check trim", AhriPreDrawChecksPatch::patch);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.checkTreeTranslucency: skipped dead tree scan (Ahri)");
        }
        return patched;
    }

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "checkTreeTranslucency", CHECK_DESC);
        if (m == null) return false;
        var stock = new LabelNode();
        var head = new InsnList();
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AhriGame", "on", "()Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        head.add(new InsnNode(Opcodes.ICONST_0));
        head.add(new InsnNode(Opcodes.IRETURN));
        head.add(stock);
        m.instructions.insert(head);
        return true;
    }
}
