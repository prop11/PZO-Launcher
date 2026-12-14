package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

import java.io.IOException;

final class CharDrawPatch {
    static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    static final String DRAW = "zombie/core/textures/TextureDraw";
    static final String MODEL = "zombie/core/skinnedmodel/model/ModelInstance";
    static final String DATA = "zombie/core/skinnedmodel/model/ModelSlotRenderData";
    static final String PART = "zombie/core/skinnedmodel/model/ModelInstanceRenderData";
    private static final String SLOT = "Lzombie/core/skinnedmodel/ModelManager$ModelSlot;";
    private static final String SELF = "com/pzoptimizer/CharDraw";
    private static final String CELL_ARG = "(L" + CELL + ";)V";
    private static final String TRACERS = "zombie/iso/fboRenderChunk/FBORenderTracerEffects";
    private static final String CHARACTER = "Lzombie/characters/IsoGameCharacter;";
    private static final String PART_INIT = "(L" + MODEL
        + ";Lzombie/core/skinnedmodel/advancedanimation/AnimatedModel$AnimatedModelInstanceRenderData;)V";
    private static final String RENDER_EVENT = "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;"
        + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V";
    private static final String PINS = """
        zombie/iso/fboRenderChunk/FBORenderCell renderInternal()V 3dbb46ef4c24fbb0c2e3e0434b59653aca2e4a2605ec4935cc3331ffbc170369
        zombie/iso/fboRenderChunk/FBORenderCell performRenderTiles(IJ)V a24f3fc40740da68885865e78722693b7441b02d01b0015d8a3d5d1555f546af
        zombie/iso/fboRenderChunk/FBORenderCell renderOpaqueObjectsEvent(I)V a7808c2bd7162ad571a30936d8c750e877fbeff9a8906fe8a7049ceec88618c7
        zombie/iso/fboRenderChunk/FBORenderCell renderMovingObjects()V efe3c068d694b3d3c7fc7b26b13cd0e32b4ac912e75e78f7dd1459b4fe852f5d
        zombie/iso/fboRenderChunk/FBORenderCell renderMovingObject(Lzombie/iso/IsoMovingObject;)V 0d823d1423fa67b3ec39c627550737c15d61750d2ada6da1ba44086b192b7100
        zombie/iso/fboRenderChunk/FBORenderCell shouldRenderSquare(Lzombie/iso/IsoGridSquare;)Z f005df50c6c19b3cd0172519f1ae10ae649e86ba5bf32fab12320c4a163f98fc
        zombie/core/textures/TextureDraw drawModel(Lzombie/core/textures/TextureDraw;Lzombie/core/skinnedmodel/ModelManager$ModelSlot;)V a674237fa0cfe2da08cb005ddef263cc82403cd078c5ed98f2574594d4093d81
        zombie/core/skinnedmodel/model/ModelInstance updateLights()V 71d719636c1523c2fc7a256c6dfcf961595215b42f207c0ca5491ec1f00c7fee
        zombie/core/skinnedmodel/model/ModelSlotRenderData initModel(Lzombie/core/skinnedmodel/ModelManager$ModelSlot;)V c283692050a6b09f04325468af21103546d5d34f8183cb8991fff57958e31c84
        zombie/core/skinnedmodel/model/ModelSlotRenderData init(Lzombie/core/skinnedmodel/ModelManager$ModelSlot;)Lzombie/core/skinnedmodel/model/ModelSlotRenderData; d0f766f0272293021e3b75e43f24b682e9c303d9f1ad80f10fee9b1f157fff34
        zombie/core/skinnedmodel/model/ModelSlotRenderData postRender()V 9d9ad7be9a8739933b1be63c8a4661744e000e605a2d2b9d2ba44768170cc17f
        zombie/core/skinnedmodel/model/ModelInstanceRenderData initModel(Lzombie/core/skinnedmodel/model/ModelInstance;Lzombie/core/skinnedmodel/advancedanimation/AnimatedModel$AnimatedModelInstanceRenderData;)V b4f7e33278c38f76dfa9d0e73e03a378220d3bbdfbd7fff7c2377038a85501de
        zombie/core/sprite/GenericSpriteRenderState drawModel(Lzombie/core/skinnedmodel/ModelManager$ModelSlot;)V 10d3f711ebd73ac9da994b90440be89f05797eb9b1d95db7391b371670283a4a
        zombie/iso/sprite/IsoSprite renderActiveModel()V 984b923f150028096b1058331dcb8fe41736c744f4469c6eaa4c783974c8a627
        zombie/characters/IsoZombie render(FFFLzombie/core/textures/ColorInfo;ZZLzombie/core/opengl/Shader;)V e8691f94f6659ca266d2471d9a929c1d206c340d54ed1850c20e0b2e7d6f7b8d
        """;
    private static volatile boolean cellArmed, drawArmed, lightsArmed, initializerArmed, partsArmed;
    private static volatile int gate;

