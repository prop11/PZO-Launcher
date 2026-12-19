package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

final class ChunkOpenGLBackendPatch {
    static final String COMMAND = "zombie/core/textures/TextureDraw";
    private static final String STATE = "zombie/core/sprite/GenericSpriteRenderState";
    private static final String BACKEND = "com/pzoptimizer/ChunkOpenGLBackend";
    private static final String CHUNK_METHOD = "renderInWorldMainThread";
    private static final String CHUNK_PIN = "2bd5fcd96e7874714eb185f48c226992e08360e696fad3ae6c014c15b8562b22";
    private static final String RUN_PIN = "70ece9a923d3b39948417b5f6db658106954b79eee35d50f01dfb07acb7debf5";
    private static final String RELEASE_PIN = "ebd5742ce6974a296f8e4f8574e95050ad2a65bdeba11b6b2539b599a9642309";
    static volatile boolean commandReady;

    private ChunkOpenGLBackendPatch() {}

    static byte[] transformCommand(byte[] original, byte[] bytes, ClassLoader loader) {
        ClassNode stock = read(original);
        if (!matches(stock, "run", RUN_PIN) || !matches(stock, "postRender", RELEASE_PIN)) {
            commandReady = false;
            PZOLogger.info("[ChunkOpenGLBackend] Sprite commands differ from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(bytes, loader, "chunk shader submission", ChunkOpenGLBackendPatch::patchCommand);
        commandReady = patched != null;
        return patched;
    }

    static byte[] transformChunk(byte[] bytes, ClassLoader loader) {
        if (!matches(read(bytes), CHUNK_METHOD, CHUNK_PIN)) {
            PZOLogger.info("[ChunkOpenGLBackend] Chunk submission differs from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "chunk shader command pairing", ChunkOpenGLBackendPatch::patchChunk);
    }

    private static boolean patchCommand(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "run", "()V");
        for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("zombie/core/ShaderHelper")
                    && call.name.equals("glUseProgramObjectARB") && call.desc.equals("(I)V")) {
                method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
                method.instructions.set(call, invoke("useProgram", "(IL" + COMMAND + ";)V"));
                var stock = new LabelNode();
                var release = new InsnList();
                release.add(new VarInsnNode(Opcodes.ALOAD, 0));
                release.add(invoke("releaseEnd", "(L" + COMMAND + ";)Z"));
                release.add(new JumpInsnNode(Opcodes.IFEQ, stock));
                release.add(new InsnNode(Opcodes.RETURN));
                release.add(stock);
                AsmSupport.findMethod(node, "postRender", "()V").instructions.insert(release);
                return true;
            }
        }
        return false;
    }

    private static boolean patchChunk(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, CHUNK_METHOD, "()V");
        int state = method.maxLocals++;
        int first = method.maxLocals++;
        var begin = new InsnList();
        begin.add(invoke("activeState", "()L" + STATE + ";"));
        begin.add(new InsnNode(Opcodes.DUP));
        begin.add(new VarInsnNode(Opcodes.ASTORE, state));
        begin.add(new FieldInsnNode(Opcodes.GETFIELD, STATE, "numSprites", "I"));
        begin.add(new VarInsnNode(Opcodes.ISTORE, first));
        method.instructions.insert(begin);
        for (var instruction : method.instructions.toArray()) {
            if (instruction.getOpcode() != Opcodes.RETURN) continue;
            var finish = new InsnList();
            finish.add(new VarInsnNode(Opcodes.ALOAD, state));
            finish.add(new VarInsnNode(Opcodes.ILOAD, first));
            finish.add(invoke("finishChunk", "(L" + STATE + ";I)V"));
            method.instructions.insertBefore(instruction, finish);
        }
        return true;
    }

    private static ClassNode read(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    private static boolean matches(ClassNode node, String method, String pin) {
        return pin.equals(DrawPlanPatch.digest(node, method + "()V"));
    }

    private static MethodInsnNode invoke(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, BACKEND, name, desc, false);
    }
}
