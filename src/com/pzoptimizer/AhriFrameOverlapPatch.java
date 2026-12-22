package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Hooks GameWindow.frameStep()V on pinned Build 42.23 bytecode for AhriFrameOverlap (Ahri Game Step 5).
 * Only installed when -Dpzo.ahriOverlap=true is explicitly passed alongside Ahri Game.
 */
final class AhriFrameOverlapPatch {
    static final String WINDOW = "zombie/GameWindow";
    static final String FRAME_STEP_PIN = "65670b482d7e28a38c6547c8522add4805af4c5b33ddc28ab852a5231b0e392d";
    private static final String OVERLAP = "com/pzoptimizer/AhriFrameOverlap";

    private AhriFrameOverlapPatch() {}

    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!FRAME_STEP_PIN.equals(DrawPlanPatch.digest(node, "frameStep()V"))) {
            PZOLogger.info("[Ahri] Frame overlap not installed: GameWindow.frameStep differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri frame overlap", AhriFrameOverlapPatch::patchWindow);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched GameWindow.frameStep: single-player frame overlap pipeline armed");
        }
        return patched;
    }

    static boolean patchWindow(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "frameStep", "()V");
        if (m == null) return false;
        AbstractInsnNode logicCall = null;
        AbstractInsnNode renderCall = null;
        AbstractInsnNode readyCall = null;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) {
                if (logicCall == null && call.owner.equals(WINDOW) && call.name.equals("logic") && call.desc.equals("()V")) {
                    logicCall = call;
                } else if (renderCall == null && call.owner.equals(WINDOW) && call.name.equals("renderInternal") && call.desc.equals("()V")) {
                    renderCall = call;
                } else if (readyCall == null && call.owner.equals("zombie/core/Core") && call.name.equals("DoFrameReady") && call.desc.equals("()V")) {
                    readyCall = call;
                }
            }
        }
        if (logicCall == null || renderCall == null || readyCall == null) return false;

        m.instructions.insert(logicCall,
            new MethodInsnNode(Opcodes.INVOKESTATIC, OVERLAP, "afterLogic", "()V", false));
        m.instructions.insertBefore(renderCall,
            new MethodInsnNode(Opcodes.INVOKESTATIC, OVERLAP, "beforeRender", "()V", false));
        m.instructions.insert(readyCall,
            new MethodInsnNode(Opcodes.INVOKESTATIC, OVERLAP, "afterFrameReady", "()V", false));
        return true;
    }
}
