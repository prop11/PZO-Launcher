package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.Type;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TypeInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.HashMap;
import java.util.Map;

/**
 * The class rewrites for BoneBatch and PerThreadScratch. Kept apart from them on purpose: these run while
 * AnimationPlayer, HelperFunctions or the scheduler is being defined, and this class touches no game types, so
 * loading it can't drag in a class I'm halfway through rewriting.
 */
final class AnimationThreadingPatches {

    // Slot numbers are handed out at class-load time, on whatever thread loads the class
    private static final Map<String, Integer> slots = new HashMap<>();

    private AnimationThreadingPatches() {}


    private static final String AP = "zombie/core/skinnedmodel/animation/AnimationPlayer";
    private static final String ME = "com/pzoptimizer/BoneBatch";

    static boolean patchAnimationPlayer(ClassNode node) {
        MethodNode standard = AsmSupport.findMethod(node, "updateAnimation_StandardAnimation", "(F)V");
        MethodNode bones = AsmSupport.findMethod(node, "updateMultiTrackBoneTransformsInternal", "(F)V");
        if (standard == null || bones == null) return false;
        for (String[] m : new String[][] {{"updateLayerBlendWeightings", "()V"}, {"DoAngles", "(F)V"},
                {"calculateDeferredMovement", "()V"}, {"isReady", "()Z"}, {"updateTwistBone", "()V"},
                {"applyBoneReParenting", "()V"}, {"updateModelTransforms", "()V"}, {"UpdateSkinTransforms", "()V"}}) {
            if (AsmSupport.findMethod(node, m[0], m[1]) == null) return false;
        }

        // The bone pass's blend-weight call goes through BoneBatch, which skips it for a queued player (the game thread
        // already did it). No new members, see BoneBatch. No stock call to find means another agent handed back
        // already-patched bytes, so give up on the whole patch.
        int redirected = 0;
        for (AbstractInsnNode insn = bones.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && "updateLayerBlendWeightings".equals(mi.name) && AP.equals(mi.owner)
                    && "()V".equals(mi.desc) && mi.getOpcode() != Opcodes.INVOKESTATIC) {
                MethodInsnNode call = new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "blendWeightings", "(Ljava/lang/Object;)V", false);
                bones.instructions.set(mi, call);
                insn = call;
                redirected++;
            }
        }
        if (redirected != 1) return false;

        InsnList pre = new InsnList();
        LabelNode stock = new LabelNode();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.FLOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "tryDefer", "(Ljava/lang/Object;F)Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(new InsnNode(Opcodes.RETURN));
        pre.add(stock);
        standard.instructions.insert(pre);

        int cancels = 0;
        for (MethodNode m : node.methods) {
            boolean lifecycle = ("reset".equals(m.name) && "()V".equals(m.desc)) || ("onReleased".equals(m.name) && "()V".equals(m.desc))
                || ("setModel".equals(m.name) && m.desc.startsWith("(Lzombie/core/skinnedmodel/model/Model;)"));
            if (!lifecycle || (m.access & Opcodes.ACC_STATIC) != 0) continue;
            InsnList cancel = new InsnList();
            cancel.add(new VarInsnNode(Opcodes.ALOAD, 0));
            cancel.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "cancel", "(Ljava/lang/Object;)V", false));
            m.instructions.insert(cancel);
            cancels++;
        }
        if (cancels < 2) return false;

        if (LaunchOptimization.bakedPosesEnabled()) {
            MethodNode update = AsmSupport.findMethod(node, "Update", "(F)V");
            if (update == null) return false;
            InsnList begin = new InsnList();
            begin.add(new VarInsnNode(Opcodes.ALOAD, 0));
            begin.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "beginAnimationUpdate", "(Ljava/lang/Object;)V", false));
            update.instructions.insert(begin);
        }
        if (LaunchOptimization.ZOMBIE_ANIMATION_LOD.enabled() || LaunchOptimization.bakedPosesEnabled()) patchPoseReaders(node);

        return redirectScratch(node, AP + "$L_");
    }

    // The material palette can use the held pose. Other main-thread readers include combat hit tests.
    private static void patchPoseReaders(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (!method.name.equals("getModelTransformAt") && !method.name.equals("getBoneTransformAt")
                    && !method.name.equals("getBoneModelTransform") && !method.name.equals("getBoneTransform")
                    && !method.name.equals("getBone") && !method.name.equals("getSkinTransforms")) continue;
            if ((method.access & Opcodes.ACC_STATIC) != 0) continue;
            InsnList refresh = new InsnList();
            refresh.add(new VarInsnNode(Opcodes.ALOAD, 0));
            refresh.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "refreshHeldPose", "(Ljava/lang/Object;)V", false));
            method.instructions.insert(refresh);
        }
    }

    /** MovingObjectUpdateScheduler.postupdate: begin() first, flush() before every return. */
    static boolean patchScheduler(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "postupdate", "()V");
        if (m == null) return false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                m.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "flush", "()V", false));
            }
        }
        m.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, ME, "begin", "()V", false));
        return true;
    }

    private static synchronized int slotFor(String key) {
        Integer s = slots.get(key);
        if (s == null) {
            s = slots.size();
            if (s >= PerThreadScratch.MAX_SLOTS) return -1;
            slots.put(key, s);
        }
        return s;
    }

    /** Routes every GETSTATIC of an object field on one of the given holder-class prefixes through get(). */
    static boolean redirectScratch(ClassNode node, String holderPrefix) {
        int redirected = 0;
        for (MethodNode m : node.methods) {
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() != Opcodes.GETSTATIC) continue;
                FieldInsnNode f = (FieldInsnNode) insn;
                if (!f.owner.startsWith(holderPrefix) || f.desc.charAt(0) != 'L') continue;
                int slot = slotFor(f.owner + "." + f.name);
                if (slot < 0) return false;
                InsnList after = new InsnList();
                after.add(new LdcInsnNode(slot));
                after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/PerThreadScratch", "get",
                    "(Ljava/lang/Object;I)Ljava/lang/Object;", false));
                after.add(new TypeInsnNode(Opcodes.CHECKCAST, Type.getType(f.desc).getInternalName()));
                m.instructions.insert(insn, after);
                redirected++;
            }
        }
        return redirected > 0;
    }

    /** HelperFunctions.getMatrix()/returnMatrix(Matrix4f): a worker uses its own stack instead of the locked one. */
    static boolean patchHelperFunctions(ClassNode node) {
        MethodNode get = AsmSupport.findMethod(node, "getMatrix", "()Lorg/lwjgl/util/vector/Matrix4f;");
        MethodNode ret = AsmSupport.findMethod(node, "returnMatrix", "(Lorg/lwjgl/util/vector/Matrix4f;)V");
        if (get == null || ret == null) return false;

        InsnList g = new InsnList();
        LabelNode stockGet = new LabelNode();
        g.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/PerThreadScratch", "workerMatrix", "()Ljava/lang/Object;", false));
        g.add(new InsnNode(Opcodes.DUP));
        g.add(new JumpInsnNode(Opcodes.IFNULL, stockGet));
        g.add(new TypeInsnNode(Opcodes.CHECKCAST, "org/lwjgl/util/vector/Matrix4f"));
        g.add(new InsnNode(Opcodes.ARETURN));
        g.add(stockGet);
        g.add(new InsnNode(Opcodes.POP));
        get.instructions.insert(g);

        InsnList r = new InsnList();
        LabelNode stockRet = new LabelNode();
        r.add(new VarInsnNode(Opcodes.ALOAD, 0));
        r.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/PerThreadScratch", "returnWorkerMatrix", "(Ljava/lang/Object;)Z", false));
        r.add(new JumpInsnNode(Opcodes.IFEQ, stockRet));
        r.add(new InsnNode(Opcodes.RETURN));
        r.add(stockRet);
        ret.instructions.insert(r);
        return true;
    }
}
