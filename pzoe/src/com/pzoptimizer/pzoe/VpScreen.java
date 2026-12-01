package com.pzoptimizer.pzoe;

import com.pzoptimizer.pzoe.vp.VpFrame;

/**
 * The screen pass's placed effects (haze, smoke, breath, dust, glare, light trails, fireflies, flies, eye shine,
 * fire glow, bullet impacts) in the 3D camera mod's 3D view. The main thread keeps world positions (World); the render
 * thread places them with the camera the 3D camera mod drew this frame with, in the same layouts the iso projections fill,
 * so screen.frag draws them unchanged. Sizes follow distance; depth comes from ViewpointDepth.
 */
final class VpScreen {
    static final int STRIDE = 8;
    // Screen pixels of the shaders' "one square" per scene unit at the same distance. The iso tile is wider than it
    // is tall; this sits between, so plumes are about as tall and as wide as they look from above.
    static final float TILE = 2.0f;

    record World(int player, float[] haze, float[] smoke, float[] breath, float[] dust, float[] glare, float[] trails,
                 float[] fireflies, float[] flies, float[] eyes, float[] fireGlow, float[] impacts,
                 float baseX, float baseY, float baseZ) {}

    record Placed(float[] haze, SmokePlumes.Projection smoke, float[] breath, float[] dust, float[] glare,
                  float[] trails, float[] fireflies, float[] flies, float[] eyes, float[] basis, float[] fireGlow,
                  float[] impacts) {}

    private VpScreen() {}

    private static final ViewpointDepth DEPTH = new ViewpointDepth();

    /** When the 3D camera mod's renderer is patched: the passes the screen effects need in its frame. */
    static void install() {
        VpFrame.add(DEPTH);
        VpFrame.add(VpGround.INSTANCE);
        VpFrame.add(VpLight.INSTANCE);
    }

    private static final float[] p = new float[4], q = new float[4];
    private static final java.nio.FloatBuffer depthBuf = java.nio.ByteBuffer.allocateDirect(16 * 4)
        .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();

    /** Render thread: this frame's placements, or null when the 3D camera mod hasn't drawn a frame yet. */
    static Placed place(World w, int texW, int texH) {
        VpFrame.Cam cam = VpFrame.cam();
        if (cam == null || w == null || texW <= 0 || texH <= 0) return null;
        float[] smokeData = null, smokeDepth = null;
        int smokeCount = 0;
        if (w.smoke != null) {
            int n = w.smoke.length / STRIDE;
            smokeData = new float[n * 4];
            smokeDepth = new float[n];
            for (int i = 0; i < n; i++) {
                int o = i * STRIDE;
                if (!cam.place(w.smoke[o], w.smoke[o + 1], w.smoke[o + 2], texW, texH, p)) continue;
                int d = smokeCount * 4;
                smokeData[d] = p[0];
                smokeData[d + 1] = p[1];
                smokeData[d + 2] = p[3] * TILE * w.smoke[o + 3];
                smokeData[d + 3] = w.smoke[o + 4];
                smokeDepth[smokeCount++] = ViewpointDepth.depthOf(p[2]);
            }
        }
        SmokePlumes.Projection smoke = smokeCount == 0 ? null
            : new SmokePlumes.Projection(smokeData, smokeDepth, smokeCount, 0f, null, null);
        return new Placed(
            simple(cam, w.haze, texW, texH, (o, s, d, out) -> {
                out[d + 2] = p[3] * TILE * s[o + 3];
                out[d + 3] = s[o + 4];
            }, 4),
            smoke,
            simple(cam, w.breath, texW, texH, (o, s, d, out) -> {
                out[d + 2] = p[3] * TILE;
                out[d + 3] = s[o + 3];
                out[d + 4] = s[o + 4];
                out[d + 5] = s[o + 5];
                out[d + 6] = s[o + 6];
                out[d + 7] = ViewpointDepth.depthOf(p[2]);
            }, 8),
            simple(cam, w.dust, texW, texH, (o, s, d, out) -> {
                out[d + 2] = s[o + 3] * p[3] * TILE * 0.5f;
                out[d + 3] = s[o + 4];
            }, 4),
            simple(cam, w.glare, texW, texH, (o, s, d, out) -> {
                out[d + 2] = p[3] * TILE;
                out[d + 3] = s[o + 3];
                out[d + 4] = s[o + 4];
                out[d + 5] = s[o + 5];
                out[d + 6] = s[o + 6];
                out[d + 7] = ViewpointDepth.depthOf(p[2]);
            }, 8),
            trails(cam, w.trails, texW, texH),
            simple(cam, w.fireflies, texW, texH, (o, s, d, out) -> {
                out[d + 2] = s[o + 3];
                out[d + 3] = s[o + 4];
            }, 4),
            simple(cam, w.flies, texW, texH, (o, s, d, out) -> {
                out[d + 2] = s[o + 3];
                out[d + 3] = s[o + 4];
            }, 4),
            simple(cam, w.eyes, texW, texH, (o, s, d, out) -> {
                out[d + 2] = s[o + 3];
                out[d + 3] = Math.max(0.6f, 0.045f * 0.5f * p[3] * TILE);
            }, 4),
            w.fireflies != null || w.flies != null ? basis(cam, w, texW, texH) : null,
            simple(cam, w.fireGlow, texW, texH, (o, s, d, out) -> {
                out[d + 2] = p[3] * TILE;
                out[d + 3] = s[o + 3];
            }, 4),
            simple(cam, w.impacts, texW, texH, (o, s, d, out) -> {
                out[d + 2] = p[3] * TILE * BulletImpacts.amount;
                out[d + 3] = s[o + 3];
            }, 4));
    }

