package com.pzoptimizer.pzoe.vp;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.IntInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/**
 * Calls from the 3D camera mod's renderer into VpFrame. These classes only load when the 3D camera mod does, so nothing here exists
 * in a game without it.
 */
public final class VpHooks {
    public static final String DRAWS = "viewpoint/render/AddonDraws", RENDERER = "viewpoint/render/WorldRenderer";
    private static final String FRAME = "Lviewpoint/render/FrameContext;";
    private static final String OWNER = "com/pzoptimizer/pzoe/vp/VpFrame";

    private VpHooks() {}

    /** Its draw points: a call at the head of each, before it looks for addons to run. */
    public static boolean patchDraws(ClassNode node) {
        String[] names = {"afterOpaque", "afterTranslucent", "afterWeather", "beforePost", "last"};
        int done = 0;
        for (int i = 0; i < names.length; i++) {
            MethodNode m = AsmSupport.findMethod(node, names[i], "(" + FRAME + ")V");
            if (m == null) continue;
            InsnList call = new InsnList();
            call.add(new VarInsnNode(Opcodes.ALOAD, 0));
            call.add(i <= 5 ? new InsnNode(Opcodes.ICONST_0 + i) : new IntInsnNode(Opcodes.BIPUSH, i));
            call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "at", "(Ljava/lang/Object;I)V", false));
            m.instructions.insert(call);
            done++;
        }
        // All five or none: the camera is taken at the last one
        return done == names.length;
    }

    public static final String SNOW = "viewpoint/render/SnowPass", BLOOD = "viewpoint/render/BloodPass";

    /** Its snow (the layer in the g-buffer and the cover pass) skips itself while PZOE's ground snow stands in. */
    public static boolean patchSnow(ClassNode node) {
        boolean a = guard(AsmSupport.findMethod(node, "layer", "(" + FRAME + ")V"), VpFrame.SNOW);
        boolean b = guard(AsmSupport.findMethod(node, "draw", "(" + FRAME + ")V"), VpFrame.SNOW);
        return a && b;
    }

    /** Its blood decals in the g-buffer skip themselves while PZOE's ground blood stands in. */
    public static boolean patchBlood(ClassNode node) {
        return guard(AsmSupport.findMethod(node, "draw", "(" + FRAME + ")V"), VpFrame.BLOOD);
    }

    public static final String WEATHER = "viewpoint/render/WeatherPass";

    /** Its puddles (which also darken wet ground) skip themselves while PZOE's puddles or wet ground stand in. */
    public static boolean patchWeather(ClassNode node) {
        return guard(AsmSupport.findMethod(node, "drawPuddles", "(" + FRAME + "Lviewpoint/render/SceneData;)V"),
            VpFrame.PUDDLES);
    }

    public static final String MUZZLE = "viewpoint/light/MuzzleFlashes";

    /** Its muzzle flash light (a round torch light for a moment) gives way while PZOE's bursts draw. */
    public static boolean patchMuzzle(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "snapshot", "(Lviewpoint/core/Frame;Lzombie/characters/IsoGameCharacter;)Z");
        if (m == null) return false;
        com.pzoptimizer.shaded.asm.tree.LabelNode go = new com.pzoptimizer.shaded.asm.tree.LabelNode();
        InsnList g = new InsnList();
        g.add(new InsnNode(Opcodes.ICONST_0 + VpFrame.BURSTS));
        g.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "skip", "(I)Z", false));
        g.add(new com.pzoptimizer.shaded.asm.tree.JumpInsnNode(Opcodes.IFEQ, go));
        g.add(new InsnNode(Opcodes.ICONST_0));
        g.add(new InsnNode(Opcodes.IRETURN));
        g.add(go);
        m.instructions.insert(g);
        return true;
    }

    // if (VpFrame.skip(feature)) return; at the head of a void method
    private static boolean guard(MethodNode m, int feature) {
        if (m == null) return false;
        com.pzoptimizer.shaded.asm.tree.LabelNode go = new com.pzoptimizer.shaded.asm.tree.LabelNode();
        InsnList g = new InsnList();
        g.add(new InsnNode(Opcodes.ICONST_0 + feature));
        g.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "skip", "(I)Z", false));
        g.add(new com.pzoptimizer.shaded.asm.tree.JumpInsnNode(Opcodes.IFEQ, go));
        g.add(new InsnNode(Opcodes.RETURN));
        g.add(go);
        m.instructions.insert(g);
        return true;
    }

    /** Right after its snow is drawn into the g-buffer, before anything reads the g-buffer to light it. */
    public static boolean patchRenderer(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "drawWorld", "()V");
        if (m == null) return false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call && call.owner.equals("viewpoint/render/SnowPass")
                && call.name.equals("draw") && call.desc.equals("(" + FRAME + ")V")) {
                InsnList hook = new InsnList();
                hook.add(new FieldInsnNode(Opcodes.GETSTATIC, RENDERER, "frame", FRAME));
                hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "gbuffer", "(Ljava/lang/Object;)V", false));
                m.instructions.insert(call, hook);
                return true;
            }
        }
        return false;
    }
}
