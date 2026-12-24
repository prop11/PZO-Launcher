package com.pzoptimizer;

import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.system.MemoryUtil;
import zombie.core.Styles.Style;
import zombie.core.textures.TextureDraw;

/**
 * JVM_SpriteQuadWriter. SpriteRenderer.RingBuffer.add writes each sprite's 4 vertices (36 floats) and 6 indices with
 * relative puts: every put reads the buffer position, checks the limit and stores the position back, 42 times a
 * sprite. That is ~10% of the render thread at a wide zoom. Here the same values go in with absolute puts at the
 * position and the position moves once, the same bytes in the same order (absolute puts keep the buffer's byte order).
 * 25 -> 13 ns a sprite on the game's JRE (offline, tests/spritequad). A buffer without room left takes the stock
 * relative puts, so it fails the stock way.
 */
public final class SpriteQuadWriter {
    private SpriteQuadWriter() {}

    /** In place of the vertex and index writes in RingBuffer.add, after prepareCurrentRun said yes. */
    public static void write(FloatBuffer f, ShortBuffer s, TextureDraw d, Style style, int vc) {
        // Stock reads it for AlphaOp.op(int, int, FloatBuffer), which only puts the colour bits
        style.getAlphaOp();
        if (f.remaining() < 36 || s.remaining() < 6) {
            relative(f, s, d, vc);
            return;
        }
        writeVertices(f, d);
        writeIndices(s, vc, d.getColor(0) == d.getColor(2));
    }

    static void writeVertices(FloatBuffer f, TextureDraw d) {
        boolean t = d.tex != null, t1 = d.tex1 != null, t2 = d.tex2 != null, fl = d.flipped;
        int c0 = d.getColor(0), c2 = d.getColor(2);
        int p = f.position();
        f.put(p, d.x0);
        f.put(p + 1, d.y0);
        f.put(p + 2, t ? (fl ? d.u1 : d.u0) : 0f);
        f.put(p + 3, t ? d.v0 : 0f);
        writeColor(f, p + 4, c0);
        f.put(p + 5, t1 ? d.tex1U0 : 0f);
        f.put(p + 6, t1 ? d.tex1V0 : 0f);
        f.put(p + 7, t2 ? d.tex2U0 : 0f);
        f.put(p + 8, t2 ? d.tex2V0 : 0f);
        f.put(p + 9, d.x1);
        f.put(p + 10, d.y1);
        f.put(p + 11, t ? (fl ? d.u0 : d.u1) : 0f);
        f.put(p + 12, t ? d.v1 : 0f);
        writeColor(f, p + 13, d.getColor(1));
        f.put(p + 14, t1 ? d.tex1U1 : 0f);
        f.put(p + 15, t1 ? d.tex1V1 : 0f);
        f.put(p + 16, t2 ? d.tex2U1 : 0f);
        f.put(p + 17, t2 ? d.tex2V1 : 0f);
        f.put(p + 18, d.x2);
        f.put(p + 19, d.y2);
        f.put(p + 20, t ? (fl ? d.u3 : d.u2) : 0f);
        f.put(p + 21, t ? d.v2 : 0f);
        writeColor(f, p + 22, c2);
        f.put(p + 23, t1 ? d.tex1U2 : 0f);
        f.put(p + 24, t1 ? d.tex1V2 : 0f);
        f.put(p + 25, t2 ? d.tex2U2 : 0f);
        f.put(p + 26, t2 ? d.tex2V2 : 0f);
        f.put(p + 27, d.x3);
        f.put(p + 28, d.y3);
        f.put(p + 29, t ? (fl ? d.u2 : d.u3) : 0f);
        f.put(p + 30, t ? d.v3 : 0f);
        writeColor(f, p + 31, d.getColor(3));
        f.put(p + 32, t1 ? d.tex1U3 : 0f);
        f.put(p + 33, t1 ? d.tex1V3 : 0f);
        f.put(p + 34, t2 ? d.tex2U3 : 0f);
        f.put(p + 35, t2 ? d.tex2V3 : 0f);
        f.position(p + 36);
    }

