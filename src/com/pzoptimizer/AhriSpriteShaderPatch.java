package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.Set;

/**
 * Hooks SpriteRenderer$RingBuffer.render() for AhriSpriteShader (Stage 3.4) on pinned 42.23 bytecode.
 * Stacks cleanly with SpriteOpenGLBackendPatch, AhriHeldBatchPatch, AhriWorldStatsPatch, and ModelDrawCounts.
 */
final class AhriSpriteShaderPatch {
    static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final String RUN = RING + "$StateRun";
    private static final String SHADER = "com/pzoptimizer/AhriSpriteShader";
    private static final String DRAW_PIN = "44bd2f677a48de749e8abcec426313e354f1f845d3ade54d0c75eabf9f22f8fe";
    private static final String RUN_PIN = "79631c67a118741026e15d96bec4871e397c9948b90039222df34f86f27cc53d";
    private static final String PREPARE = "(Lzombie/core/textures/TextureDraw;Lzombie/core/textures/TextureDraw;Lzombie/core/Styles/Style;)Z";
    private static final String PREPARE_PIN = "5d7cd004c499d9c3e12858d4994fc68a8dd76a06cc69d47dc1b6238ffeaa31a8";
    private static final String NEXT_PIN = "01e526816beaeab072c2bd6b3b07a937455a0f8fb4b5c487d36fa644de0b65c7";

    private AhriSpriteShaderPatch() {}

    static byte[] transform(byte[] stock, byte[] current, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(RING) || ZombieBuddyCompat.keepClassShape(RUN)) return null;
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!AhriWorldStatsPatch.RENDER_PIN.equals(DrawPlanPatch.digest(node, "render()V"))
                || !DRAW_PIN.equals(DrawPlanPatch.digest(node, "drawElements(IIII)V")) || !stockRun(loader)) {
            PZOLogger.info("[Ahri] World sprite shader not installed: SpriteRenderer$RingBuffer differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri world sprite shader", AhriSpriteShaderPatch::patch);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer$RingBuffer: owned 8-texture world sprite shader (Ahri)");
            if (Boolean.getBoolean("pzo.ahriSpriteBuildRanges")
                    && PREPARE_PIN.equals(DrawPlanPatch.digest(node, "prepareCurrentRun" + PREPARE))
                    && NEXT_PIN.equals(DrawPlanPatch.digest(node, "next()V"))
                    && ZombieBuddyCompat.conflict(RING, Set.of("add", "prepareCurrentRun", "next", "render"),
                        "Ahri sprite run builder") == null) {
                byte[] built = AsmSupport.transform(patched, loader, "Ahri sprite run builder", AhriSpriteShaderPatch::patchBuildRanges);
                if (built != null) {
                    PZOLogger.info("[Ahri] Experimental sprite ranges built alongside the sprite ring");
                    return built;
                }
            }
        }
        return patched;
    }

    static boolean patchBuildRanges(ClassNode ring) {
        var prepare = AsmSupport.findMethod(ring, "prepareCurrentRun", PREPARE);
        var next = AsmSupport.findMethod(ring, "next", "()V");
        if (prepare == null || next == null) return false;
        FieldInsnNode increment = findRunCountWrite(prepare);
        FieldInsnNode reset = findRunCountWrite(next);
        if (increment == null || reset == null) return false;

        var capture = new InsnList();
        capture.add(new VarInsnNode(Opcodes.ALOAD, 0));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 0));
        capture.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "currentRun", "L" + RUN + ";"));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 0));
        capture.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "numRuns", "I"));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 3));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 5));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 6));
        capture.add(new VarInsnNode(Opcodes.ILOAD, 7));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 0));
        capture.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "indexCursor", "I"));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 1));
        capture.add(new FieldInsnNode(Opcodes.GETFIELD, "zombie/core/textures/TextureDraw", "z", "F"));
        capture.add(new VarInsnNode(Opcodes.ALOAD, 1));
        capture.add(new FieldInsnNode(Opcodes.GETFIELD, "zombie/core/textures/TextureDraw", "chunkDepth", "F"));
        capture.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SHADER, "recordBuiltRange", "(L" + RING
            + ";Ljava/lang/Object;ILzombie/core/Styles/Style;Lzombie/core/textures/Texture;Lzombie/core/textures/Texture;BIFF)V", false));
        prepare.instructions.insert(increment, capture);
        var clear = new InsnList();
        clear.add(new VarInsnNode(Opcodes.ALOAD, 0));
        clear.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SHADER, "resetBuiltRanges", "(L" + RING + ";)V", false));
        next.instructions.insert(reset, clear);
        return true;
    }

    private static FieldInsnNode findRunCountWrite(MethodNode method) {
        FieldInsnNode found = null;
        for (var instruction : method.instructions) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                    && field.owner.equals(RING) && field.name.equals("numRuns") && field.desc.equals("I")) {
                if (found != null) return null;
                found = field;
            }
        }
        return found;
    }

    private static boolean stockRun(ClassLoader loader) {
        if (loader == null) return false;
        try (var input = loader.getResourceAsStream(RUN + ".class")) {
            if (input == null) return false;
            var node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return RUN_PIN.equals(DrawPlanPatch.digest(node, "render()V"));
        } catch (java.io.IOException failure) {
            return false;
        }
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
        var submit = AsmSupport.findMethod(ring, "drawElements", "(IIII)V");
        if (submit == null) return false;
        MethodInsnNode draw = null;
        for (var insn : submit.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals("org/lwjgl/opengl/GL12")
                    && call.name.equals("glDrawRangeElements") && call.desc.equals("(IIIIIJ)V")) {
                if (draw != null) return false;
                draw = call;
            }
        }
        if (draw == null) return false;
        submit.instructions.set(draw, new MethodInsnNode(Opcodes.INVOKESTATIC, SHADER,
            "drawUnlessPreparing", "(IIIIIJ)V", false));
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
        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SHADER, "tryMergeUploaded",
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
