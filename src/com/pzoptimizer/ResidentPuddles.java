package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.nio.IntBuffer;
import java.util.LinkedHashMap;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
import zombie.core.SpriteRenderer;
import zombie.iso.IsoPuddles;

/** Reuses uploaded vertices for unchanged puddle levels and one index buffer for all of them. */
public final class ResidentPuddles {
    private static final int MAX_SQUARES = 8192;
    private static final int MAX_LEVELS = 16;
    private static final int FLOATS_PER_SQUARE = 32;
    private static final LinkedHashMap<Integer, Level> levels = new LinkedHashMap<>(16, 0.75f, true);
    private static GLCapabilities context;
    private static IntBuffer staging;
    private static int indices;
    private static boolean logged;

    private static final class Level {
        int buffer, vao;
        int[] bits;
        int size;
    }

    private ResidentPuddles() {}

    public static void geometry(IsoPuddles puddles, int first, int count, int z) {
        if (!draw(first, count, z)) puddles.puddlesGeometry(first, count);
    }

    private static boolean draw(int first, int count, int z) {
        if (first < 0 || count <= 0 || count > MAX_SQUARES || z < -32 || z > 31
                || ViewpointStanddownGovernor.isOwnViewActive()) return false;
        SpriteRenderer renderer = SpriteRenderer.instance;
        int player = renderer.getRenderingPlayerIndex();
        float[] data = PuddleFrameCache.renderVertices(renderer.getRenderStateIndex(), player);
        if (data == null || ((long) first + count) * FLOATS_PER_SQUARE > data.length) return false;
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL30) return false;
        if (context != caps) {
            levels.clear();
            context = caps;
            indices = 0;
        }

        int restoreVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int restoreArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            if (indices == 0) initialize();
            Level level = level(player * 64 + z + 32);
            GL30.glBindVertexArray(level.vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, level.buffer);
            upload(level, data, first * FLOATS_PER_SQUARE, count * FLOATS_PER_SQUARE);
            GL11.glDepthMask(false);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glDrawElements(GL11.GL_TRIANGLES, count * 6, GL11.GL_UNSIGNED_SHORT, 0L);
            if (!logged) {
                logged = true;
                PZOLogger.info("[ResidentPuddles] Drawing cached puddle geometry");
            }
            return true;
        } finally {
            GL30.glBindVertexArray(restoreVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, restoreArray);
            SpriteRenderer.ringBuffer.restoreVbos = true;
        }
    }

    private static void initialize() {
        staging = BufferUtils.createIntBuffer(MAX_SQUARES * FLOATS_PER_SQUARE);
        var quads = BufferUtils.createShortBuffer(MAX_SQUARES * 6);
        for (int v = 0; v < MAX_SQUARES * 4; v += 4) {
            quads.put((short) v).put((short) (v + 1)).put((short) (v + 2));
            quads.put((short) v).put((short) (v + 2)).put((short) (v + 3));
        }
        quads.flip();
        indices = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, indices);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quads, GL15.GL_STATIC_DRAW);
    }

    private static Level level(int key) {
        Level hit = levels.get(key);
        if (hit != null) return hit;
        if (levels.size() == MAX_LEVELS) {
            var oldest = levels.entrySet().iterator();
            Level retired = oldest.next().getValue();
            GL30.glDeleteVertexArrays(retired.vao);
            GL15.glDeleteBuffers(retired.buffer);
            oldest.remove();
        }
        Level level = new Level();
        level.buffer = GL15.glGenBuffers();
        level.vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(level.vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, level.buffer);
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, indices);
        attribute(0, 2, GL11.GL_FLOAT, false, 16);
        attribute(1, 4, GL11.GL_UNSIGNED_BYTE, true, 24);
        for (int i = 2; i <= 5; i++) attribute(i, 1, GL11.GL_FLOAT, false, (i - 2) * 4);
        attribute(6, 1, GL11.GL_FLOAT, false, 28);
        levels.put(key, level);
        return level;
    }

    private static void upload(Level level, float[] vertices, int offset, int size) {
        int first = 0, end = size;
        if (level.size == size) {
            while (first < size && level.bits[first] == Float.floatToRawIntBits(vertices[offset + first])) first++;
            if (first == size) return;
            while (end > first && level.bits[end - 1] == Float.floatToRawIntBits(vertices[offset + end - 1])) end--;
        }
        if (level.bits == null || level.bits.length < size) level.bits = new int[size];
        for (int i = first; i < end; i++) level.bits[i] = Float.floatToRawIntBits(vertices[offset + i]);
        staging.clear();
        staging.put(level.bits, first, end - first).flip();
        if (level.size == size && end - first < size) {
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, (long) first * Integer.BYTES, staging);
        } else {
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, staging, GL15.GL_DYNAMIC_DRAW);
        }
        level.size = size;
    }

    private static void attribute(int location, int size, int type, boolean normalized, long offset) {
        GL20.glEnableVertexAttribArray(location);
        GL20.glVertexAttribPointer(location, size, type, normalized, 32, offset);
    }

    static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "RenderPuddles", "(IIII)V");
        if (method == null) return false;
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode call
                    && call.owner.equals("zombie/iso/IsoPuddles") && call.name.equals("puddlesGeometry")
                    && call.desc.equals("(II)V")) {
                method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ILOAD, 2));
                method.instructions.set(call, new MethodInsnNode(
                    Opcodes.INVOKESTATIC, "com/pzoptimizer/ResidentPuddles",
                    "geometry", "(Lzombie/iso/IsoPuddles;III)V", false));
                return true;
            }
        }
        return false;
    }
}
