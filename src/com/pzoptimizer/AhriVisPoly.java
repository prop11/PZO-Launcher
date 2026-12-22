package com.pzoptimizer;

import java.nio.FloatBuffer;
import java.util.HashMap;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Stage 3 world pass: streams visibility polygon chunks through a 4-buffer orphaned VBO ring with a pre-bound VAO
 * instead of overwriting one in-flight VBO with glBufferSubData and re-configuring vertex pointers per chunk.
 * Never uses persistently mapped buffers so Intel integrated graphics remain unaffected.
 */
public final class AhriVisPoly {
    private static final int RING = 4;
    private static final int STRIDE_FLOATS = 5;
    private static final int STRIDE_BYTES = STRIDE_FLOATS * Float.BYTES;
    private static volatile boolean failed;
    private static boolean announced;
    private static final HashMap<Long, Ring> rings = new HashMap<>();
    private static volatile Ring active;
    static volatile long draws, vertices;

    private static final class Ring {
        final long window;
        final GLCapabilities caps;
        final int[] vaos = new int[RING], vbos = new int[RING], capacities = new int[RING];
        int cursor;

        Ring(long window, GLCapabilities caps) {
            this.window = window;
            this.caps = caps;
        }

        void release() {
            for (int i = 0; i < RING; i++) {
                if (vaos[i] != 0) GL30C.glDeleteVertexArrays(vaos[i]);
                if (vbos[i] != 0) GL15C.glDeleteBuffers(vbos[i]);
            }
        }
    }

    private AhriVisPoly() {}

    /** Replaces VisibilityPolygon2$Drawer$PolygonData.draw() when active. Returns false to run stock. */
    public static boolean draw(FloatBuffer data) {
        if (failed || data == null || AhriBenchSwitches.stockWorld || ViewpointStanddownGovernor.ownViewNow()) {
            return false;
        }
        int floats = data.limit();
        int count = floats / STRIDE_FLOATS;
        if (count <= 0) return true;
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (!caps.OpenGL30) return false;
            long window = GLFW.glfwGetCurrentContext();
            Ring ring = active;
            if (ring == null || ring.caps != caps || ring.window != window) ring = ensureRing(window, caps);
            int slot = ring.cursor;
            ring.cursor = (ring.cursor + 1) % RING;
            int bytes = floats * Float.BYTES;
            int cap = Math.max(ring.capacities[slot], Math.max(bytes, 15360 * Float.BYTES));

            AhriGlState.invalidate();
            AhriGlState.bindVertexArray(ring.vaos[slot]);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, ring.vbos[slot]);
            // Orphan previous storage before writing so the driver never stalls on an in-flight chunk
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, cap, GL15C.GL_STREAM_DRAW);
            ring.capacities[slot] = cap;
            GL15C.glBufferSubData(GL15C.GL_ARRAY_BUFFER, 0L, data);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, count);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            AhriGlState.bindVertexArray(0);
            AhriGlState.invalidate();

            draws++;
            vertices += count;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Streaming visibility polygon through orphaned VAO ring");
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            PZOLogger.warn("[Ahri] Visibility polygon pass off for this session: " + t);
            try {
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
                GL30C.glBindVertexArray(0);
                AhriGlState.invalidate();
                releaseCurrent();
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private static synchronized Ring ensureRing(long window, GLCapabilities caps) {
        if (window == 0L) throw new IllegalStateException("Visibility polygon has no current context");
        Ring ring = rings.get(window);
        if (ring != null && ring.caps == caps) return active = ring;
        if (ring != null) releaseCurrent();
        ring = new Ring(window, caps);
        rings.put(window, ring);
        active = ring;
        for (int i = 0; i < RING; i++) {
            ring.vaos[i] = GL30C.glGenVertexArrays();
            ring.vbos[i] = GL15C.glGenBuffers();
            if (ring.vaos[i] == 0 || ring.vbos[i] == 0) throw new IllegalStateException("Could not allocate visibility polygon VAO/VBO");
            GL30C.glBindVertexArray(ring.vaos[i]);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, ring.vbos[i]);
            GL20C.glEnableVertexAttribArray(0);
            GL20C.glEnableVertexAttribArray(1);
            GL20C.glEnableVertexAttribArray(2);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, STRIDE_BYTES, 0L);
            GL20C.glVertexAttribPointer(1, 1, GL11C.GL_FLOAT, false, STRIDE_BYTES, 12L);
            GL20C.glVertexAttribPointer(2, 1, GL11C.GL_FLOAT, false, STRIDE_BYTES, 16L);
        }
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        GL30C.glBindVertexArray(0);
        AhriGlState.invalidate();
        return ring;
    }

    static synchronized void releaseCurrent() {
        Ring ring = rings.remove(GLFW.glfwGetCurrentContext());
        if (ring != null) {
            if (active == ring) active = null;
            ring.release();
            AhriGlState.invalidate();
        }
    }

    /** Display destroys its old context when recreating the window, as well as on shutdown. */
    public static void destroyWindow(long window) {
        try {
            synchronized (AhriVisPoly.class) {
                Ring ring = rings.remove(window);
                if (ring != null) {
                    if (active == ring) active = null;
                    // If the context is no longer current, its destruction releases its GL objects.
                    if (window == GLFW.glfwGetCurrentContext()) {
                        ring.release();
                        AhriGlState.invalidate();
                    }
                }
            }
        } catch (Throwable t) {
            PZOLogger.warn("[Ahri] Visibility polygon cleanup: " + t);
        } finally {
            try {
                if (LaunchOptimization.AHRI_SPRITE_SHADER.enabled()) AhriSpriteShader.releaseWindow(window);
            } catch (Throwable t) {
                PZOLogger.warn("[Ahri] World sprite shader cleanup: " + t);
            } finally {
                GLFW.glfwDestroyWindow(window);
            }
        }
    }

    static String diagnosticJson() {
        return "{\"draws\": " + draws + ", \"vertices\": " + vertices + ", \"failed\": " + failed + "}";
    }
}
