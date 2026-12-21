package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InvokeDynamicInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

/** Hooks for AhriComposition. Kept apart from it: that class needs game classes, and this one runs while they load. */
final class AhriCompositionPatch {
    static final boolean GENERATE = LaunchOptimization.AHRI_FRAME_GENERATION.enabled();
    static final String SCREEN = "zombie/core/textures/MultiTextureFBO2";
    static final boolean ON = LaunchOptimization.AHRI_COMPOSITION.enabled()
        || LaunchOptimization.AHRI_FRAME_GENERATION.enabled();
    // Set once the world image can be told apart from the cursor
    static volatile boolean ready;
    // Set once the render loop's input reading is hooked: without it the extra frame would make input older
    static volatile boolean inputReady;

    private AhriCompositionPatch() {}

    static byte[] transform(byte[] stock, ClassLoader loader) {
        byte[] patched = AsmSupport.transform(stock, loader, "Ahri world and UI composition", AhriCompositionPatch::patch);
        if (patched != null) ready = true;
        return patched;
    }

    // Every position is final here, long before the frame drawn from it can be seen
    static boolean patchIngame(ClassNode node) {
        MethodNode render = AsmSupport.findMethod(node, "renderInternal", "()V");
        if (render == null) return false;
        render.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AhriFrameGeneration", "nextFrame", "()V", false));
        return true;
    }

    // The input the render loop reads after each frame has to be read before the wait for the extra one
    static boolean patchRenderLoop(ClassNode node) {
        MethodNode loop = AsmSupport.findMethod(node, "renderLoop", "()V");
        if (loop == null) return false;
        int found = 0;
        for (AbstractInsnNode insn : loop.instructions.toArray()) {
            if (!(insn instanceof MethodInsnNode call) || !call.name.equals("poll") || !call.desc.equals("()V")) continue;
            String to = switch (call.owner) {
                case "zombie/core/input/Input" -> "pollControllers";
                case "zombie/input/Mouse" -> "pollMouse";
                case "zombie/input/GameKeyboard" -> "pollKeyboard";
                default -> null;
            };
            if (to == null) return false;
            loop.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AhriFrameGeneration", to,
                to.equals("pollControllers") ? "(Lzombie/core/input/Input;)V" : "()V", false));
            found++;
        }
        return found == 3;
    }

    // render() draws each player's world image, then the cursors with IsoPlayer.forEachPlayer(MultiTextureFBO2::renderCursor)
    static boolean patch(ClassNode node) {
        MethodNode render = AsmSupport.findMethod(node, "render", "()V");
        if (render == null) return false;
        for (AbstractInsnNode insn : render.instructions) {
            if (!(insn instanceof MethodInsnNode call) || !call.name.equals("forEachPlayer")
                    || !call.owner.equals("zombie/characters/IsoPlayer")) continue;
            AbstractInsnNode argument = call.getPrevious();
            while (argument != null && argument.getOpcode() < 0) argument = argument.getPrevious();
            if (!(argument instanceof InvokeDynamicInsnNode)) return false;
            render.instructions.insertBefore(argument, new MethodInsnNode(Opcodes.INVOKESTATIC,
                "com/pzoptimizer/AhriComposition", "worldDone", "()V", false));
            return true;
        }
        return false;
    }
}
