package com.pzoptimizer;

import java.lang.ref.Reference;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.system.MemoryUtil;
import zombie.core.Styles.Style;
import zombie.core.textures.TextureDraw;

public final class AhriSpritePacker {
    private static final int QUAD_FLOATS = 36;
    private static final int QUAD_INDICES = 6;
    private static final ByteOrder NATIVE = ByteOrder.nativeOrder();
    private static final boolean LITTLE_ENDIAN = NATIVE == ByteOrder.LITTLE_ENDIAN;

    private AhriSpritePacker() {}

    public static void write(FloatBuffer vertices, ShortBuffer indices, TextureDraw draw, Style style, int firstVertex) {
        if (vertices.remaining() < QUAD_FLOATS || indices.remaining() < QUAD_INDICES
                || !vertices.isDirect() || !indices.isDirect() || vertices.isReadOnly() || indices.isReadOnly()
                || vertices.order() != NATIVE || indices.order() != NATIVE) {
            SpriteQuadWriter.write(vertices, indices, draw, style, firstVertex);
            return;
        }

        style.getAlphaOp();
        int vertexPosition = vertices.position();
        int indexPosition = indices.position();
        long vertex = MemoryUtil.memAddress(vertices);
        long index = MemoryUtil.memAddress(indices);
        if ((vertex & 3) != 0 || (index & 1) != 0) {
            SpriteQuadWriter.writeVertices(vertices, draw);
            SpriteQuadWriter.writeIndices(indices, firstVertex, draw.getColor(0) == draw.getColor(2));
            return;
        }

        boolean textured = draw.tex != null;
        boolean second = draw.tex1 != null;
        boolean third = draw.tex2 != null;
        int color0 = draw.getColor(0);
        int color2 = draw.getColor(2);
        writeVertex(vertex, draw.x0, draw.y0, textured ? (draw.flipped ? draw.u1 : draw.u0) : 0f,
            textured ? draw.v0 : 0f, color0, second ? draw.tex1U0 : 0f, second ? draw.tex1V0 : 0f,
            third ? draw.tex2U0 : 0f, third ? draw.tex2V0 : 0f);
        writeVertex(vertex + 36, draw.x1, draw.y1, textured ? (draw.flipped ? draw.u0 : draw.u1) : 0f,
            textured ? draw.v1 : 0f, draw.getColor(1), second ? draw.tex1U1 : 0f, second ? draw.tex1V1 : 0f,
            third ? draw.tex2U1 : 0f, third ? draw.tex2V1 : 0f);
        writeVertex(vertex + 72, draw.x2, draw.y2, textured ? (draw.flipped ? draw.u3 : draw.u2) : 0f,
            textured ? draw.v2 : 0f, color2, second ? draw.tex1U2 : 0f, second ? draw.tex1V2 : 0f,
            third ? draw.tex2U2 : 0f, third ? draw.tex2V2 : 0f);
        writeVertex(vertex + 108, draw.x3, draw.y3, textured ? (draw.flipped ? draw.u2 : draw.u3) : 0f,
            textured ? draw.v3 : 0f, draw.getColor(3), second ? draw.tex1U3 : 0f, second ? draw.tex1V3 : 0f,
            third ? draw.tex2U3 : 0f, third ? draw.tex2V3 : 0f);

        boolean firstDiagonal = color0 == color2;
        int a = firstDiagonal ? firstVertex : firstVertex + 1;
        int c = a + 2;
        int last = firstDiagonal ? firstVertex + 3 : firstVertex;
        if ((index & 3) == 0) {
            MemoryUtil.memPutInt(index, indexPair(a, a + 1));
            MemoryUtil.memPutInt(index + 4, indexPair(c, a));
            MemoryUtil.memPutInt(index + 8, indexPair(c, last));
        } else {
            MemoryUtil.memPutShort(index, (short) a);
            MemoryUtil.memPutShort(index + 2, (short) (a + 1));
            MemoryUtil.memPutShort(index + 4, (short) c);
            MemoryUtil.memPutShort(index + 6, (short) a);
            MemoryUtil.memPutShort(index + 8, (short) c);
            MemoryUtil.memPutShort(index + 10, (short) last);
        }
        vertices.position(vertexPosition + QUAD_FLOATS);
        indices.position(indexPosition + QUAD_INDICES);
        Reference.reachabilityFence(vertices);
        Reference.reachabilityFence(indices);
    }

    private static int indexPair(int first, int second) {
        return LITTLE_ENDIAN ? (first & 0xffff) | (second << 16) : (first << 16) | (second & 0xffff);
    }

    private static void writeVertex(long address, float x, float y, float u, float v, int color,
                                    float u1, float v1, float u2, float v2) {
        MemoryUtil.memPutFloat(address, x);
        MemoryUtil.memPutFloat(address + 4, y);
        MemoryUtil.memPutFloat(address + 8, u);
        MemoryUtil.memPutFloat(address + 12, v);
        MemoryUtil.memPutInt(address + 16, color);
        MemoryUtil.memPutFloat(address + 20, u1);
        MemoryUtil.memPutFloat(address + 24, v1);
        MemoryUtil.memPutFloat(address + 28, u2);
        MemoryUtil.memPutFloat(address + 32, v2);
    }
}
