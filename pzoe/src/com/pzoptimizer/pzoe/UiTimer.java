package com.pzoptimizer.pzoe;

import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

/**
 * Debug only: CPU time the game spends building the UI each frame (UIManager.render, which runs
 * every window's Lua prerender/render). Logs average and worst frame to pzo_engine.log every
 * 600 frames when the game runs with -debug, tagged with whether the PZOE interface was on.
 */
public final class UiTimer {
    static final String TARGET = "zombie/ui/UIManager";
    private static final String HOOK = "com/pzoptimizer/pzoe/UiTimer";
    private static final int WINDOW = 600;

    private static long start, total, worst;
    private static int frames;
    private static boolean lastSkin;

    private UiTimer() {}

    static boolean patch(ClassNode type) {
        for (MethodNode method : type.methods) {
            if (!"render".equals(method.name) || !"()V".equals(method.desc)
                || (method.access & Opcodes.ACC_STATIC) == 0) continue;
            method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "begin", "()V", false));
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn instanceof InsnNode && insn.getOpcode() == Opcodes.RETURN) {
                    method.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "end", "()V", false));
                }
            }
            return true;
        }
        return false;
    }

    public static void begin() {
        start = System.nanoTime();
    }

    public static void end() {
        if (!zombie.core.Core.debug) return;
        long took = System.nanoTime() - start;
        boolean skin = GameHud.enabled;
        if (skin != lastSkin) {
            total = worst = 0;
            frames = 0;
            lastSkin = skin;
        }
        total += took;
        if (took > worst) worst = took;
        if (++frames >= WINDOW) {
            PZOLogger.info(String.format("[PZOE UI] %s interface: UI build %.3f ms/frame avg, %.3f ms worst (%d frames)",
                skin ? "PZOE" : "vanilla", total / 1e6 / frames, worst / 1e6, frames));
            total = worst = 0;
            frames = 0;
        }
    }
}
