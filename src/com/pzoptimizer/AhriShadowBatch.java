package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import zombie.IndieGL;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.opengl.VBORenderer;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.iso.PlayerCamera;

/**
 * Stage 3 world pass: batches all shadows in FBORenderShadows.render() into a single base model-view matrix and
 * one VBORenderer run per consecutive texture instead of one matrix push, one run, and one dead getDepthValueAt()
 * per shadow.
 */
public final class AhriShadowBatch {
    private static final int MODEL_VIEW = 5888;
    private static final float SHADOW_Y_OFFSET = -0.71999997f;
    private static final float Z_SCALE = 2.44949f;
    private static volatile boolean failed;
    private static boolean announced;
    static volatile long shadowsBatched, runsEmitted, runsSaved;

    private AhriShadowBatch() {}

    /** Replaces FBORenderShadows.render(ArrayList) when active. Returns false to run stock. */
    public static boolean render(ArrayList<?> shadows) {
        if (failed || shadows == null || AhriBenchSwitches.stockWorld
                || ViewpointStanddownGovernor.ownViewNow() || !Access.READY) {
            return false;
        }
        Core core = Core.getInstance();
        boolean pushedProj = false;
        boolean pushedMv = false;
        boolean runOpen = false;
        VBORenderer vbor = VBORenderer.getInstance();
        try {
            SpriteRenderState renderState = SpriteRenderer.instance.getRenderingState();
            PlayerCamera camera = renderState.playerCamera[renderState.playerIndex];
            float rcx = camera.rightClickX;
            float rcy = camera.rightClickY;
            float tox = camera.getTOffX();
            float toy = camera.getTOffY();
            float defx = camera.deferedX;
            float defy = camera.deferedY;
            float playerX = core.floatParamMap.get(0);
            float playerY = core.floatParamMap.get(1);
            float playerZ = core.floatParamMap.get(2);
            float cx = playerX - camera.XToIso(-tox - rcx, -toy - rcy, 0f) + defx;
            float cy = playerY - camera.YToIso(-tox - rcx, -toy - rcy, 0f) + defy;

            double screenWidth = camera.offscreenWidth / 1920.0f;
            double screenHeight = camera.offscreenHeight / 1920.0f;
            Matrix4f projection = core.projectionMatrixStack.alloc();
            projection.setOrtho(-((float) screenWidth) / 2.0f, (float) screenWidth / 2.0f,
                -((float) screenHeight) / 2.0f, (float) screenHeight / 2.0f, -10.0f, 10.0f);
            core.projectionMatrixStack.push(projection);
            pushedProj = true;

            AhriGlState.invalidate();
            AhriGlState.depthTest(true);
            AhriGlState.depthFunc(GL11.GL_LEQUAL);
            AhriGlState.depthMask(false);
            IndieGL.glDefaultBlendFuncA();

            int count = shadows.size();
            if (count > 0) {
                Matrix4f base = core.modelViewMatrixStack.alloc();
                base.scaling(Core.scale);
                base.scale(1.0f);
                base.rotate((float) (Math.PI / 6.0), 1.0f, 0.0f, 0.0f);
                base.rotate((float) (Math.PI * 3.0 / 4.0), 0.0f, 1.0f, 0.0f);
                vbor.cmdPushAndLoadMatrix(MODEL_VIEW, base);
                pushedMv = true;

                TextureID currentTex = null;
                int runs = 0;
                for (int i = 0; i < count; i++) {
                    Object s = shadows.get(i);
                    Texture tex = (Texture) Access.TEXTURE.get(s);
                    TextureID texId = tex == null ? null : tex.getTextureId();
                    if (texId == null) continue;

                    if (!runOpen || texId != currentTex) {
                        if (runOpen) vbor.endRun();
                        vbor.startRun(vbor.formatPositionColorUvDepth);
                        vbor.setMode(GL11.GL_QUADS);
                        vbor.setTextureID(texId);
                        vbor.setDepthTest(true);
                        currentTex = texId;
                        runOpen = true;
                        runs++;
                    }

                    float ox = (float) Access.OX.get(s);
                    float oy = (float) Access.OY.get(s);
                    float oz = (float) Access.OZ.get(s);
                    float x0 = (float) Access.X0.get(s);
                    float y0 = (float) Access.Y0.get(s);
                    float x1 = (float) Access.X1.get(s);
                    float y1 = (float) Access.Y1.get(s);
                    float x2 = (float) Access.X2.get(s);
                    float y2 = (float) Access.Y2.get(s);
                    float x3 = (float) Access.X3.get(s);
                    float y3 = (float) Access.Y3.get(s);
                    float sx = (float) Access.SLOPE_X.get(s);
                    float sy = (float) Access.SLOPE_Y.get(s);
                    float d0 = (float) Access.D0.get(s);
                    float d1 = (float) Access.D1.get(s);
                    float d2 = (float) Access.D2.get(s);
                    float d3 = (float) Access.D3.get(s);
                    float r = (float) Access.R.get(s);
                    float g = (float) Access.G.get(s);
                    float b = (float) Access.B.get(s);
                    float a = (float) Access.A.get(s);

                    float difX = (float) ((double) ox - cx);
                    float difY = (float) ((double) oy - cy);
                    float difZ = (float) (((double) oz - playerZ) * Z_SCALE);

                    if (sx == 0f && sy == 0f) {
                        float y = difZ + SHADOW_Y_OFFSET;
                        vbor.addQuadDepth(
                            -difX - (x0 - ox), y, -difY - (y0 - oy), 0f, 0f, d0,
                            -difX - (x1 - ox), y, -difY - (y1 - oy), 1f, 0f, d1,
                            -difX - (x2 - ox), y, -difY - (y2 - oy), 1f, 1f, d2,
                            -difX - (x3 - ox), y, -difY - (y3 - oy), 0f, 1f, d3,
                            r, g, b, a);
                    } else {
                        // Exact local transform matching stock: T(-difX, difZ, -difY) * S(-1, 1, -1) * T(0, -0.72, 0) * Rx(sx) * Rz(sy)
                        float cxA = (float) Math.cos(sx), sxA = (float) Math.sin(sx);
                        float cyA = (float) Math.cos(sy), syA = (float) Math.sin(sy);
                        float lx0 = x0 - ox, lz0 = y0 - oy;
                        float lx1 = x1 - ox, lz1 = y1 - oy;
                        float lx2 = x2 - ox, lz2 = y2 - oy;
                        float lx3 = x3 - ox, lz3 = y3 - oy;
                        float py0 = lx0 * syA, py1 = lx1 * syA, py2 = lx2 * syA, py3 = lx3 * syA;
                        float vx0 = -difX - lx0 * cyA, vy0 = difZ + (py0 * cxA - lz0 * sxA) + SHADOW_Y_OFFSET, vz0 = -difY - (py0 * sxA + lz0 * cxA);
                        float vx1 = -difX - lx1 * cyA, vy1 = difZ + (py1 * cxA - lz1 * sxA) + SHADOW_Y_OFFSET, vz1 = -difY - (py1 * sxA + lz1 * cxA);
                        float vx2 = -difX - lx2 * cyA, vy2 = difZ + (py2 * cxA - lz2 * sxA) + SHADOW_Y_OFFSET, vz2 = -difY - (py2 * sxA + lz2 * cxA);
                        float vx3 = -difX - lx3 * cyA, vy3 = difZ + (py3 * cxA - lz3 * sxA) + SHADOW_Y_OFFSET, vz3 = -difY - (py3 * sxA + lz3 * cxA);
                        vbor.addQuadDepth(
                            vx0, vy0, vz0, 0f, 0f, d0,
                            vx1, vy1, vz1, 1f, 0f, d1,
                            vx2, vy2, vz2, 1f, 1f, d2,
                            vx3, vy3, vz3, 0f, 1f, d3,
                            r, g, b, a);
                    }
                }
                if (runOpen) {
                    vbor.endRun();
                    runOpen = false;
                }
                vbor.cmdPopMatrix(MODEL_VIEW);
                pushedMv = false;
                vbor.flush();

                shadowsBatched += count;
                runsEmitted += runs;
                if (count > runs) runsSaved += (count - runs);
                if (!announced) {
                    announced = true;
                    PZOLogger.info("[Ahri] Batching ground shadows into shared VBO runs");
                }
            } else {
                vbor.flush();
            }

            core.projectionMatrixStack.pop();
            pushedProj = false;
            GLStateRenderThread.restore();
            return true;
        } catch (Throwable t) {
            failed = true;
            PZOLogger.warn("[Ahri] Shadow batching off for this session: " + t);
            try {
                if (runOpen) vbor.endRun();
                if (pushedMv) vbor.cmdPopMatrix(MODEL_VIEW);
                vbor.flush();
            } catch (Throwable ignored) {
            }
            if (pushedProj) core.projectionMatrixStack.pop();
            AhriGlState.invalidate();
            GLStateRenderThread.restore();
            return true;
        }
    }

