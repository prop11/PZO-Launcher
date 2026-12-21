package com.pzoptimizer;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GLCapabilities;

/**
 * A line in pzo_engine.log every 10 seconds with video and program memory, so a report shows whether memory ran out
 * before the game closed. Everything here runs on the render thread.
 */
final class MemoryLog {

    private static final long INTERVAL_NS = 10_000_000_000L;
    private static final long MB = 1024 * 1024;

    // Sprite buffers handed to the driver since the last line
    static int uploads;
    static long uploadedBytes;

    private static final int[] kb = new int[4];
    private static long next, started;
    private static int frames;
    private static boolean announced, failed;
    private static com.sun.management.OperatingSystemMXBean os;

    private MemoryLog() {}

    static void frame() {
        frames++;
        long now = System.nanoTime();
        if (failed || (next != 0 && now - next < 0)) return;
        try {
            if (next != 0) write(now);
            else os = ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean b ? b : null;
        } catch (Throwable t) {
            failed = true;
            PZOLogger.warn("[Memory] Stopped: " + t);
        }
        started = now;
        next = now + INTERVAL_NS;
        frames = uploads = 0;
        uploadedBytes = 0;
    }

    private static void write(long now) {
        if (!announced) {
            announced = true;
            PZOLogger.info("[Memory] Graphics: " + GL11C.glGetString(GL11C.GL_RENDERER) + ", driver " + GL11C.glGetString(GL11C.GL_VERSION));
        }
        Runtime rt = Runtime.getRuntime();
        StringBuilder b = new StringBuilder("[Memory] ").append(video()).append(", program ");
        b.append(os == null ? "?" : os.getCommittedVirtualMemorySize() / MB).append(" MB (Java ")
            .append((rt.totalMemory() - rt.freeMemory()) / MB).append(" MB), Windows has ")
            .append(os == null ? "?" : os.getFreeMemorySize() / MB).append(" MB free, sprites ").append(spriteMode());
        if (uploads > 0) {
            double seconds = (now - started) / 1e9;
            b.append(String.format(Locale.ROOT, " (%.1f uploads a frame, %.0f MB/s)", uploads / (double) Math.max(1, frames),
                uploadedBytes / (double) MB / seconds));
        }
        PZOLogger.info(b.toString());
    }

    static String spriteMode() {
        int ahriKb = SpriteOpenGLBackend.bufferKb();
        return (ahriKb > 0 ? "Ahri " + ahriKb + " KB, " : "")
            + (PersistentSpriteVbo.isActive() && uploads == 0 ? "mapped once" : ahriKb > 0 ? "new storage each batch" : "stock");
    }

    private static String video() {
        GLCapabilities caps = GL.getCapabilities();
        if (caps.GL_NVX_gpu_memory_info) {
            return "video " + read(0x9049) / 1024 + " of " + read(0x9048) / 1024 + " MB free, moved out "
                + read(0x904A) + " times (" + read(0x904B) / 1024 + " MB)";
        }
        if (caps.GL_ATI_meminfo) return "video " + read(0x87FC) / 1024 + " MB free"; // TEXTURE_FREE_MEMORY_ATI
        return "video not readable";
    }

    private static long read(int name) {
        kb[0] = 0;
        GL11C.glGetIntegerv(name, kb);
        return kb[0] & 0xffffffffL;
    }
}
