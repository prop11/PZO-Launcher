package com.pzoptimizer;

import java.util.Arrays;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Render-thread OpenGL state tracker shared by Ahri's Stage 3 world passes.
 *
 * Skips redundant GL state calls inside stretches owned end-to-end by Ahri. At every handover
 * to stock commands, mod drawers, or other PZO passes, invalidate() marks every field unknown
 * so Ahri never assumes GL state across code it does not control.
 */
public final class AhriGlState {
    private static final int UNKNOWN = -1;
    private static final int MAX_UNITS = 16;

    private static GLCapabilities context;
    private static int program = UNKNOWN;
    private static int vao = UNKNOWN;
    private static int activeUnit = UNKNOWN;
    private static final int[] tex2D = new int[MAX_UNITS];
    private static int depthTest = UNKNOWN;
    private static int depthMask = UNKNOWN;
    private static int depthFunc = UNKNOWN;
    private static int blend = UNKNOWN;
    private static int blendSrcRgb = UNKNOWN, blendDstRgb = UNKNOWN, blendSrcA = UNKNOWN, blendDstA = UNKNOWN;
    private static int blendEq = UNKNOWN;

    static volatile long glCallsIssued, glCallsSaved, handovers;

    static {
        Arrays.fill(tex2D, UNKNOWN);
    }

    private AhriGlState() {}

    /** Handover barrier: mark all tracked GL state unknown before or after non-Ahri drawing. */
    public static void invalidate() {
        program = UNKNOWN;
        vao = UNKNOWN;
        activeUnit = UNKNOWN;
        Arrays.fill(tex2D, UNKNOWN);
        depthTest = UNKNOWN;
        depthMask = UNKNOWN;
        depthFunc = UNKNOWN;
        blend = UNKNOWN;
        blendSrcRgb = UNKNOWN;
        blendDstRgb = UNKNOWN;
        blendSrcA = UNKNOWN;
        blendDstA = UNKNOWN;
        blendEq = UNKNOWN;
        handovers++;
    }

    private static void checkContext() {
        GLCapabilities now = GL.getCapabilities();
        if (now != context) {
            context = now;
            invalidate();
        }
    }

    public static void useProgram(int id) {
        checkContext();
        if (program == id) {
            glCallsSaved++;
            return;
        }
        GL20C.glUseProgram(id);
        program = id;
        glCallsIssued++;
    }

    public static void bindVertexArray(int id) {
        checkContext();
        if (vao == id) {
            glCallsSaved++;
            return;
        }
        GL30C.glBindVertexArray(id);
        vao = id;
        glCallsIssued++;
    }

    public static void activeTexture(int unit) {
        checkContext();
        if (activeUnit == unit) {
            glCallsSaved++;
            return;
        }
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
        activeUnit = unit;
        glCallsIssued++;
    }

    public static void bindTexture2D(int unit, int textureId) {
        checkContext();
        if (unit >= 0 && unit < MAX_UNITS && tex2D[unit] == textureId) {
            glCallsSaved++;
            return;
        }
        activeTexture(unit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, textureId);
        if (unit >= 0 && unit < MAX_UNITS) tex2D[unit] = textureId;
        glCallsIssued++;
    }

    public static void depthTest(boolean enabled) {
        checkContext();
        int v = enabled ? 1 : 0;
        if (depthTest == v) {
            glCallsSaved++;
            return;
        }
        if (enabled) GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        else GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        depthTest = v;
        glCallsIssued++;
    }

    public static void depthMask(boolean enabled) {
        checkContext();
        int v = enabled ? 1 : 0;
        if (depthMask == v) {
            glCallsSaved++;
            return;
        }
        GL11C.glDepthMask(enabled);
        depthMask = v;
        glCallsIssued++;
    }

    public static void depthFunc(int func) {
        checkContext();
        if (depthFunc == func) {
            glCallsSaved++;
            return;
        }
        GL11C.glDepthFunc(func);
        depthFunc = func;
        glCallsIssued++;
    }

    public static void blend(boolean enabled) {
        checkContext();
        int v = enabled ? 1 : 0;
        if (blend == v) {
            glCallsSaved++;
            return;
        }
        if (enabled) GL11C.glEnable(GL11C.GL_BLEND);
        else GL11C.glDisable(GL11C.GL_BLEND);
        blend = v;
        glCallsIssued++;
    }

    public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        checkContext();
        if (blendSrcRgb == srcRgb && blendDstRgb == dstRgb && blendSrcA == srcAlpha && blendDstA == dstAlpha) {
            glCallsSaved++;
            return;
        }
        GL14C.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        blendSrcRgb = srcRgb;
        blendDstRgb = dstRgb;
        blendSrcA = srcAlpha;
        blendDstA = dstAlpha;
        glCallsIssued++;
    }

    public static void blendEquation(int mode) {
        checkContext();
        if (blendEq == mode) {
            glCallsSaved++;
            return;
        }
        GL14C.glBlendEquation(mode);
        blendEq = mode;
        glCallsIssued++;
    }

    static String diagnosticJson() {
        return "{\"issued\": " + glCallsIssued + ", \"saved\": " + glCallsSaved + ", \"handovers\": " + handovers + "}";
    }
}
