package com.pzoptimizer;

import org.joml.Matrix4f;

/**
 * Matrix compare for the patched VertexBufferObject.setModelViewProjection (see ModelViewCheckPatch).
 *
 * Same bits means joml's equals says equal too, so a skipped upload is one stock skips. The only answers that differ
 * are two NaNs with different bit patterns, which stock calls equal: then the matrix is sent again, same values.
 */
public final class MatrixCheck {

    public static volatile boolean active = true;

    private MatrixCheck() {}

    public static boolean same(Matrix4f a, Object o) {
        // Subclasses (Matrix4fStack and friends) keep their own equals
        if (!active || !(o instanceof Matrix4f b) || a.getClass() != Matrix4f.class || b.getClass() != Matrix4f.class) return a.equals(o);
        return Float.floatToRawIntBits(a.m00()) == Float.floatToRawIntBits(b.m00()) && Float.floatToRawIntBits(a.m01()) == Float.floatToRawIntBits(b.m01())
            && Float.floatToRawIntBits(a.m02()) == Float.floatToRawIntBits(b.m02()) && Float.floatToRawIntBits(a.m03()) == Float.floatToRawIntBits(b.m03())
            && Float.floatToRawIntBits(a.m10()) == Float.floatToRawIntBits(b.m10()) && Float.floatToRawIntBits(a.m11()) == Float.floatToRawIntBits(b.m11())
            && Float.floatToRawIntBits(a.m12()) == Float.floatToRawIntBits(b.m12()) && Float.floatToRawIntBits(a.m13()) == Float.floatToRawIntBits(b.m13())
            && Float.floatToRawIntBits(a.m20()) == Float.floatToRawIntBits(b.m20()) && Float.floatToRawIntBits(a.m21()) == Float.floatToRawIntBits(b.m21())
            && Float.floatToRawIntBits(a.m22()) == Float.floatToRawIntBits(b.m22()) && Float.floatToRawIntBits(a.m23()) == Float.floatToRawIntBits(b.m23())
            && Float.floatToRawIntBits(a.m30()) == Float.floatToRawIntBits(b.m30()) && Float.floatToRawIntBits(a.m31()) == Float.floatToRawIntBits(b.m31())
            && Float.floatToRawIntBits(a.m32()) == Float.floatToRawIntBits(b.m32()) && Float.floatToRawIntBits(a.m33()) == Float.floatToRawIntBits(b.m33());
    }
}
