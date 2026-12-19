package com.pzoptimizer;

import java.nio.FloatBuffer;
import java.util.Arrays;
import org.lwjgl.util.vector.Matrix4f;
import zombie.core.rendering.ShaderPropertyBlock;

/**
 * Whole-palette versions of the two matrix palette loops in AnimatedModel$AnimatedModelInstanceRenderData
 * (JVM_PaletteBulkCopy, patched in by PalettePatch). initMatrixPalette writes every bone of every animated model into a
 * direct buffer each frame and init reads it back; lwjgl does sixteen single-float put/get calls per bone.
 *
 * The same floats in the same order (m00, m01, m02, m03, m10 ... m33 per bone, like Matrix4f.store) go through one
 * bulk put or get per palette. One bulk call per matrix, what this did before, was slower than stock on Java 25:
 * each direct buffer bulk call has a fixed cost (60 bones: stock store 450 ns, per matrix 630 ns, whole palette 300 ns).
 *
 * Anything unusual (a null slot, a Matrix4f subclass, too little room, a count past the array) runs the stock loop,
 * so it fails or behaves exactly as stock would.
 */
public final class PaletteBuffers {

    public static volatile boolean active = true;

    // initMatrixPalette runs on the game thread, init on the render thread
    private static final ThreadLocal<float[]> SCRATCH = ThreadLocal.withInitial(() -> new float[64 * 16]);

    private PaletteBuffers() {}

    private static float[] scratch(int floats) {
        float[] f = SCRATCH.get();
        if (f.length < floats) SCRATCH.set(f = new float[floats]);
        return f;
    }

    private static boolean plain(Matrix4f[] m, int n) {
        for (int i = 0; i < n; i++) {
            Matrix4f x = m[i];
            if (x == null || x.getClass() != Matrix4f.class) return false;
        }
        return true;
    }

    /** for (i < m.length) m[i].store(buf) */
    public static void storeAll(Matrix4f[] m, FloatBuffer buf) {
        int n = m.length;
        if (!active || n * 16 > buf.remaining() || !plain(m, n)) {
            for (int i = 0; i < m.length; i++) m[i].store(buf);
            return;
        }
        float[] f = scratch(n * 16);
        for (int i = 0, o = 0; i < n; i++, o += 16) {
            Matrix4f x = m[i];
            f[o] = x.m00; f[o + 1] = x.m01; f[o + 2] = x.m02; f[o + 3] = x.m03;
            f[o + 4] = x.m10; f[o + 5] = x.m11; f[o + 6] = x.m12; f[o + 7] = x.m13;
            f[o + 8] = x.m20; f[o + 9] = x.m21; f[o + 10] = x.m22; f[o + 11] = x.m23;
            f[o + 12] = x.m30; f[o + 13] = x.m31; f[o + 14] = x.m32; f[o + 15] = x.m33;
        }
        buf.put(f, 0, n * 16);
    }

    public static void loadShaderPalette(Matrix4f[] bones, FloatBuffer buf, int count, ShaderPropertyBlock properties) {
        if (count <= bones.length) {
            loadAll(bones, buf, count);
            return;
        }

        // Pooled render data can keep a smaller array from a previous instanced draw.
        Matrix4f[] grown = Arrays.copyOf(bones, count, Matrix4f[].class);
        for (int i = bones.length; i < count; i++) grown[i] = new Matrix4f();
        loadAll(grown, buf, count);
        properties.SetMatrix4Array("MatrixPalette", grown);
    }

    /** for (i < n) m[i].load(buf) */
    public static void loadAll(Matrix4f[] m, FloatBuffer buf, int n) {
        if (!active || n < 0 || n > m.length || n * 16 > buf.remaining() || !plain(m, n)) {
            for (int i = 0; i < n; i++) m[i].load(buf);
            return;
        }
        float[] f = scratch(n * 16);
        buf.get(f, 0, n * 16);
        for (int i = 0, o = 0; i < n; i++, o += 16) {
            Matrix4f x = m[i];
            x.m00 = f[o]; x.m01 = f[o + 1]; x.m02 = f[o + 2]; x.m03 = f[o + 3];
            x.m10 = f[o + 4]; x.m11 = f[o + 5]; x.m12 = f[o + 6]; x.m13 = f[o + 7];
            x.m20 = f[o + 8]; x.m21 = f[o + 9]; x.m22 = f[o + 10]; x.m23 = f[o + 11];
            x.m30 = f[o + 12]; x.m31 = f[o + 13]; x.m32 = f[o + 14]; x.m33 = f[o + 15];
        }
    }
}
