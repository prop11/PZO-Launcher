package com.pzoptimizer;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15C;
import zombie.core.VBO.GLVertexBufferObject;

public final class SpriteOpenGLBackend {
    private static final int VERTEX_BYTES = 256 * 1024;

    private SpriteOpenGLBackend() {}

    public static long vertexCapacity(long stockCapacity) {
        if (!GL.getCapabilities().OpenGL15) {
            PZOLogger.info("[SpriteOpenGLBackend] OpenGL 1.5 unavailable, using stock sprite submission");
            return stockCapacity;
        }
        PZOLogger.info("[SpriteOpenGLBackend] Active with 256 KiB sprite batches");
        return VERTEX_BYTES;
    }

    public static ByteBuffer map(GLVertexBufferObject buffer, ByteBuffer staging, long capacity) {
        if (!GL.getCapabilities().OpenGL15) return buffer.map();
        if (staging == null) {
            return ByteBuffer.allocateDirect(Math.toIntExact(capacity)).order(ByteOrder.nativeOrder());
        }
        return staging.clear();
    }

    public static boolean upload(GLVertexBufferObject buffer, ByteBuffer staging, Buffer written, boolean indices) {
        if (!GL.getCapabilities().OpenGL15) return buffer.unmap();
        int target = indices ? GL15C.GL_ELEMENT_ARRAY_BUFFER : GL15C.GL_ARRAY_BUFFER;
        int bytes = written.position() * (indices ? Short.BYTES : Float.BYTES);
        // Reuse the game's buffer names. Orphan their storage so earlier draws can finish on the GPU.
        GL15C.glBufferData(target, staging.capacity(), GL15C.GL_STREAM_DRAW);
        if (!indices) MemoryLog.uploads++;
        MemoryLog.uploadedBytes += staging.capacity();
        if (bytes != 0) {
            staging.limit(bytes);
            try {
                GL15C.glBufferSubData(target, 0, staging);
            } finally {
                staging.clear();
            }
        }
        return true;
    }
}
