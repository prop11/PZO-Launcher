package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

final class AhriShaderUniformPatch {
    private static final String OWNER = "zombie/core/opengl/ShaderProgram";
    private static final String TABLE = "com/pzoptimizer/AhriShaderUniformTable";
    private static final String MAP = "java/util/HashMap";
    private static final String FIELD = "uniformsByName";
    private static final String FACTORY = "(Ljava/lang/String;ZZ)V";

    private AhriShaderUniformPatch() {}

    static byte[] transform(byte[] bytes, ClassLoader loader) {
        var code = new ClassNode();
        new ClassReader(bytes).accept(code, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!pinned(code, "<init>" + FACTORY, "37430422e0e4b0f9d0feb809584a2c6a46b57fd44dd0175427bf47ec2b3f2aa8")
                || !pinned(code, "onCompileSuccess()V", "b9b64d44a6a6f0ef583e77358e1b169849aaa67d159682cf4e1661c039b3fdcd")
                || !pinned(code, "getUniform(Ljava/lang/String;IZ)Lzombie/core/opengl/ShaderProgram$Uniform;",
                    "6957fcb0cf0e5f207b4c6ca3fe7110a3f4742bb178bbc5f54ed6e3207b69cfda")
                || !ownedTable(code)) {
            PZOLogger.info("[Ahri] Shader uniform table differs from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "Ahri shader uniforms", AhriShaderUniformPatch::patch);
    }

    private static boolean pinned(ClassNode node, String signature, String pin) {
        return pin.equals(DrawPlanPatch.digest(node, signature));
    }

    private static boolean ownedTable(ClassNode node) {
        // A published index is safe while the private map is only rebuilt by clear and put.
        int accesses = 0;
        for (var method : node.methods) {
            for (var instruction : method.instructions) {
                if (instruction instanceof FieldInsnNode field && field.owner.equals(OWNER) && field.name.equals(FIELD)) accesses++;
            }
        }
        return accesses == 4;
    }

    private static boolean patch(ClassNode node) {
        var constructor = AsmSupport.findMethod(node, "<init>", FACTORY);
        TypeInsnNode allocation = null;
        MethodInsnNode init = null;
        for (var instruction : constructor.instructions) {
            if (instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && type.desc.equals(MAP)) {
                allocation = type;
            } else if (instruction instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
                    && call.owner.equals(MAP) && call.name.equals("<init>")) {
                init = call;
            } else if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                    && field.owner.equals(OWNER) && field.name.equals(FIELD)) {
                break;
            }
        }
        if (allocation == null || init == null) return false;

        var link = AsmSupport.findMethod(node, "onCompileSuccess", "()V");
        for (var instruction : link.instructions) {
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals(OWNER)
                    || !call.name.equals("invokeProgramCompiledEvent") || !call.desc.equals("()V")) continue;
            var publish = new InsnList();
            publish.add(new VarInsnNode(Opcodes.ALOAD, 0));
            publish.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, FIELD, "L" + MAP + ";"));
            publish.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TABLE, "publish", "(L" + MAP + ";)V", false));
            link.instructions.insertBefore(call, publish);
            allocation.desc = TABLE;
            init.owner = TABLE;
            return true;
        }
        return false;
    }
}