    static void writeColor(FloatBuffer buffer, int index, int color) {
        if (!buffer.isDirect() || buffer.isReadOnly() || index < 0 || index >= buffer.limit()) {
            buffer.put(index, Float.intBitsToFloat(color));
            return;
        }
        // Packed ABGR can be a floating-point NaN. Keep the four bytes as an integer all the way to the GPU.
        long address = MemoryUtil.memAddress(buffer, index);
        int bits = buffer.order() == ByteOrder.nativeOrder() ? color : Integer.reverseBytes(color);
        if ((address & 3) == 0) {
            MemoryUtil.memPutInt(address, bits);
        } else {
            boolean little = buffer.order() == ByteOrder.LITTLE_ENDIAN;
            for (int i = 0; i < 4; i++) {
                MemoryUtil.memPutByte(address + i, (byte) (color >>> ((little ? i : 3 - i) * Byte.SIZE)));
            }
        }
        java.lang.ref.Reference.reachabilityFence(buffer);
    }

    static void writeIndices(ShortBuffer s, int vc, boolean firstDiagonal) {
        // Same split as stock: the quad's diagonal follows the corners whose colours match
        int a, b, c, e;
        if (firstDiagonal) {
            a = vc; b = vc + 1; c = vc + 2; e = vc + 3;
        } else {
            a = vc + 1; b = vc + 2; c = vc + 3; e = vc;
        }
        int q = s.position();
        s.put(q, (short) a);
        s.put(q + 1, (short) b);
        s.put(q + 2, (short) c);
        s.put(q + 3, (short) a);
        s.put(q + 4, (short) c);
        s.put(q + 5, (short) e);
        s.position(q + 6);
    }

    // RingBuffer.add's own writes, step for step
    static void relative(FloatBuffer f, ShortBuffer s, TextureDraw d, int vc) {
        for (int i = 0; i < 4; i++) {
            float x, y, u, v, a1, b1, a2, b2;
            switch (i) {
                case 0 -> { x = d.x0; y = d.y0; u = d.flipped ? d.u1 : d.u0; v = d.v0; a1 = d.tex1U0; b1 = d.tex1V0; a2 = d.tex2U0; b2 = d.tex2V0; }
                case 1 -> { x = d.x1; y = d.y1; u = d.flipped ? d.u0 : d.u1; v = d.v1; a1 = d.tex1U1; b1 = d.tex1V1; a2 = d.tex2U1; b2 = d.tex2V1; }
                case 2 -> { x = d.x2; y = d.y2; u = d.flipped ? d.u3 : d.u2; v = d.v2; a1 = d.tex1U2; b1 = d.tex1V2; a2 = d.tex2U2; b2 = d.tex2V2; }
                default -> { x = d.x3; y = d.y3; u = d.flipped ? d.u2 : d.u3; v = d.v3; a1 = d.tex1U3; b1 = d.tex1V3; a2 = d.tex2U3; b2 = d.tex2V3; }
            }
            f.put(x);
            f.put(y);
            if (d.tex == null) {
                f.put(0f);
                f.put(0f);
            } else {
                f.put(u);
                f.put(v);
            }
            int colorPosition = f.position();
            if (f.remaining() == 0) throw new java.nio.BufferOverflowException();
            writeColor(f, colorPosition, d.getColor(i));
            f.position(colorPosition + 1);
            if (d.tex1 == null) {
                f.put(0f);
                f.put(0f);
            } else {
                f.put(a1);
                f.put(b1);
            }
            if (d.tex2 == null) {
                f.put(0f);
                f.put(0f);
            } else {
                f.put(a2);
                f.put(b2);
            }
        }
        if (d.getColor(0) == d.getColor(2)) {
            s.put((short) vc);
            s.put((short) (vc + 1));
            s.put((short) (vc + 2));
            s.put((short) vc);
            s.put((short) (vc + 2));
            s.put((short) (vc + 3));
        } else {
            s.put((short) (vc + 1));
            s.put((short) (vc + 2));
            s.put((short) (vc + 3));
            s.put((short) (vc + 1));
            s.put((short) (vc + 3));
            s.put((short) vc);
        }
    }
}
