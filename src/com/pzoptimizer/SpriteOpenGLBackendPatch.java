package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

final class SpriteOpenGLBackendPatch {
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final String VBO = "zombie/core/VBO/GLVertexBufferObject";
    private static final String BACKEND = "com/pzoptimizer/SpriteOpenGLBackend";

    private SpriteOpenGLBackendPatch() {}

    static byte[] transform(byte[] bytes, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(RING) || ZombieBuddyCompat.keepClassShape(RING + "$StateRun")
                || ZombieBuddyCompat.keepClassShape(VBO)) {
            ZombieBuddyCompat.recordStandDown("SpriteOpenGLBackend", "another mod patches the sprite ring or its buffers");
            return null;
        }
        var stock = new ClassNode();
        new ClassReader(bytes).accept(stock, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!matches(stock, "create()V", "ee7ff28bb207da9061fbbb3e6b187b75d0b08fe0e4b0d20711b28cf6f53730b5")
                || !matches(stock, "next()V", "01e526816beaeab072c2bd6b3b07a937455a0f8fb4b5c487d36fa644de0b65c7")
                || !matches(stock, "render()V", "5e77eef32f1598255b12bdc4edfeae34aa62ed2906a10992941dabc520c3e1dc")) {
            PZOLogger.info("[SpriteOpenGLBackend] Sprite ring differs from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "SpriteOpenGLBackend", SpriteOpenGLBackendPatch::patch);
    }

    private static boolean patch(ClassNode node) {
        var create = AsmSupport.findMethod(node, "create", "()V");
        for (var instruction : create.instructions.toArray()) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                    && field.owner.equals(RING) && field.name.equals("bufferSize")) {
                create.instructions.insertBefore(field, call("vertexCapacity", "(J)J"));
            }
        }
        // Allocates the buffers once where the driver can; map and upload below cover the rest
        if (!PersistentSpriteVboAsm.patchRingBuffer(node)) return false;
        var draw = AsmSupport.findMethod(node, "drawElements", "(IIII)V");
        if (draw == null) return false;
        var kept = new LabelNode();
        var skip = new InsnList();
        skip.add(new FieldInsnNode(Opcodes.GETSTATIC, BACKEND, "skipDraws", "Z"));
        skip.add(new JumpInsnNode(Opcodes.IFEQ, kept));
        skip.add(new InsnNode(Opcodes.RETURN));
        skip.add(kept);
        draw.instructions.insert(skip);
        replaceBufferCalls(AsmSupport.findMethod(node, "next", "()V"), true);
        replaceBufferCalls(AsmSupport.findMethod(node, "render", "()V"), false);
        return true;
    }

    private static boolean matches(ClassNode node, String method, String hash) {
        return hash.equals(DrawPlanPatch.digest(node, method));
    }

    private static void replaceBufferCalls(MethodNode method, boolean mapping) {
        boolean indices = false;
        for (var instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode invoke) || !invoke.owner.equals(VBO)
                    || !invoke.name.equals(mapping ? "map" : "unmap")) continue;
            var args = new InsnList();
            field(args, indices ? "indicesBytes" : "verticesBytes", "[Ljava/nio/ByteBuffer;");
            field(args, "sequence", "I");
            args.add(new InsnNode(Opcodes.AALOAD));
            if (mapping) {
                field(args, indices ? "indexBufferSize" : "bufferSize", "J");
                args.add(call("map", "(L" + VBO + ";Ljava/nio/ByteBuffer;J)Ljava/nio/ByteBuffer;"));
            } else {
                field(args, indices ? "currentIndices" : "currentVertices",
                    indices ? "Ljava/nio/ShortBuffer;" : "Ljava/nio/FloatBuffer;");
                args.add(new InsnNode(indices ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
                args.add(call("upload", "(L" + VBO + ";Ljava/nio/ByteBuffer;Ljava/nio/Buffer;Z)Z"));
            }
            method.instructions.insertBefore(invoke, args);
            method.instructions.remove(invoke);
            indices = true;
        }
    }

    private static void field(InsnList instructions, String name, String type) {
        instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        instructions.add(new FieldInsnNode(Opcodes.GETFIELD, RING, name, type));
    }

    private static MethodInsnNode call(String name, String type) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, BACKEND, name, type, false);
    }
}
