package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

/**
 * Flushes GL before each body sprite DeadBodyAtlas draws, on Intel integrated graphics only.
 *
 * Intel's old Windows driver (ig9icd64) doesn't check for room before one of the commands glClear writes. When its 64 KB
 * command buffer is exactly full, it writes past the end and the game dies. A lot of bodies drawn in one frame can hit
 * that, and a flush hands over what's queued so the clear shouldn't land on a full buffer.
 */
public final class BodySpriteFlush {

    // Render thread only. Null until the first body sprite, when there's a context to ask
    private static Boolean needed;

    private BodySpriteFlush() {}

    public static void beforeBody() {
        if (needed == null) {
            needed = PersistentSpriteVbo.intelIntegrated();
            if (needed) PZOLogger.info("[BodySpriteFlush] Intel integrated graphics: GL flushed before each body sprite");
        }
        if (needed) org.lwjgl.opengl.GL11C.glFlush();
    }

    /** RenderJob.render: right before it binds and clears its buffer, so finished jobs don't flush. */
    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "render", "()V");
        if (m == null) return false;
        MethodInsnNode start = null;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof MethodInsnNode call && call.owner.equals("zombie/core/textures/TextureFBO")
                    && call.name.equals("startDrawing") && call.desc.equals("(ZZ)V")) {
                if (start != null) return false;
                start = call;
            }
        }
        if (start == null) return false;
        m.instructions.insertBefore(start, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/BodySpriteFlush", "beforeBody", "()V", false));
        return true;
    }
}
