package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.io.IOException;

final class AhriOpaqueModelPatch {
    private static final String MODEL_PACKAGE = "zombie/core/skinnedmodel/model/";
    static final String OWNER = MODEL_PACKAGE + "ModelSlotRenderData";
    private static final String INSTANCE = MODEL_PACKAGE + "ModelInstanceRenderData";
    private static final String LIST = MODEL_PACKAGE + "ModelInstanceRenderDataList";
    private static final String SHADER = "zombie/core/skinnedmodel/shader/Shader";
    private static final String METHOD = "performRenderCharacter";
    private static final String LOOP_PIN = "bf581d2bae73545662a26862e30fd343eec4e36920fce4da8bf4f1b10c2ba16e";
    private static final String PASS = "com/pzoptimizer/AhriOpaqueModelPass";
    private static final String PALETTE = "com/pzoptimizer/ZombieFramePalette";

    /** The game's character classes loaded and weren't ones this knows, so Ahri draws no characters this session. */
    static volatile boolean refused;

    private AhriOpaqueModelPatch() {}

    static byte[] transform(byte[] original, byte[] current, ClassLoader loader) {
        byte[] patched = build(original, current, loader);
        refused = patched == null;
        return patched;
    }

    private static byte[] build(byte[] original, byte[] current, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(OWNER) || ZombieBuddyCompat.keepClassShape(INSTANCE)
                || ZombieBuddyCompat.keepClassShape(MODEL_PACKAGE + "Model") || ZombieBuddyCompat.keepClassShape(SHADER)) return null;
        var stock = read(new ClassReader(original));
        if (!LOOP_PIN.equals(DrawPlanPatch.digest(stock, METHOD + "()V")) || !stockDependencies(loader)) {
            PZOLogger.info("[Ahri] Character model queue differs from the supported build");
            return null;
        }
        boolean ordered = false;
        if (original != current) {
            String body = DrawPlanPatch.digest(read(new ClassReader(current)), METHOD + "()V");
            if (!LOOP_PIN.equals(body)) {
                ordered = ZombieFramePalettePatch.patchOrderedSlot(stock)
                    && body.equals(DrawPlanPatch.digest(stock, METHOD + "()V"));
                if (!ordered) {
                    PZOLogger.info("[Ahri] Character model queue has an unsupported composition");
                    return null;
                }
            }
        }
        boolean withPalette = ordered;
        byte[] patched = AsmSupport.transform(current, loader, "Ahri opaque model queue", node -> patch(node, withPalette));
        if (patched != null) PZOLogger.info("[Ahri] Static character model queue armed" + (withPalette ? " with ordered zombie palette" : ""));
        return patched;
    }

    private static boolean stockDependencies(ClassLoader loader) {
        try (var instance = loader.getResourceAsStream(INSTANCE + ".class");
             var shader = loader.getResourceAsStream(SHADER + ".class")) {
            if (instance == null || shader == null || !pinned(new ClassReader(instance), "RenderCharacter(L" + OWNER + ";)V",
                    "a5590ab09a3f1e6d6ee167560af2727e1e54b00ef839598bc082a21a21f3c59b")) return false;
            var node = read(new ClassReader(shader));
            return "b51616292fed02a97d9ad0b166894b70abd29924f586cd6e0ad221afa6606140".equals(
                    DrawPlanPatch.digest(node, "startCharacter(L" + OWNER + ";L" + INSTANCE + ";)V"))
                && "74aa2fc270f54ff2129e6eaf04c6994e8b9ed2c21beca9ba2feb4162075d1d1f".equals(
                    DrawPlanPatch.digest(node, "setLights(L" + OWNER + ";I)V"))
                && "d2090d6b3a54a9c0b2c0108849ddc348522dea97dc44c9bc9dd0e572ca2dfd7e".equals(
                    DrawPlanPatch.digest(node, "setLight(IFFFFFFFFFFFLzombie/iso/IsoMovingObject;)V"));
        } catch (IOException failure) {
            return false;
        }
    }

    private static boolean pinned(ClassReader reader, String signature, String hash) {
        return hash.equals(DrawPlanPatch.digest(read(reader), signature));
    }

    private static ClassNode read(ClassReader reader) {
        var node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    private static boolean patch(ClassNode node, boolean ordered) {
        var method = AsmSupport.findMethod(node, METHOD, "()V");
        if (method == null) return false;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode draw)) continue;
            if (ordered ? !draw.owner.equals(PALETTE) || !draw.name.equals("renderConsecutive")
                    : !draw.owner.equals(INSTANCE) || !draw.name.equals("RenderCharacter")) continue;
            var increment = nextCode(ordered ? nextCode(draw) : draw);
            if (!(increment instanceof IincInsnNode) || !(nextCode(increment) instanceof JumpInsnNode back)
                    || back.getOpcode() != Opcodes.GOTO) return false;
            var after = nextCode(back);

            for (var candidate = method.instructions.getFirst(); candidate != draw; candidate = candidate.getNext()) {
                if (!(candidate instanceof JumpInsnNode skip) || skip.getOpcode() != Opcodes.IFNE
                        || nextCode(skip.label) != after) continue;
                // The game's card path and the original loop remain available. Ahri can claim the normal loop.
                var call = new InsnList();
                call.add(new VarInsnNode(Opcodes.ALOAD, 0));
                call.add(new VarInsnNode(Opcodes.ALOAD, 1));
                call.add(new InsnNode(ordered ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "render",
                    "(L" + OWNER + ";L" + LIST + ";Z)Z", false));
                call.add(new JumpInsnNode(Opcodes.IFNE, skip.label));
                method.instructions.insert(skip, call);
                deferClientState(method);
                holdBatch(node, method);
                return true;
            }
        }
        return false;
    }

    // Lets a plain zombie join the batch of the one before it, in place of the slot's own save, camera and restore
    private static void holdBatch(ClassNode node, MethodNode method) {
        var enter = AsmSupport.findMethod(node, "render", "()V");
        if (enter == null) return;
        var before = new InsnList();
        before.add(new VarInsnNode(Opcodes.ALOAD, 0));
        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "enterSlot", "(L" + OWNER + ";)V", false));
        enter.instructions.insert(before);

        var stock = new LabelNode();
        var whole = new InsnList();
        whole.add(new VarInsnNode(Opcodes.ALOAD, 0));
        whole.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "renderWhole", "(L" + OWNER + ";)Z", false));
        whole.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        whole.add(new InsnNode(Opcodes.RETURN));
        whole.add(stock);
        method.instructions.insert(whole);
    }

    // The slot saves the client vertex state around its draws. Ahri doesn't touch it, so that waits for a stock draw.
    static boolean deferClientState(MethodNode method) {
        MethodInsnNode push = null, pop = null;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals("org/lwjgl/opengl/GL11")) continue;
            if (call.name.equals("glPushClientAttrib")) {
                if (push != null) return false;
                push = call;
            } else if (call.name.equals("glPopClientAttrib")) {
                if (pop != null) return false;
                pop = call;
            }
        }
        if (push == null || pop == null) return false;
        method.instructions.set(push, new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "pushClient", push.desc, false));
        method.instructions.set(pop, new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "popClient", pop.desc, false));
        return true;
    }

    private static AbstractInsnNode nextCode(AbstractInsnNode instruction) {
        do {
            instruction = instruction.getNext();
        } while (instruction != null && instruction.getOpcode() < 0);
        return instruction;
    }
}
