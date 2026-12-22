package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Hooks VisibilityPolygon2$Drawer$PolygonData.draw() for AhriVisPoly on the pinned 42.23 bytecode. */
final class AhriVisPolyPatch {
    static final String POLYGON_DATA = "zombie/vispoly/VisibilityPolygon2$Drawer$PolygonData";
    static final String DISPLAY = "org/lwjglx/opengl/Display";
    private static final String PASS = "com/pzoptimizer/AhriVisPoly";
    static final String DRAW_PIN = "2e09d12d8cd321cbf07f532342ff5354e27c8786fe60aa2621e695abd8c8e6f9";

    private AhriVisPolyPatch() {}

    static byte[] transform(byte[] stock, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!DRAW_PIN.equals(DrawPlanPatch.digest(node, "draw()V"))) {
            PZOLogger.info("[Ahri] Visibility polygon pass not installed: PolygonData differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(stock, loader, "Ahri visibility polygon pass", AhriVisPolyPatch::patch);
        if (patched != null) PZOLogger.success("[PZO Agent] ASM-patched VisibilityPolygon2$Drawer$PolygonData: orphaned VAO ring (Ahri)");
        return patched;
    }

    static boolean patch(ClassNode node) {
        MethodNode draw = AsmSupport.findMethod(node, "draw", "()V");
        if (draw == null) return false;
        var head = new InsnList();
        var fallback = new LabelNode();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new FieldInsnNode(Opcodes.GETFIELD, POLYGON_DATA, "data", "Ljava/nio/FloatBuffer;"));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PASS, "draw", "(Ljava/nio/FloatBuffer;)Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, fallback));
        head.add(new InsnNode(Opcodes.RETURN));
        head.add(fallback);
        draw.instructions.insert(head);
        return true;
    }

    static boolean patchDisplay(ClassNode node) {
        int redirects = 0;
        for (MethodNode method : node.methods) {
            if (!(method.name.equals("create") || method.name.equals("destroy")) || !method.desc.equals("()V")) continue;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                        && call.owner.equals("org/lwjgl/glfw/GLFW") && call.name.equals("glfwDestroyWindow")
                        && call.desc.equals("(J)V")) {
                    call.owner = PASS;
                    call.name = "destroyWindow";
                    redirects++;
                }
            }
        }
        return redirects > 0;
    }
}
