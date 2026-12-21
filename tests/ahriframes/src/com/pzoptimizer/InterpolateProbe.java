package com.pzoptimizer;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryUtil;

/** Makes every inner captured image from its two neighbours and compares it with the real one. */
final class InterpolateProbe {
    // Frames to each neighbour: a capture runs at hundreds of FPS, players who need this don't
    private static final int STEP = Integer.getInteger("step", 1);
    private static int w, h;

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
        System.exit(0);
    }

    private static void run(String[] args) throws Exception {
        if (!GLFW.glfwInit()) throw new IllegalStateException("GLFW init");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        long window = GLFW.glfwCreateWindow(64, 64, "Ahri interpolation", 0, 0);
        if (window == 0) throw new IllegalStateException("hidden GL context");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        File out = new File(args[0]);
        out.mkdirs();
        for (int i = 1; i < args.length; i++) sequence(new File(args[i]), out);
        GLFW.glfwDestroyWindow(window);
        GLFW.glfwTerminate();
    }

    private static void sequence(File folder, File out) throws Exception {
        String json = java.nio.file.Files.readString(new File(folder, "frames.json").toPath());
        w = number(json, "\"width\": (\\d+)");
        h = number(json, "\"height\": (\\d+)");
        List<AhriFrame> frames = new ArrayList<>();
        for (String line : json.split("\n")) if (line.startsWith("{\"number\"")) frames.add(parse(line));
        int[] tex = new int[frames.size()];
        ByteBuffer[] real = new ByteBuffer[frames.size()];
        for (int i = 0; i < tex.length; i++) {
            real[i] = MemoryUtil.memAlloc(w * h * 4);
            try (var in = FileChannel.open(Path.of(folder.getPath(), String.format("%03d.raw", i)))) {
                while (real[i].hasRemaining() && in.read(real[i]) >= 0) { }
            }
            real[i].flip();
            tex[i] = AhriComposition.colorTexture(w, h);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex[i]);
            GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, w, h, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, real[i]);
        }
        int target = AhriComposition.colorTexture(w, h);
        int fbo = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, target, 0);
        GL11C.glViewport(0, 0, w, h);
        GL11C.glDisable(GL11C.GL_BLEND);
        GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        AhriInterpolator made = new AhriInterpolator();
        // -Dvariants="RATIO 0.6,SINGLE 1;NO_MOVERS": other settings to score next to the shipped ones
        String[] names = System.getProperty("variants", "NO_MOVERS").split(";");
        String[] defines = new String[names.length];
        for (int i = 0; i < names.length; i++) defines[i] = "#define " + names[i].replace(",", "\n#define ") + "\n";
        var others = new AhriInterpolator[names.length];
        double[] otherSum = new double[names.length];
        for (int i = 0; i < names.length; i++) others[i] = new AhriInterpolator(defines[i]);
        ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
        int query = GL33C.glGenQueries();
        double[] sum = new double[4];
        int n = 0, worst = 1;
        double worstMse = -1;
        long gpu = 0;
        System.out.println(folder.getParentFile().getName() + "/" + folder.getName() + " " + w + "x" + h + ", " + tex.length + " frames, neighbours " + STEP + " apart, " + (frames.get(frames.size() - 1).builtNs - frames.get(0).builtNs) / 1000000 * STEP / Math.max(1, frames.size() - 1) + " ms");
        for (int i = STEP; !Boolean.getBoolean("aheadOnly") && i + STEP < tex.length; i++) {
            AhriFrame a = frames.get(i - STEP), mid = frames.get(i), b = frames.get(i + STEP);
            if (!a.sameViews(b) || a.players != 1) continue;
            float t = progress(a, mid, b);
            // Only a frame that really lies between its neighbours says anything about frames in between
            if (t < 0.15f || t > 0.85f || offPath(a, mid, b, t) > 1f) continue;
            GL33C.glBeginQuery(GL33C.GL_TIME_ELAPSED, query);
            made.prepare(tex[i - STEP], a, tex[i + STEP], b, w, h);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
            made.draw(tex[i - STEP], a, tex[i + STEP], b, t);
            GL33C.glEndQuery(GL33C.GL_TIME_ELAPSED);
            read(pixels);
            int error = GL11C.glGetError();
            if (error != 0) throw new IllegalStateException("GL error 0x" + Integer.toHexString(error));
            if (n > 0) gpu += GL33C.glGetQueryObjecti64(query, GL33C.GL_QUERY_RESULT);
            double mine = mse(pixels, real[i], null), hold = mse(real[i - STEP], real[i], null), mix = mse(real[i - STEP], real[i], real[i + STEP]);
            // The camera drawn half a frame off would show here: the still world of the frame before, moved
            sum[0] += mine;
            sum[1] += hold;
            sum[2] += mix;
            n++;
            for (int k = 0; k < others.length; k++) {
                var copy = MemoryUtil.memAlloc(w * h * 4);
                others[k].prepare(tex[i - STEP], a, tex[i + STEP], b, w, h);
                others[k].draw(tex[i - STEP], a, tex[i + STEP], b, t);
                read(copy);
                otherSum[k] += mse(copy, real[i], null);
                MemoryUtil.memFree(copy);
            }
            if (mine > worstMse) {
                worstMse = mine;
                worst = i;
                save(new File(out, folder.getName() + "_worst_made.png"), pixels);
                save(new File(out, folder.getName() + "_worst_real.png"), real[i]);
                saveDiff(new File(out, folder.getName() + "_worst_diff.png"), pixels, real[i]);
            }
            float[] still = new float[3];
            b.still(a, 0, still);
            System.out.printf(Locale.ROOT, "  %02d t %.2f shift %6.2f %6.2f scale %.4f movers %3d | made %.1f dB, held %.1f, mixed %.1f%n",
                i, t, still[1], still[2], still[0], made.moversUsed, psnr(mine), psnr(hold), psnr(mix));
        }
        if (n > 0) System.out.printf(Locale.ROOT, "  mean made %.2f dB, held %.2f, mixed %.2f, GPU %.3f ms, worst frame %d%n",
            psnr(sum[0] / n), psnr(sum[1] / n), psnr(sum[2] / n), gpu / 1e6 / Math.max(1, n - 1), worst);
        for (int k = 0; k < others.length && n > 0; k++) System.out.printf(Locale.ROOT, "    %s: %.2f dB%n", names[k], psnr(otherSum[k] / n));
        ahead(folder, out, frames, tex, real, made, fbo, pixels);
        for (int k = 0; k < others.length; k++) {
            System.out.println("    " + names[k]);
            ahead(folder, null, frames, tex, real, others[k], fbo, pixels);
        }
        for (ByteBuffer r : real) MemoryUtil.memFree(r);
        GL11C.glDeleteTextures(tex);
        MemoryUtil.memFree(pixels);
    }

    /**
     * The way the game shows them: made of the newest frame and the one before, for a moment before the next. That next
     * one is only used for its positions, as in the game. Scored next to showing the newest one twice and to waiting
     * for the next picture.
     */
    private static void ahead(File folder, File out, List<AhriFrame> frames, int[] tex, ByteBuffer[] real, AhriInterpolator made, int fbo, ByteBuffer pixels) throws Exception {
        double[] sum = new double[4], near = new double[2];
        double worst = -1;
        int n = 0;
        AhriFrame to = new AhriFrame();
        for (int i = STEP * 3; i + STEP < tex.length; i++) {
            int a = i - STEP * 3, b = i - STEP, c = i + STEP;
            AhriFrame last = frames.get(a), now = frames.get(b), mid = frames.get(i), next = frames.get(c);
            if (now.players != 1 || !now.sameViews(last) || !next.sameViews(now) || !now.follows(last) || !next.follows(now)) continue;
            float t = progress(now, mid, next);
            if (t < 0.15f || t > 0.85f || offPath(now, mid, next, t) > 1f) continue;
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
            for (int k = 0; k < 2; k++) {
                to.after(last, now, k == 0 ? next : null, t);
                made.ahead(tex[a], last, tex[b], now, to, w, h);
                read(pixels);
                double mse = mse(pixels, real[i], null);
                sum[k] += mse;
                if (k == 0) near[0] += player(pixels, real[i]);
                if (k == 0 && out != null && mse > worst) {
                    worst = mse;
                    save(new File(out, folder.getName() + "_ahead_made.png"), pixels);
                    save(new File(out, folder.getName() + "_ahead_real.png"), real[i]);
                    saveDiff(new File(out, folder.getName() + "_ahead_diff.png"), pixels, real[i]);
                }
            }
            made.prepare(tex[b], now, tex[c], next, w, h);
            GL11C.glViewport(0, 0, w, h);
            made.draw(tex[b], now, tex[c], next, t);
            read(pixels);
            sum[2] += mse(pixels, real[i], null);
            sum[3] += mse(real[b], real[i], null);
            near[1] += player(real[b], real[i]);
            n++;
        }
        if (n > 0) System.out.printf(Locale.ROOT, "  ahead of the newest frame: %.2f dB, without the next positions %.2f, waiting for the next picture %.2f, nothing made %.2f (%d frames)%n",
            psnr(sum[0] / n), psnr(sum[1] / n), psnr(sum[2] / n), psnr(sum[3] / n), n);
        if (n > 0) System.out.printf(Locale.ROOT, "  around the player: %.2f dB, nothing made %.2f%n", psnr(near[0] / n), psnr(near[1] / n));
    }

    // The camera keeps the player a bit under the middle
    private static double player(ByteBuffer a, ByteBuffer against) {
        long total = 0;
        int n = 0;
        for (int y = h / 2 - 200; y < h / 2 + 60; y++) for (int x = w / 2 - 100; x < w / 2 + 100; x++) for (int c = 0; c < 3; c++, n++) {
            int at = (y * w + x) * 4 + c, d = (a.get(at) & 255) - (against.get(at) & 255);
            total += d * d;
        }
        return total / (double) n;
    }

    // Where the real middle frame sits between its neighbours, from the camera if it moved, else from the clock
    private static float progress(AhriFrame a, AhriFrame mid, AhriFrame b) {
        float dx = b.cameraX[0] - a.cameraX[0], dy = b.cameraY[0] - a.cameraY[0];
        float length = dx * dx + dy * dy;
        if (length > 0.5f) return Math.clamp(((mid.cameraX[0] - a.cameraX[0]) * dx + (mid.cameraY[0] - a.cameraY[0]) * dy) / length, 0f, 1f);
        return (float) ((mid.builtNs - a.builtNs) / (double) (b.builtNs - a.builtNs));
    }

    private static float offPath(AhriFrame a, AhriFrame mid, AhriFrame b, float t) {
        float x = a.cameraX[0] + (b.cameraX[0] - a.cameraX[0]) * t - mid.cameraX[0];
        float y = a.cameraY[0] + (b.cameraY[0] - a.cameraY[0]) * t - mid.cameraY[0];
        return (float) Math.hypot(x, y) / mid.zoom[0];
    }

    private static AhriFrame parse(String line) {
        AhriFrame f = new AhriFrame();
        f.number = Long.parseLong(group(line, "\"number\": (\\d+)"));
        f.builtNs = Long.parseLong(group(line, "\"built_ns\": (\\d+)"));
        Matcher view = Pattern.compile("\"rect\": \\[(\\d+), (\\d+), (\\d+), (\\d+)], \"camera\": \\[([-\\d.]+), ([-\\d.]+)], \"zoom\": ([\\d.]+)").matcher(line);
        while (view.find()) {
            int i = f.players++;
            f.left[i] = Integer.parseInt(view.group(1));
            f.top[i] = Integer.parseInt(view.group(2));
            f.width[i] = Integer.parseInt(view.group(3));
            f.height[i] = Integer.parseInt(view.group(4));
            f.cameraX[i] = Float.parseFloat(view.group(5));
            f.cameraY[i] = Float.parseFloat(view.group(6));
            f.zoom[i] = Float.parseFloat(view.group(7));
        }
        Matcher mover = Pattern.compile("\\[(-?\\d+), (\\d), ([-\\d.]+), ([-\\d.]+)]").matcher(line.substring(line.indexOf("\"movers\"")));
        while (mover.find()) f.add(Integer.parseInt(mover.group(1)), Integer.parseInt(mover.group(2)),
            Float.parseFloat(mover.group(3)), Float.parseFloat(mover.group(4)));
        return f;
    }

    private static int number(String text, String pattern) {
        return Integer.parseInt(group(text, pattern));
    }

    private static String group(String text, String pattern) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        if (!m.find()) throw new IllegalStateException("not in frames.json: " + pattern);
        return m.group(1);
    }

    private static void read(ByteBuffer into) {
        GL11C.glReadPixels(0, 0, w, h, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, into);
    }

    // against alone, or the average of a and c when c is given
    private static double mse(ByteBuffer a, ByteBuffer against, ByteBuffer c) {
        long total = 0;
        for (int i = 0; i < w * h * 4; i++) {
            if ((i & 3) == 3) continue;
            int v = a.get(i) & 255;
            if (c != null) v = (v + (c.get(i) & 255)) / 2;
            int d = v - (against.get(i) & 255);
            total += d * d;
        }
        return total / (double) (w * h * 3L);
    }

    private static double psnr(double mse) {
        return mse <= 0 ? 99 : 10 * Math.log10(255 * 255 / mse);
    }

    private static void save(File file, ByteBuffer rgba) throws Exception {
        write(file, rgba, null);
    }

    private static void saveDiff(File file, ByteBuffer a, ByteBuffer b) throws Exception {
        write(file, a, b);
    }

    private static void write(File file, ByteBuffer a, ByteBuffer b) throws Exception {
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int at = ((h - 1 - y) * w + x) * 4, rgb = 0;
                for (int k = 0; k < 3; k++) {
                    int v = a.get(at + k) & 255;
                    if (b != null) v = Math.min(255, Math.abs(v - (b.get(at + k) & 255)) * 4);
                    rgb = rgb << 8 | v;
                }
                row[x] = rgb;
            }
            image.setRGB(0, y, w, 1, row, 0, w);
        }
        ImageIO.write(image, "png", file);
    }
}
