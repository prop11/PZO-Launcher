package com.pzoptimizer;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GLCapabilities;
import zombie.core.VBO.GLVertexBufferObject;

/**
 * Ahri's sprite buffers. They are allocated once with the ring (PersistentSpriteVbo); a buffer that can't be gets new
 * storage every batch. A 2 GB card that ran full crashed the game with the second way in use, so it now checks
 * that the driver gave it the memory and leaves the batch out when it didn't.
 */
public final class SpriteOpenGLBackend {
    private static final int GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX = 0x9047;
    private static final int TEXTURE_FREE_MEMORY_ATI = 0x87FC;

    /** The driver had no memory for this batch, so its sprites are not drawn (read by the patched drawElements). */
    public static boolean skipDraws;

    // Mine, not the ring's own list: that one can hold memory the driver has taken back since. Render thread only
    private static final IdentityHashMap<GLVertexBufferObject, ByteBuffer> stagings = new IdentityHashMap<>();

    private static int bufferKb;
    private static long skipped;

    private SpriteOpenGLBackend() {}

    public static long vertexCapacity(long stockCapacity) {
        if (!GL.getCapabilities().OpenGL15) {
            PZOLogger.info("[SpriteOpenGLBackend] OpenGL 1.5 unavailable, using stock sprite submission");
            return stockCapacity;
        }
        int chosen = PZOConfig.getAhriSpriteBufferKb();
        String why = "chosen in the settings";
        bufferKb = chosen;
        if (chosen == 0) {
            String renderer = "";
            long vram = -1;
            try {
                renderer = String.valueOf(GL11C.glGetString(GL11C.GL_RENDERER));
                vram = videoMemoryMb(renderer);
            } catch (Throwable t) {
                PZOLogger.warn("[SpriteOpenGLBackend] Video memory not readable: " + t);
            }
            boolean integrated = PersistentSpriteVbo.intelIntegrated() || ChunkTextureKeep.isIntegratedGpu(renderer);
            bufferKb = SpriteBufferSize.auto(vram, integrated);
            why = "Auto: " + renderer + ", " + (integrated ? "built-in graphics" : vram > 0 ? vram + " MB" : "video memory unknown");
        }
        PZOLogger.info("[SpriteOpenGLBackend] Active with " + bufferKb + " KB sprite buffers (" + why + ")");
        return bufferKb * 1024L;
    }

    // The card the game really draws on when the driver says; the probe's largest card otherwise
    private static long videoMemoryMb(String renderer) {
        GLCapabilities caps = GL.getCapabilities();
        if (caps.GL_NVX_gpu_memory_info) {
            int kb = GL11C.glGetInteger(GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX);
            if (kb > 0) return kb / 1024;
        }
        long probed = SpriteBufferSize.vramMb(HardwareProbe.getRealSummary());
        if (probed > 0) return probed;
        if (caps.GL_ATI_meminfo) {
            int[] kb = new int[4];
            GL11C.glGetIntegerv(TEXTURE_FREE_MEMORY_ATI, kb);
            if (kb[0] > 0) return kb[0] / 1024;
        }
        return -1;
    }

    static int bufferKb() {
        return bufferKb;
    }

    public static ByteBuffer map(GLVertexBufferObject buffer, ByteBuffer previous, long capacity) {
        if (!GL.getCapabilities().OpenGL15 || PersistentSpriteVbo.keep(buffer)) return buffer.map();
        ByteBuffer staging = stagings.get(buffer);
        if (staging == null) {
            staging = ByteBuffer.allocateDirect(Math.toIntExact(capacity)).order(ByteOrder.nativeOrder());
            stagings.put(buffer, staging);
        }
        return staging.clear();
    }

    public static boolean upload(GLVertexBufferObject buffer, ByteBuffer staging, Buffer written, boolean indices) {
        if (!indices) skipDraws = false;
        if (!GL.getCapabilities().OpenGL15 || PersistentSpriteVbo.keep(buffer) || buffer.isMapped()) return buffer.unmap();
        int target = indices ? GL15C.GL_ELEMENT_ARRAY_BUFFER : GL15C.GL_ARRAY_BUFFER;
        int bytes = written.position() * (indices ? Short.BYTES : Float.BYTES);
        if (bytes == 0) return true; // nothing to draw from it
        // Reuse the game's buffer names. Orphan their storage so earlier draws can finish on the GPU.
        GL15C.glBufferData(target, staging.capacity(), GL15C.GL_STREAM_DRAW);
        if (refused(target, staging.capacity())) {
            skipDraws = true;
            if (skipped++ % 1000 == 0) {
                PZOLogger.warn("[SpriteOpenGLBackend] The graphics card is out of video memory, sprites left out of a batch ("
                    + skipped + " so far)");
            }
            return true;
        }
        if (!indices) MemoryLog.uploads++;
        MemoryLog.uploadedBytes += staging.capacity();
        staging.limit(bytes);
        try {
            GL15C.glBufferSubData(target, 0, staging);
        } finally {
            staging.clear();
        }
        return true;
    }

    // An older error can still be waiting and hide this one, so any error has the buffer's real size checked
    private static boolean refused(int target, int wanted) {
        int error = GL11C.glGetError();
        if (error == GL11C.GL_NO_ERROR) return false;
        boolean full = false;
        for (int i = 0; i < 8 && error != GL11C.GL_NO_ERROR; i++) {
            full |= error == GL11C.GL_OUT_OF_MEMORY;
            error = GL11C.glGetError();
        }
        return full || GL15C.glGetBufferParameteri(target, GL15C.GL_BUFFER_SIZE) < wanted;
    }
}
