package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/**
 * Rewrites AnimationPlayer$SkinTransformData.checkBoneMap so the bone map comes from BoneMapCache (JVM_BoneMapCache).
 *
 * Stock keeps the map per SkinTransformData and rebuilds it (one HashMap lookup by bone name per bone) whenever the
 * animated skeleton differs from last time. resetSkinTransforms hands the pooled SkinTransformData out again in a
 * different order after every animation update, so in practice each worn item rebuilt its map nearly every frame: 3% of
 * the game thread in a horde. New body, same effect on the fields:
 *
 *   if (animPlayerSkinningData != arg) {
 *       animPlayerSkinningData = arg;
 *       boneMap = BoneMapCache.fill(boneMap, skinnedTo, arg);
 *   }
 *
 * No game type is named here, so loading this class while the target is being defined is safe.
 */
public final class BoneMapCachePatch {

    static final String OWNER = "zombie/core/skinnedmodel/animation/AnimationPlayer$SkinTransformData";
    private static final String SD = "Lzombie/core/skinnedmodel/model/SkinningData;";

    // Set once the rewrite went in (LateRetransform checks it)
    static volatile boolean applied;

    private BoneMapCachePatch() {}

    private static boolean hasField(ClassNode node, String name, String desc) {
        for (FieldNode f : node.fields) {
            if (f.name.equals(name) && f.desc.equals(desc) && (f.access & Opcodes.ACC_STATIC) == 0) return true;
        }
        return false;
    }

    static boolean patch(ClassNode node) {
        if (!OWNER.equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "checkBoneMap", "(" + SD + ")V");
        if (m == null || !hasField(node, "animPlayerSkinningData", SD) || !hasField(node, "skinnedTo", SD)
                || !hasField(node, "boneMap", "[I")) return false;
        LabelNode done = new LabelNode();
        InsnList c = new InsnList();
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "animPlayerSkinningData", SD));
        c.add(new VarInsnNode(Opcodes.ALOAD, 1));
        c.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, done));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new VarInsnNode(Opcodes.ALOAD, 1));
        c.add(new FieldInsnNode(Opcodes.PUTFIELD, OWNER, "animPlayerSkinningData", SD));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "boneMap", "[I"));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "skinnedTo", SD));
        c.add(new VarInsnNode(Opcodes.ALOAD, 1));
        c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/BoneMapCache", "fill",
            "([ILjava/lang/Object;Ljava/lang/Object;)[I", false));
        c.add(new FieldInsnNode(Opcodes.PUTFIELD, OWNER, "boneMap", "[I"));
        c.add(done);
        c.add(new InsnNode(Opcodes.RETURN));
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        if (m.localVariables != null) m.localVariables.clear();
        m.instructions.add(c);
        return true;
    }
}
