package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

final class LookupMemoPatch {
    static final String ANIM = "zombie/core/skinnedmodel/animation/AnimationPlayer";
    static final String ECS = "zombie/characters/ecs/ECSEntity";
    static final String OBJECT = "zombie/iso/IsoObject";
    static final String SHADER = "zombie/core/rendering/ShaderPropertyBlock";
    private static final String MEMO = "com/pzoptimizer/LookupMemo";
    private static final String MAP = "Ljava/util/HashMap;";
    private static final String OBJ = "Ljava/lang/Object;";
    private static final String BONE_DESC = "(Ljava/lang/String;I)I";
    private static final String ECS_DESC = "(Ljava/lang/Class;)Lzombie/characters/ecs/ECSComponent;";
    private static final String VECTOR = "(Ljava/lang/String;Lorg/lwjgl/util/vector/Vector4f;)V";
    private static final String SCALARS = "(Ljava/lang/String;FFFF)V";

    private LookupMemoPatch() {}

    static byte[] transform(String owner, byte[] stock, byte[] current, ClassLoader loader) {
        var original = new ClassNode();
        new ClassReader(stock).accept(original, ClassReader.SKIP_DEBUG);
        boolean pinned = switch (owner) {
            case ANIM -> pinned(original, "getSkinningBoneIndex" + BONE_DESC, "23edeb00280cf34968afeed7d7f3673521dd3286f3783af9c21fdf4cb0f0c3df")
                && pinned(original, "getSkinningBoneIndices()" + MAP, "6cc29919717f4874506f7d4187df6e02d8aa7d856197ceda0ef347462959facb");
            case ECS -> pinned(original, "tryGetECSComponent" + ECS_DESC, "a6d124df45db0592e4ae8b2702d645614733de5abc13077830ab031952078da8");
            case OBJECT -> pinned(original, "getECSComponentMap()" + MAP, "4750a76c22e79e4e4545d41184761e7af2e042fffec4752841e35779e0ab0082");
            case SHADER -> pinned(original, "SetVector4" + SCALARS, "82a3c7520f7681f214abc53cadce8009bdced639c2f08e747f5e715956583630")
                && pinned(original, "SetVector4" + VECTOR, "562e02be705dcbfef74c32c4cb05ea8fd5aa39eeae7352c0d031fe3dfbf2de1d");
            default -> false;
        };
        if (!pinned) {
            PZOLogger.warn("[LookupMemo] Method pin mismatch for " + owner);
            return null;
        }
        return AsmSupport.transform(current, loader, "cached lookups in " + owner, node -> switch (owner) {
            case ANIM -> patchBone(node);
            case OBJECT -> addMemo(node);
            case ECS -> redirectLookup(AsmSupport.findMethod(node, "tryGetECSComponent", ECS_DESC),
                "get", "(" + OBJ + ")" + OBJ, "component", "(" + MAP + OBJ + OBJ + ")" + OBJ);
            case SHADER -> patchShader(node);
            default -> false;
        });
    }

    private static boolean patchBone(ClassNode node) {
        var method = AsmSupport.findMethod(node, "getSkinningBoneIndex", BONE_DESC);
        if (method == null) return false;
        method.instructions.clear();
        method.tryCatchBlocks.clear();
        if (method.localVariables != null) method.localVariables.clear();
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, ANIM, "getSkinningBoneIndices", "()" + MAP, false));
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
        method.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
        method.instructions.add(invoke("boneIndex", "(" + MAP + "Ljava/lang/String;I)I"));
        method.instructions.add(new InsnNode(Opcodes.IRETURN));
        return true;
    }

    private static boolean patchShader(ClassNode node) {
        return shaderLookup(node, SCALARS) && shaderLookup(node, VECTOR) && addMemo(node);
    }

    private static boolean shaderLookup(ClassNode node, String desc) {
        return redirectLookup(AsmSupport.findMethod(node, "SetVector4", desc),
            "getOrDefault", "(" + OBJ + OBJ + ")" + OBJ,
            "shaderParameter", "(" + MAP + OBJ + OBJ + OBJ + ")" + OBJ);
    }

    private static boolean redirectLookup(MethodNode method, String name, String desc, String helper, String helperDesc) {
        if (method == null) return false;
        MethodInsnNode target = null;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && call.owner.equals("java/util/HashMap") && call.name.equals(name) && call.desc.equals(desc)) {
                if (target != null) return false;
                target = call;
            }
        }
        if (target == null) return false;
        method.instructions.insertBefore(target, new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.set(target, invoke(helper, helperDesc));
        return true;
    }

    private static boolean addMemo(ClassNode node) {
        for (var field : node.fields) if (field.name.equals(LookupMemo.FIELD)) return false;
        node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_TRANSIENT | Opcodes.ACC_VOLATILE | Opcodes.ACC_SYNTHETIC,
            LookupMemo.FIELD, "L" + MEMO + ";", null, null));
        return true;
    }

    private static MethodInsnNode invoke(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, MEMO, name, desc, false);
    }

    private static boolean pinned(ClassNode node, String signature, String expected) {
        return expected.equals(DrawPlanPatch.digest(node, signature));
    }
}
