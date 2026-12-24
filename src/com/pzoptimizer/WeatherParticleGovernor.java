package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import org.lwjgl.opengl.GL11;
import zombie.core.ShaderHelper;

/** Weather drawing must restore the live GL program even if a mod bypassed ShaderHelper. */
public final class WeatherParticleGovernor {

    public static volatile boolean active = true;

    private static final VarHandle CURRENTLY_BOUND;

    static {
        VarHandle vh = null;
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            vh = MethodHandles.privateLookupIn(ShaderHelper.class, l).findStaticVarHandle(ShaderHelper.class, "currentlyBound", int.class);
        } catch (Throwable ignored) {
            vh = null;
        }
        CURRENTLY_BOUND = vh;
    }

    private WeatherParticleGovernor() {}

    public static int getLiveProgram(int param) {
        int live = GL11.glGetInteger(param);
        if (active && param == 35725 && CURRENTLY_BOUND != null) {
            int tracked = (int) CURRENTLY_BOUND.get();
            if (tracked != live) ShaderHelper.forgetCurrentlyBound();
        }
        return live;
    }

    /** Transformer for WeatherParticleDrawer: validate the program shadow while querying live GL. */
    public static boolean patchDrawer(ClassNode node) {
        MethodNode render = AsmSupport.findMethod(node, "render", "()V");
        if (render == null) return false;
        boolean changed = false;
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                    && "org/lwjgl/opengl/GL11".equals(mi.owner)
                    && "glGetInteger".equals(mi.name)
                    && "(I)I".equals(mi.desc)) {
                mi.owner = "com/pzoptimizer/WeatherParticleGovernor";
                mi.name = "getLiveProgram";
                changed = true;
            }
        }
        return changed;
    }
}