    static String diagnosticJson() {
        return "{\"shadows\": " + shadowsBatched + ", \"runs\": " + runsEmitted
            + ", \"runs_saved\": " + runsSaved + ", \"failed\": " + failed + "}";
    }

    private static final class Access {
        static final VarHandle OX, OY, OZ, X0, Y0, X1, Y1, X2, Y2, X3, Y3;
        static final VarHandle SLOPE_X, SLOPE_Y, D0, D1, D2, D3, R, G, B, A, TEXTURE;
        static final boolean READY;

        static {
            VarHandle ox = null, oy = null, oz = null, x0 = null, y0 = null, x1 = null, y1 = null;
            VarHandle x2 = null, y2 = null, x3 = null, y3 = null, sx = null, sy = null;
            VarHandle d0 = null, d1 = null, d2 = null, d3 = null, r = null, g = null, b = null, a = null, tex = null;
            boolean ok = false;
            try {
                Class<?> shadow = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Shadow");
                var lookup = MethodHandles.privateLookupIn(shadow, MethodHandles.lookup());
                ox = lookup.findVarHandle(shadow, "ox", float.class);
                oy = lookup.findVarHandle(shadow, "oy", float.class);
                oz = lookup.findVarHandle(shadow, "oz", float.class);
                x0 = lookup.findVarHandle(shadow, "x0", float.class);
                y0 = lookup.findVarHandle(shadow, "y0", float.class);
                x1 = lookup.findVarHandle(shadow, "x1", float.class);
                y1 = lookup.findVarHandle(shadow, "y1", float.class);
                x2 = lookup.findVarHandle(shadow, "x2", float.class);
                y2 = lookup.findVarHandle(shadow, "y2", float.class);
                x3 = lookup.findVarHandle(shadow, "x3", float.class);
                y3 = lookup.findVarHandle(shadow, "y3", float.class);
                sx = lookup.findVarHandle(shadow, "slopeAngleX", float.class);
                sy = lookup.findVarHandle(shadow, "slopeAngleY", float.class);
                d0 = lookup.findVarHandle(shadow, "depth0", float.class);
                d1 = lookup.findVarHandle(shadow, "depth1", float.class);
                d2 = lookup.findVarHandle(shadow, "depth2", float.class);
                d3 = lookup.findVarHandle(shadow, "depth3", float.class);
                r = lookup.findVarHandle(shadow, "r", float.class);
                g = lookup.findVarHandle(shadow, "g", float.class);
                b = lookup.findVarHandle(shadow, "b", float.class);
                a = lookup.findVarHandle(shadow, "a", float.class);
                tex = lookup.findVarHandle(shadow, "texture", Texture.class);
                ok = true;
            } catch (Throwable t) {
                PZOLogger.info("[Ahri] Shadow batching field lookup unavailable: " + t);
            }
            OX = ox; OY = oy; OZ = oz; X0 = x0; Y0 = y0; X1 = x1; Y1 = y1; X2 = x2; Y2 = y2; X3 = x3; Y3 = y3;
            SLOPE_X = sx; SLOPE_Y = sy; D0 = d0; D1 = d1; D2 = d2; D3 = d3; R = r; G = g; B = b; A = a; TEXTURE = tex;
            READY = ok;
        }
    }
}