    private CharDrawPatch() {}

    static boolean ready() {
        return gate > 0 && cellArmed && drawArmed && lightsArmed && initializerArmed && partsArmed;
    }

    static byte[] transform(String owner, byte[] stock, byte[] current, ClassLoader loader) {
        if (!valid(loader) || !matches(owner, new ClassReader(stock))) return null;
        switch (owner) {
            case CELL -> {
                byte[] bytes = AsmSupport.transform(current, loader, "character draw preparation", CharDrawPatch::patchCell);
                cellArmed = bytes != null;
                return bytes;
            }
            case DRAW -> {
                byte[] bytes = AsmSupport.transform(current, loader, "prepared model draw handoff", CharDrawPatch::patchDraw);
                drawArmed = bytes != null;
                return bytes;
            }
            case MODEL -> {
                byte[] bytes = AsmSupport.transform(current, loader, "prepared character light stamp", CharDrawPatch::patchLights);
                lightsArmed = bytes != null;
                return bytes;
            }
            case DATA -> {
                byte[] bytes = AsmSupport.transform(current, loader, "character model worker initializer", CharDrawPatch::patchInitializer);
                initializerArmed = bytes != null;
                return bytes;
            }
            case PART -> {
                byte[] bytes = AsmSupport.transform(current, loader, "prepared model part references", CharDrawPatch::patchPart);
                partsArmed = bytes != null;
                return bytes;
            }
            default -> { return null; }
        }
    }

    private static synchronized boolean valid(ClassLoader loader) {
        if (gate != 0) return gate > 0;
        String previous = "";
        for (String line : PINS.strip().split("\\R")) {
            String owner = line.split(" ", 2)[0];
            if (owner.equals(previous)) continue;
            try (var input = loader.getResourceAsStream(owner + ".class")) {
                if (input == null || !matches(owner, new ClassReader(input))) {
                    gate = -1;
                    return false;
                }
            } catch (IOException | RuntimeException failure) {
                gate = -1;
                PZOLogger.warn("[CharDrawPrep] Could not verify " + owner + ": " + failure);
                return false;
            }
            previous = owner;
        }
        gate = 1;
        return true;
    }