    private interface Fill {
        void fill(int o, float[] src, int d, float[] out);
    }

    // Each world entry placed; u, v first, the rest from fill (p holds this entry's placement). Behind the camera = left out.
    private static float[] simple(VpFrame.Cam cam, float[] src, int texW, int texH, Fill fill, int width) {
        if (src == null) return null;
        int n = src.length / STRIDE, k = 0;
        float[] out = new float[n * width];
        for (int i = 0; i < n; i++) {
            int o = i * STRIDE;
            if (!cam.place(src[o], src[o + 1], src[o + 2], texW, texH, p)) continue;
            int d = k++ * width;
            out[d] = p[0];
            out[d + 1] = p[1];
            fill.fill(o, src, d, out);
        }
        return k == 0 ? null : k == n ? out : java.util.Arrays.copyOf(out, k * width);
    }

    private static float[] trails(VpFrame.Cam cam, float[] src, int texW, int texH) {
        if (src == null) return null;
        int n = src.length / (2 * STRIDE), k = 0;
        float[] out = new float[n * 8];
        for (int i = 0; i < n; i++) {
            int o = i * 2 * STRIDE;
            if (!cam.place(src[o], src[o + 1], src[o + 2], texW, texH, p)) continue;
            if (!cam.place(src[o + 3], src[o + 4], src[o + 2], texW, texH, q)) continue;
            int d = k++ * 8;
            out[d] = p[0];
            out[d + 1] = p[1];
            out[d + 2] = q[0];
            out[d + 3] = q[1];
            out[d + 4] = src[o + 5];
            out[d + 5] = src[o + 6];
            out[d + 6] = src[o + 7];
            out[d + 7] = src[o + STRIDE];
        }
        return k == 0 ? null : java.util.Arrays.copyOf(out, k * 8);
    }

    // The world's axes on screen near the player (fireflies and flies move along them), as ScreenPass.basis gives them
    private static float[] basis(VpFrame.Cam cam, World w, int texW, int texH) {
        float x = w.baseX, y = w.baseY, z = w.baseZ;
        float[] o = new float[4], a = new float[4], b = new float[4], c = new float[4];
        if (!cam.place(x, y, z, texW, texH, o) || !cam.place(x + 1f, y, z, texW, texH, a)
            || !cam.place(x, y + 1f, z, texW, texH, b) || !cam.place(x, y, z + 1f, texW, texH, c)) return null;
        return new float[] {a[0] - o[0], a[1] - o[1], b[0] - o[0], b[1] - o[1], c[0] - o[0], c[1] - o[1], o[3] * TILE, 0f};
    }

    /** Smoke's depth uniforms in the 3D view (after the iso path left them off). Render thread, screen program bound. */
    static void smokeDepth(int[] loc, SmokePlumes.Projection sm, VpFrame.Cam cam) {
        if (loc[41] < 0 || sm == null || sm.depth() == null || ViewpointDepth.texture(cam) == 0) return;
        depthBuf.clear();
        depthBuf.put(sm.depth(), 0, Math.min(16, sm.count())).flip();
        if (loc[39] >= 0) org.lwjgl.opengl.GL20.glUniform1fv(loc[39], depthBuf);
        if (loc[40] >= 0) org.lwjgl.opengl.GL20.glUniform4f(loc[40], 0f, 0f, 1f, 1f);
        // No rooms here, and the depth texture is already the offscreen image's size (no render scale)
        if (loc[43] >= 0) org.lwjgl.opengl.GL20.glUniform4f(loc[43], 0f, 0f, zombie.iso.IsoDepthHelper.SQUARE_DEPTH, 1f);
        // Any step above zero turns the fade on; the plume stands at one distance, so it barely changes with height
        org.lwjgl.opengl.GL20.glUniform1f(loc[41], 1e-6f);
    }
}
