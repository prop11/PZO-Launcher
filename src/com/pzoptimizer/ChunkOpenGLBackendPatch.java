package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

final class ChunkOpenGLBackendPatch {
    static final String COMMAND = "zombie/core/textures/TextureDraw";
    private static final String RUN_PIN = "70ece9a923d3b39948417b5f6db658106954b79eee35d50f01dfb07acb7debf5";

    private ChunkOpenGLBackendPatch() {}

    static byte[] transformCommand(byte[] original, byte[] bytes, ClassLoader loader) {
        var stock = new ClassNode();
        new ClassReader(original).accept(stock, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!RUN_PIN.equals(DrawPlanPatch.digest(stock, "run()V"))) {
            PZOLogger.info("[ChunkOpenGLBackend] Sprite commands differ from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "sprite shader state", ChunkOpenGLBackendPatch::patchCommand);
    }

    private static boolean patchCommand(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "run", "()V");
        if (method == null) return false;
        for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("zombie/core/ShaderHelper")
                    && call.name.equals("glUseProgramObjectARB") && call.desc.equals("(I)V")) {
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "com/pzoptimizer/ChunkOpenGLBackend", "useProgram", "(I)V", false));
                return true;
            }
        }
        return false;
    }
}