    private static boolean matches(String owner, ClassReader reader) {
        var node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG);
        for (String line : PINS.strip().split("\\R")) {
            String[] pin = line.split(" ");
            if (pin[0].equals(owner) && !pin[2].equals(DrawPlanPatch.digest(node, pin[1]))) {
                PZOLogger.warn("[CharDrawPrep] Method pin mismatch: " + owner + "." + pin[1]);
                return false;
            }
        }
        return true;
    }

    private static boolean patchCell(ClassNode node) {
        var scene = AsmSupport.findMethod(node, "renderInternal", "()V");
        var tiles = AsmSupport.findMethod(node, "performRenderTiles", "(IJ)V");
        var moving = AsmSupport.findMethod(node, "renderMovingObjects", "()V");
        var event = AsmSupport.findMethod(node, "renderOpaqueObjectsEvent", "(I)V");
        if (scene == null || tiles == null || moving == null || event == null) return false;
        var queued = singleCall(moving, "zombie/core/SpriteRenderer", "renderQueued", "()V");
        var trigger = singleCall(event, "zombie/Lua/LuaEventManager", "triggerEvent", RENDER_EVENT);
        if (queued == null || trigger == null || trigger.getOpcode() != Opcodes.INVOKESTATIC) return false;
        event.instructions.set(trigger, call("renderOpaqueEvent", RENDER_EVENT));
        tiles.instructions.insert(cellCall("start"));
        moving.instructions.insert(call("beginMoving", "()V"));
        moving.instructions.insertBefore(queued, call("endMoving", "()V"));

        var body = new LabelNode();
        var end = new LabelNode();
        var failure = new LabelNode();
        for (var instruction : scene.instructions.toArray()) {
            if (instruction.getOpcode() == Opcodes.RETURN) scene.instructions.insertBefore(instruction, cellCall("finish"));
        }
        scene.instructions.insert(body);
        scene.instructions.add(end);
        scene.instructions.add(failure);
        scene.instructions.add(cellCall("finish"));
        scene.instructions.add(new InsnNode(Opcodes.ATHROW));
        scene.tryCatchBlocks.add(new TryCatchBlockNode(body, end, failure, null));
        return true;
    }

    private static boolean patchPart(ClassNode node) {
        var method = AsmSupport.findMethod(node, "initModel", PART_INIT);
        if (method == null) return false;
        for (var instruction : method.instructions.toArray()) {
            if (!(instruction instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETFIELD
                    || !read.owner.equals(MODEL) || !read.name.equals("renderRefCount") || !read.desc.equals("I")) continue;
            var dup = read.getPrevious();
            var one = read.getNext();
            var add = one.getNext();
            var write = add.getNext();
            if (dup.getOpcode() != Opcodes.DUP || one.getOpcode() != Opcodes.ICONST_1 || add.getOpcode() != Opcodes.IADD
                    || !(write instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.PUTFIELD
                    || !field.owner.equals(MODEL) || !field.name.equals(read.name) || !field.desc.equals(read.desc)) return false;
            method.instructions.insertBefore(dup, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/RenderPrep",
                "addModelReference", "(L" + MODEL + ";)V", false));
            for (var removed : new AbstractInsnNode[]{dup, read, one, add, write}) method.instructions.remove(removed);
            return true;
        }
        return false;
    }

    private static boolean patchDraw(ClassNode node) {
        var method = AsmSupport.findMethod(node, "drawModel", "(L" + DRAW + ";" + SLOT + ")V");
        return method != null && prefix(method, "take", "(L" + DRAW + ";" + SLOT + ")Z", 2);
    }

    private static boolean patchLights(ClassNode node) {
        var method = AsmSupport.findMethod(node, "updateLights", "()V");
        return method != null && prefix(method, "lightsDone", "(L" + MODEL + ";)Z", 1);
    }

    private static boolean prefix(MethodNode method, String target, String descriptor, int args) {
        var entry = new InsnList();
        var stock = new LabelNode();
        for (int i = 0; i < args; i++) entry.add(new VarInsnNode(Opcodes.ALOAD, i));
        entry.add(call(target, descriptor));
        entry.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        entry.add(new InsnNode(Opcodes.RETURN));
        entry.add(stock);
        method.instructions.insert(entry);
        return true;
    }

    private static boolean patchInitializer(ClassNode node) {
        var method = AsmSupport.findMethod(node, "init", "(" + SLOT + ")L" + DATA + ";");
        if (method == null) return false;
        String animation = "Lzombie/core/skinnedmodel/animation/AnimationPlayer;";
        if (AsmSupport.redirectCalls(method, "zombie/characters/IsoGameCharacter", "getAnimationPlayer", "()" + animation,
                "com/pzoptimizer/RenderPrep", "animationPlayer", "(" + CHARACTER + ")" + animation) != 1) return false;
        return AsmSupport.redirectCalls(method, TRACERS, "releaseWeaponTransform", "(" + CHARACTER + ")V",
            "com/pzoptimizer/RenderPrep", "releaseWeaponTransform", "(L" + TRACERS + ";" + CHARACTER + ")V") == 1;
    }

    private static MethodInsnNode singleCall(MethodNode method, String owner, String name, String descriptor) {
        MethodInsnNode found = null;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(owner)
                    && call.name.equals(name) && call.desc.equals(descriptor)) {
                if (found != null) return null;
                found = call;
            }
        }
        return found;
    }

    private static InsnList cellCall(String name) {
        var list = new InsnList();
        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
        list.add(call(name, CELL_ARG));
        return list;
    }

    private static MethodInsnNode call(String name, String descriptor) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, name, descriptor, false);
    }
}
