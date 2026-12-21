package com.pzoptimizer;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL14C;

/**
 * The game's blend calls while its cursor, text and UI go into Ahri's own layer. The game only cares about color there,
 * so it blends alpha with the color factors and the layer would come out too see-through. Color keeps the factors the
 * game asked for and alpha counts how much of the world is covered.
 */
public final class AhriBlend {
    private static boolean layer;
    private static int srcColor, dstColor, srcAlpha, dstAlpha;

    private AhriBlend() {}

    public static void glBlendFunc(int src, int dst) {
        if (layer) set(src, dst, src, dst);
        else GL11C.glBlendFunc(src, dst);
    }

    public static void glBlendFuncSeparate(int srcRgb, int dstRgb, int srcA, int dstA) {
        if (layer) set(srcRgb, dstRgb, srcA, dstA);
        else GL14C.glBlendFuncSeparate(srcRgb, dstRgb, srcA, dstA);
    }

    static void begin() {
        srcColor = GL11C.glGetInteger(GL14C.GL_BLEND_SRC_RGB);
        dstColor = GL11C.glGetInteger(GL14C.GL_BLEND_DST_RGB);
        srcAlpha = GL11C.glGetInteger(GL14C.GL_BLEND_SRC_ALPHA);
        dstAlpha = GL11C.glGetInteger(GL14C.GL_BLEND_DST_ALPHA);
        layer = true;
        set(srcColor, dstColor, srcAlpha, dstAlpha);
    }

    static void end() {
        if (!layer) return;
        layer = false;
        GL14C.glBlendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
    }

    private static void set(int srcRgb, int dstRgb, int srcA, int dstA) {
        srcColor = srcRgb;
        dstColor = dstRgb;
        srcAlpha = srcA;
        dstAlpha = dstA;
        if (dstRgb == GL11C.GL_ONE) {
            // Light added on top hides nothing
            GL14C.glBlendFuncSeparate(srcRgb, dstRgb, GL11C.GL_ZERO, GL11C.GL_ONE);
        } else {
            GL14C.glBlendFuncSeparate(srcRgb, dstRgb, GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        }
    }
}
