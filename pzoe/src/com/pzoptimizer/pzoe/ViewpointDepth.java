package com.pzoptimizer.pzoe;

import com.pzoptimizer.pzoe.vp.VpFrame;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * The 3D camera mod's depth as the screen pass reads scene depth (PZOSceneDepth, PZOSmokeSceneDepth on SceneDepth.UNIT):
 * nearer is smaller, about SQUARE a square, 1 where there's nothing. Its own buffer holds perspective depth, which
 * the screen effects' fades (in squares) can't use, so it's turned into view distance once a frame, at the 3D camera mod's
 * last draw point, into a float texture the size of the game's offscreen image.
 */
final class ViewpointDepth implements VpFrame.Pass {
    // The iso depth step of one square; the screen shaders' fades are tuned to it
    static final float SQUARE = 0.0014f;
    // The shaders treat depth under 0.002 as empty
    static final float FLOOR = 0.003f;

    private static final String VS = "#version 330\nout vec2 uv;\nvoid main() {\n"
        + "    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
        + "    uv = p;\n    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n}\n";
    private static final String FS = "#version 330\nuniform sampler2D Depth;\nuniform vec3 Range;\nin vec2 uv;\nout vec4 o;\n"
        + "void main() {\n    float d = texture(Depth, uv).r;\n"
        + "    if (d >= 1.0) { o = vec4(1.0); return; }\n"
        + "    float z = d * 2.0 - 1.0;\n"
        + "    float lin = 2.0 * Range.x * Range.y / (Range.y + Range.x - z * (Range.y - Range.x));\n"
        + "    o = vec4(min(" + FLOOR + " + lin * Range.z, 0.9998));\n}\n";

    static volatile long askedNanos;
    private static int program, locDepth, locRange, texture, fbo, vao, texW, texH;
    private static long drawnFrame = -1;
    private static boolean failed;

    /** The texture for this frame, or 0. Render thread. */
    static int texture(VpFrame.Cam cam) {
        return cam != null && drawnFrame == cam.frame ? texture : 0;
    }

    /** A point's depth in the same units. */
    static float depthOf(float viewDistance) {
        return Math.min(0.9998f, FLOOR + viewDistance * SQUARE);
    }

    @Override
    public void draw(VpFrame.Cam cam, int point) {
        if (point != VpFrame.FINAL || failed || !GlSupport.modern() || cam.depthTex == 0) return;
        if (System.nanoTime() - askedNanos > 1_000_000_000L || !ViewpointView.own()) return;
        var offscreen = zombie.core.Core.getInstance().getOffscreenBuffer();
        if (offscreen == null || offscreen.getTexture() == null) return;
        int w = offscreen.getTexture().getWidthHW(), h = offscreen.getTexture().getHeightHW();
        try {
            if (program == 0) {
                program = PzoeShaders.program(VS, FS, "PZOE Viewpoint depth");
                if (program == 0) throw new IllegalStateException("program did not build");
                locDepth = GL20.glGetUniformLocation(program, "Depth");
                locRange = GL20.glGetUniformLocation(program, "Range");
                vao = GL30.glGenVertexArrays();
            }
            if (texture == 0 || w != texW || h != texH) size(w, h);
            int prevProgram = GlGet.integer(GL20.GL_CURRENT_PROGRAM);
            int prevVao = GlGet.integer(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevActive = GlGet.integer(GL13.GL_ACTIVE_TEXTURE);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
            GL11.glViewport(cam.viewport[0], cam.viewport[1], cam.viewport[2], cam.viewport[3]);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            GL20.glUseProgram(program);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            int prevTex = GlGet.integer(GL11.GL_TEXTURE_BINDING_2D);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, cam.depthTex);
            GL20.glUniform1i(locDepth, 0);
            GL20.glUniform3f(locRange, VpFrame.NEAR, VpFrame.FAR, SQUARE);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GL30.glBindVertexArray(prevVao);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
            GL20.glUseProgram(prevProgram);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, cam.outputFbo);
            GL11.glViewport(cam.viewport[0], cam.viewport[1], cam.viewport[2], cam.viewport[3]);
            drawnFrame = cam.frame;
        } catch (Throwable t) {
            failed = true;
            com.pzoptimizer.PZOLogger.warn("[PZOE] Viewpoint depth for screen effects unavailable: " + t);
        }
    }

    private static void size(int w, int h) {
        if (texture == 0) {
            texture = GL11.glGenTextures();
            fbo = GL30.glGenFramebuffers();
        }
        int prevTex = GlGet.integer(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, w, h, 0, GL11.GL_RED, GL11.GL_FLOAT, (java.nio.ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL13.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL13.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        int prevFbo = GlGet.integer(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture, 0);
        GL11.glClearColor(1f, 1f, 1f, 1f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevFbo);
        texW = w;
        texH = h;
    }
}
