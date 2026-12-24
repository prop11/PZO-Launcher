package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import org.lwjgl.opengl.FakeDriver;
import zombie.core.VBO.GLBufferObject15;
import zombie.core.VBO.GLVertexBufferObject;

/** Drives the sprite buffers in the order SpriteRenderer$RingBuffer does. args[0]: the case */
public final class SpriteBuffersCheck {
    private static final int ARRAY = 34962, ELEMENT = 34963, RING = 8;
    private static final GLVertexBufferObject[] vbo = new GLVertexBufferObject[RING], ibo = new GLVertexBufferObject[RING];
    private static final ByteBuffer[] vertices = new ByteBuffer[RING], indices = new ByteBuffer[RING];
    private static long size, indexSize;
    private static int sequence = -1;

    public static void main(String[] args) throws Exception {
        PersistentSpriteVboAsm.bufferHooked = true;
        GLVertexBufferObject.funcs = new GLBufferObject15();
        FakeDriver.caps.GL_NVX_gpu_memory_info = true;
        FakeDriver.dedicatedKb = 2048 * 1024;
        switch (args[0]) {
            case "once" -> {
                create(64);
                int made = FakeDriver.allocations;
                for (int i = 0; i < RING * 5; i++) check(batch(), "drawn");
                FakeDriver.limit = 0;
                for (int i = 0; i < RING * 5; i++) check(batch(), "drawn with the card full");
                check(FakeDriver.allocations == made, "no new storage during play");
                check(MemoryLog.spriteMode().equals("Ahri 64 KB, mapped once"), MemoryLog.spriteMode());
            }
            case "full-at-start" -> {
                FakeDriver.limit = 64 * 1024 * 3;
                create(64);
                boolean refused = false;
                for (int i = 0; i < RING * 2; i++) refused |= !batch();
                check(refused, "a full card leaves batches out");
                FakeDriver.limit = Long.MAX_VALUE;
                for (int i = 0; i < RING * 2; i++) check(batch(), "drawn again once there is room");
            }
            case "map-refused" -> {
                FakeDriver.refuseMapAfter = 3;
                create(64);
                for (int i = 0; i < RING * 3; i++) check(batch(), "drawn");
            }
            case "intel" -> {
                FakeDriver.vendor = "Intel";
                FakeDriver.renderer = "Intel(R) UHD Graphics 620";
                create(64);
                for (int i = 0; i < RING * 2; i++) check(batch(), "drawn");
                FakeDriver.errors.add(0x500);
                check(batch(), "an old error alone doesn't stop drawing");
                FakeDriver.limit = 0;
                FakeDriver.errors.add(0x500);
                check(!batch(), "an old error doesn't hide a full card");
            }
            case "stand-down" -> {
                create(64);
                for (int i = 0; i < RING; i++) check(batch(), "drawn");
                FakeDriver.fenceFails = true;
                for (int i = 0; i < RING * 3; i++) check(batch(), "drawn after the persistent buffers were given up");
            }
            case "wait-failed" -> {
                create(64);
                for (int i = 0; i < RING; i++) check(batch(), "drawn");
                FakeDriver.fenceResult = 0x911D;
                for (int i = 0; i < RING * 3; i++) check(batch(), "drawn after a failed wait");
                check(!PersistentSpriteVbo.isActive(), "an unsignalled persistent buffer remained writable");
            }
            case "sizes" -> {
                long[][] sizes = {{2048, 64}, {4096, 64}, {6144, 128}, {8188, 256}, {24576, 256}, {-1, 128}};
                for (long[] s : sizes) check(SpriteBufferSize.auto(s[0], false) == s[1], s[0] + " MB");
                check(SpriteBufferSize.auto(16384, true) == 64, "built-in graphics");
                check(SpriteOpenGLBackend.vertexCapacity(65536) == 64 * 1024, "2 GB card");
                FakeDriver.dedicatedKb = 12288 * 1024;
                check(SpriteOpenGLBackend.vertexCapacity(65536) == 256 * 1024, "12 GB card");
                PZOEngineBridge.setJvmIntOption("JVM_AhriSpriteBuffer", 128);
                check(SpriteOpenGLBackend.vertexCapacity(65536) == 128 * 1024, "the player's choice wins");
                Path cfg = Path.of(System.getProperty("user.home"), "Zomboid", "Lua", "pzo_config.json");
                check(Files.readString(cfg).contains("\"ahri_sprite_buffer_kb\":128,"), "saved for the next launch");
            }
            case "saved" -> check(PZOConfig.getAhriSpriteBufferKb() == 128, "read back on the next launch");
            default -> throw new AssertionError(args[0]);
        }
        System.out.println("PASS sprite buffers: " + args[0]);
    }

    private static void create(int kb) {
        size = SpriteOpenGLBackend.vertexCapacity(65536);
        check(size == kb * 1024L, "size " + size);
        indexSize = size / 36 * 3;
        for (int i = 0; i < RING; i++) {
            vbo[i] = new GLVertexBufferObject(size, ARRAY, 35040);
            vbo[i].create();
            ibo[i] = new GLVertexBufferObject(indexSize, ELEMENT, 35040);
            ibo[i].create();
        }
        PersistentSpriteVbo.register(vbo, ibo);
    }

    /** next(), a full batch of sprites, render(). True when it may draw; then both buffers must have storage. */
    private static boolean batch() {
        sequence = (sequence + 1) % RING;
        vbo[sequence].bind();
        ByteBuffer v = vertices[sequence] = SpriteOpenGLBackend.map(vbo[sequence], vertices[sequence], size);
        ibo[sequence].bind();
        ByteBuffer x = indices[sequence] = SpriteOpenGLBackend.map(ibo[sequence], indices[sequence], indexSize);
        check(v.remaining() == size && x.remaining() == indexSize, "room for a full batch");
        var floats = v.asFloatBuffer().position((int) size / 36 * 9);
        var shorts = x.asShortBuffer().position((int) size / 36 / 4 * 6);
        check(writable(vbo[sequence], v, ARRAY) && writable(ibo[sequence], x, ELEMENT), "sprites went into live memory");
        SpriteOpenGLBackend.upload(vbo[sequence], v, floats, false);
        SpriteOpenGLBackend.upload(ibo[sequence], x, shorts, true);
        if (SpriteOpenGLBackend.skipDraws) return false;
        check(FakeDriver.at(ARRAY).size >= size && FakeDriver.at(ELEMENT).size >= indexSize, "drawing from a buffer without storage");
        return true;
    }

    // Either the memory the driver has mapped for this buffer now, or my own copy
    private static boolean writable(GLVertexBufferObject b, ByteBuffer memory, int target) {
        ByteBuffer mapped = FakeDriver.at(target).mapped;
        return mapped == null ? !b.isMapped() && !PersistentSpriteVbo.keep(b)
            : org.lwjgl.system.MemoryUtil.memAddress0(mapped) == org.lwjgl.system.MemoryUtil.memAddress0(memory);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
