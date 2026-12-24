package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import zombie.core.SceneShaderStore;
import zombie.core.ShaderHelper;

public final class ChunkOpenGLBackend {
    private static final VarHandle TRACKED = trackedProgram();

    private ChunkOpenGLBackend() {}

    private static VarHandle trackedProgram() {
        try {
            return MethodHandles.privateLookupIn(ShaderHelper.class, MethodHandles.lookup())
                .findStaticVarHandle(ShaderHelper.class, "currentlyBound", int.class);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    public static void useProgram(int program) {
        int wanted = program == 0 ? SceneShaderStore.defaultShaderId : program;
        // Raw glUseProgram calls can leave the game's shadow value stale. Verify a skipped bind against GL.
        if (TRACKED == null || ((int) TRACKED.get() == wanted
                && GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != wanted)) {
            ShaderHelper.forgetCurrentlyBound();
        }
        ShaderHelper.glUseProgramObjectARB(program);
    }
}
