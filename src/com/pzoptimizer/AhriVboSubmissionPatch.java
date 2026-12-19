package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.io.IOException;

final class AhriVboSubmissionPatch {
    private static final String OWNER = "zombie/core/opengl/VBORenderer";
    private static final String RUN = OWNER + "$Run";
    private static final String COMMANDS = OWNER + "Commands";
    private static final String VBO = "zombie/core/VBO/GLVertexBufferObject";
    private static final String BACKEND = "com/pzoptimizer/AhriVboSubmission";
    private static final String DRAW = "(IIIIIJ)V";

    private AhriVboSubmissionPatch() {}

    static byte[] transform(byte[] bytes, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(OWNER) || ZombieBuddyCompat.keepClassShape(RUN)
                || ZombieBuddyCompat.keepClassShape(COMMANDS) || ZombieBuddyCompat.keepClassShape(VBO)) {
            ZombieBuddyCompat.recordStandDown("Ahri VBO submission", "another mod patches the VBO queue or its buffers");
            return null;
        }
        var renderer = read(new ClassReader(bytes));
        if (!matches(renderer, "flush()V", "802464bdd21daae800f3e0d8aaacff600615b346ea5a41c69b788ce5d6cadc5d")
                || !matches(renderer, "renderRun(L" + RUN + ";)V", "f4f08e15e18ca396579667aa76f902fb3b9ab955af13be13ee250d54db100132")
                || !matches(renderer, "renderNextRun()V", "da0ba166dbe83fdcb7ebf9c3a0b829a7f84668f7251f765570f20e4cfc807cbd")
                || !stockCommands(loader)) {
            PZOLogger.info("[Ahri] VBO queue differs from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "Ahri VBO submission", AhriVboSubmissionPatch::patch);
    }

    private static boolean stockCommands(ClassLoader loader) {
        try (var input = loader.getResourceAsStream(COMMANDS + ".class")) {
            if (input == null) return false;
            var commands = read(new ClassReader(input));
            return matches(commands, "invoke()V", "24a59e71b209b397ae5c294e0460a2a0ccbf2ddccb225a60ba28015d1d46c832")
                && matches(commands, "invokeCommand(S)V", "3b939a3d5c9e83c310b82cb6c5c480e22951af5e2a8a47f79aa4714774d60e67");
        } catch (IOException failure) {
            return false;
        }
    }

    private static boolean patch(ClassNode node) {
        var flush = AsmSupport.findMethod(node, "flush", "()V");
        MethodInsnNode upload = null;
        MethodInsnNode empty = null;
        MethodInsnNode drawBatch = null;
        for (var instruction : flush.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(VBO) && call.name.equals("bufferData")
                    && call.getPrevious() instanceof FieldInsnNode field && field.name.equals("indices")) {
                upload = call;
            } else if (call.owner.equals(COMMANDS) && call.name.equals("invoke")) {
                if (upload == null) empty = call;
                else drawBatch = call;
            }
        }
        if (upload == null || empty == null || drawBatch == null) return false;
        var run = AsmSupport.findMethod(node, "renderRun", "(L" + RUN + ";)V");
        for (var instruction : run.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals("org/lwjgl/opengl/GL12")
                    || !call.name.equals("glDrawRangeElements") || !call.desc.equals(DRAW)) continue;
            run.instructions.set(call, backend("draw", DRAW));
            flush.instructions.set(upload, new InsnNode(Opcodes.POP2));
            flush.instructions.set(empty, backend("submitEmpty", "(L" + COMMANDS + ";)V"));
            var arguments = new InsnList();
            field(arguments, "ibo", "L" + VBO + ";");
            field(arguments, "indices", "Ljava/nio/ByteBuffer;");
            field(arguments, "runs", "Ljava/util/ArrayList;");
            field(arguments, "runInProgress", "L" + RUN + ";");
            flush.instructions.insertBefore(drawBatch, arguments);
            flush.instructions.set(drawBatch, backend("submit",
                "(L" + COMMANDS + ";L" + VBO + ";Ljava/nio/ByteBuffer;Ljava/util/ArrayList;Ljava/lang/Object;)V"));
            return true;
        }
        return false;
    }

    private static MethodInsnNode backend(String method, String descriptor) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, BACKEND, method, descriptor, false);
    }

    private static void field(InsnList instructions, String name, String type) {
        instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        instructions.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, name, type));
    }

    private static ClassNode read(ClassReader reader) {
        var node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    private static boolean matches(ClassNode node, String method, String hash) {
        return hash.equals(DrawPlanPatch.digest(node, method));
    }
}
