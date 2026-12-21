package com.pzoptimizer;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.system.MemoryUtil;

/**
 * Benchmark only: keeps a run of finished world images with their camera and movers, then writes them out as raw RGBA
 * (bottom row first) and frames.json. bench/ahri_interpolate.py makes every second one from its neighbours and
 * compares it with the real one.
 */
final class AhriFrameCapture {
    private record Shot(ByteBuffer pixels, AhriFrame frame, long shownNs) {}

    private static volatile int wanted;
    private static volatile File folder;
    private static List<Shot> shots = new ArrayList<>();
    static volatile int writing;

    private AhriFrameCapture() {}

    static void start(File to, int count) {
        folder = to;
        wanted = count;
    }

    /** Render thread, once the frame's world image is in the history. */
    static void frame() {
        int count = wanted;
        if (count == 0) return;
        if (!AhriComposition.ready(1)) {
            // A gap would make two frames look like neighbours
            shots.forEach(shot -> MemoryUtil.memFree(shot.pixels));
            shots.clear();
            return;
        }
        int w = AhriComposition.width(), h = AhriComposition.height();
        ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
        int before = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, AhriComposition.texture(0));
        GL11C.glPixelStorei(GL11C.GL_PACK_ALIGNMENT, 4);
        GL11C.glGetTexImage(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, before);
        AhriFrame copy = new AhriFrame();
        copy.copyFrom(AhriComposition.frame(0));
        shots.add(new Shot(pixels, copy, System.nanoTime()));
        if (shots.size() < count) return;
        wanted = 0;
        List<Shot> done = shots;
        shots = new ArrayList<>();
        File to = folder;
        writing++;
        Thread writer = new Thread(() -> write(done, to, w, h), "PZO-AhriFrameCapture");
        writer.setDaemon(true);
        writer.start();
    }

    private static void write(List<Shot> shots, File to, int w, int h) {
        try {
            to.mkdirs();
            var json = new StringBuilder("{\"width\": " + w + ", \"height\": " + h + ", \"frames\": [\n");
            for (int i = 0; i < shots.size(); i++) {
                Shot shot = shots.get(i);
                try (FileChannel out = FileChannel.open(Path.of(to.getPath(), String.format(Locale.ROOT, "%03d.raw", i)),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    while (shot.pixels.hasRemaining()) out.write(shot.pixels);
                }
                if (i > 0) json.append(",\n");
                json.append(json(shot.frame, shot.shownNs));
            }
            try (var out = new PrintWriter(new File(to, "frames.json"), java.nio.charset.StandardCharsets.UTF_8)) {
                out.print(json.append("\n]}\n"));
            }
            PZOLogger.info("[Ahri] " + shots.size() + " world images written to " + to);
        } catch (IOException e) {
            PZOLogger.warn("[Ahri] World images not written: " + e);
        } finally {
            shots.forEach(shot -> MemoryUtil.memFree(shot.pixels));
            writing--;
        }
    }

    private static String json(AhriFrame f, long shownNs) {
        var s = new StringBuilder(String.format(Locale.ROOT, "{\"number\": %d, \"built_ns\": %d, \"shown_ns\": %d, \"paused\": %b, \"views\": [",
            f.number, f.builtNs, shownNs, f.paused));
        for (int i = 0; i < f.players; i++) {
            s.append(i > 0 ? ", " : "").append(String.format(Locale.ROOT, "{\"rect\": [%d, %d, %d, %d], \"camera\": [%.4f, %.4f], \"zoom\": %.6f}",
                f.left[i], f.top[i], f.width[i], f.height[i], f.cameraX[i], f.cameraY[i], f.zoom[i]));
        }
        s.append("], \"movers\": [");
        for (int i = 0; i < f.movers; i++) {
            s.append(i > 0 ? ", " : "").append(String.format(Locale.ROOT, "[%d, %d, %.3f, %.3f]",
                f.moverId[i], f.moverKind[i], f.moverX[i], f.moverY[i]));
        }
        return s.append("]}").toString();
    }
}
