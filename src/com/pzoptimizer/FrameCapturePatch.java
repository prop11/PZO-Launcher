package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

import java.io.File;

/**
 * Frame capture trigger (renderer work, Phase 1 tooling). SpriteRenderer.pushFrameDown hands a finished frame's draw
 * list to the render thread; its head now asks frame() whether to record that list first.
 *
 * Off unless asked: every 120 frames I look for Zomboid/Lua/pzo_framecapture.txt ("frames=N label=name"). When it's
 * there it's read and deleted, and the next N frames are written to Zomboid/pzo_frames by FrameCapture.
 *
 * No game type is named here, so loading this class while SpriteRenderer is being defined is safe. FrameCapture, which
 * reads the game's types, only loads once a capture is asked for.
 */
public final class FrameCapturePatch {

    static final String TRIGGER = "pzo_framecapture.txt";

    private static int tick;
    static volatile int framesLeft;
    static volatile String label = "frame";

    private FrameCapturePatch() {}

    /** From the head of pushFrameDown: true when this frame is to be recorded. */
    public static boolean frame() {
        if (framesLeft > 0) return true;
        if (++tick < 120) return false;
        tick = 0;
        LateRetransform.check();
        try {
            File f = new File(ZomboidDir.sub("Lua"), TRIGGER);
            if (!f.isFile()) return false;
            int frames = 1;
            String name = "frame";
            for (String part : new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim().split("\\s+")) {
                if (part.startsWith("frames=")) frames = Math.max(1, Math.min(600, Integer.parseInt(part.substring(7))));
                else if (part.startsWith("label=")) name = part.substring(6).replaceAll("[^A-Za-z0-9_-]", "_");
            }
            f.delete();
            label = name;
            framesLeft = frames;
            PZOLogger.info("[FrameCapture] recording " + frames + " frame(s) as " + name);
            return true;
        } catch (Throwable t) {
            PZOLogger.warn("[FrameCapture] trigger file unreadable: " + t);
            return false;
        }
    }

    static boolean patchRenderer(ClassNode node) {
        if (!"zombie/core/SpriteRenderer".equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "pushFrameDown", "()V");
        if (m == null) return false;
        LabelNode skip = new LabelNode();
        InsnList c = new InsnList();
        c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FrameCapturePatch", "frame", "()Z", false));
        c.add(new JumpInsnNode(Opcodes.IFEQ, skip));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FrameCapture", "capture", "(Ljava/lang/Object;)V", false));
        c.add(skip);
        m.instructions.insert(c);
        return true;
    }
}
