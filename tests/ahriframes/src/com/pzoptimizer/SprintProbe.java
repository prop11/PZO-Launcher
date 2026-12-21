package com.pzoptimizer;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;
import org.lwjglx.opengl.Display;

/** A made up sprint: the runner stays in the middle, arms and legs swing, the road rushes past. Captures have no sprint. */
final class SprintProbe {
    private static final int W = 640, H = 360, SCALE = 3;
    private static final double[][] COLORS = {{.25, .3, .45}, {.6, .2, .2}, {.8, .62, .5}, {.3, .22, .15}, {.12, .12, .13}};

    public static void main(String[] args) throws Exception {
        GLFW.glfwInit();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwMakeContextCurrent(GLFW.glfwCreateWindow(W, H, "Sprint", 0, 0));
        Display.capabilities = GL.createCapabilities();
        String[] names = System.getProperty("variants", "NO_SNAP").split(";");
        var made = new AhriInterpolator[names.length];
        for (int i = 0; i < names.length; i++) made[i] = new AhriInterpolator("#define " + names[i].replace(",", "\n#define ") + "\n");
        int target = AhriComposition.colorTexture(W, H), fbo = AhriComposition.target(target, 0);
        ByteBuffer got = MemoryUtil.memAlloc(W * H * 4);
        for (double[] move : new double[][] {{4, 2}, {8, 4}, {14, 7}}) {
            double[] sum = new double[names.length + 1], worst = new double[names.length + 1];
            int[] specks = new int[names.length + 1];
            int phases = 12;
            for (int p = 0; p < phases; p++) {
                double t = 40 + p * 3.7;
                AhriFrame a = frame(t - 1, move, true), b = frame(t, move, true), next = frame(t + 1, move, true), to = new AhriFrame();
                ByteBuffer pa = picture(a, t - 1), pb = picture(b, t), right = picture(frame(t + 0.5, move, false), t + 0.5);
                int ta = texture(pa), tb = texture(pb);
                var sheet = new BufferedImage(130 * SCALE * (names.length + 2), 170 * SCALE, BufferedImage.TYPE_INT_RGB);
                for (int k = 0; k <= names.length; k++) {
                    ByteBuffer shown = pb;
                    if (k < names.length) {
                        to.after(a, b, next, 0.5f);
                        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
                        made[k].ahead(ta, a, tb, b, to, W, H);
                        GL11C.glReadPixels(0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, got);
                        shown = got;
                    }
                    double e = 0;
                    int n = 0;
                    for (int y = 90; y < 260; y++) for (int x = 255; x < 385; x++) {
                        double worstPart = 0;
                        for (int c = 0; c < 3; c++, n++) {
                            int at = ((H - 1 - y) * W + x) * 4 + c, d = (shown.get(at) & 255) - (right.get(at) & 255);
                            e += d * d;
                            worstPart = Math.max(worstPart, Math.abs(d));
                        }
                        if (worstPart > 40) specks[k]++;
                    }
                    sum[k] += e / n;
                    worst[k] = Math.max(worst[k], e / n);
                    paste(sheet, k, shown);
                }
                paste(sheet, names.length + 1, right);
                if (p == 5) ImageIO.write(sheet, "png", new File(System.getProperty("dump"), "sprint_" + (int) move[0] + ".png"));
                GL11C.glDeleteTextures(new int[] {ta, tb});
                for (ByteBuffer x : new ByteBuffer[] {pa, pb, right}) MemoryUtil.memFree(x);
            }
            for (int k = 0; k <= names.length; k++) System.out.printf(Locale.ROOT, "road %2.0f px a frame, around the runner: %.2f dB, worst %.2f, %4d clearly wrong pixels  %s%n",
                move[0], db(sum[k] / phases), db(worst[k]), specks[k] / phases, k < names.length ? names[k] : "nothing made");
        }
        int error = GL11C.glGetError();
        System.exit(error);
    }

    private static double db(double mse) {
        return 10 * Math.log10(255 * 255 / mse);
    }

    private static AhriFrame frame(double t, double[] move, boolean real) {
        AhriFrame f = new AhriFrame();
        f.number = (long) t;
        f.players = 1;
        f.width[0] = W;
        f.height[0] = H;
        f.zoom[0] = 1f;
        // The game cuts the camera to whole pixels, not the runner
        double x = 20000.3 + move[0] * 0.97 * t, y = 90000.4 + move[1] * 0.97 * t;
        f.cameraX[0] = (float) (real ? Math.floor(x) : x);
        f.cameraY[0] = (float) (real ? Math.floor(y) : y);
        f.add(11, AhriFrame.CHARACTER, (float) (x + 320), (float) (y + 235));
        return f;
    }

    private static ByteBuffer picture(AhriFrame f, double t) {
        ByteBuffer out = MemoryUtil.memAlloc(W * H * 4);
        double s = Math.sin(t * 0.16), c = Math.cos(t * 0.16), px = f.moverX[0], py = f.moverY[0];
        // from, to, thickness, color: far limbs first
        double[][] parts = {
            {-3, -105, -20 * s, -80, 6, 1}, {-20 * s, -80, -32 * s + 6, -72 - 10 * s, 5, 2},
            {0, -62, -22 * s, -34, 8, 0}, {-22 * s, -34, -34 * s - 8, -4 - 14 * Math.max(0, c), 7, 0}, {-34 * s - 8, -4 - 14 * Math.max(0, c), -34 * s + 2, -2 - 14 * Math.max(0, c), 5, 4},
            {0, -62, 3, -108, 13, 1}, {5, -126, 6, -130, 11, 3},
            {0, -62, 22 * s, -34, 8, 0}, {22 * s, -34, 34 * s - 8, -4 - 14 * Math.max(0, -c), 7, 0}, {34 * s - 8, -4 - 14 * Math.max(0, -c), 34 * s + 2, -2 - 14 * Math.max(0, -c), 5, 4},
            {3, -105, 20 * s, -80, 6, 1}, {20 * s, -80, 32 * s + 6, -72 + 10 * s, 5, 2}};
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            double wx = f.cameraX[0] + x + 0.5, wy = f.cameraY[0] + y + 0.5;
            double road = 0.42 + 0.10 * noise(wx / 2, wy / 2, 1) + 0.06 * noise(wx / 25, wy / 25, 2);
            double line = Math.abs((wx - 20000) * 0.5 - (wy - 90000) + 40 - 220 * Math.rint(((wx - 20000) * 0.5 - (wy - 90000) + 40) / 220));
            double[] rgb = line < 7 ? new double[] {road * 1.4, road * 1.3, road * 0.6} : new double[] {road, road, road};
            double dx = wx - px, dy = wy - py, shade = 1 - 0.45 * Math.exp(-(dx * dx / 900 + dy * dy / 220));
            for (int k = 0; k < 3; k++) rgb[k] *= shade;
            for (double[] q : parts) {
                double ax = q[2] - q[0], ay = q[3] - q[1], along = Math.max(0, Math.min(1, ((dx - q[0]) * ax + (dy - q[1]) * ay) / Math.max(1e-6, ax * ax + ay * ay)));
                double ex = dx - q[0] - ax * along, ey = dy - q[1] - ay * along, cover = Math.max(0, Math.min(1, q[4] + 0.5 - Math.hypot(ex, ey)));
                if (cover == 0) continue;
                double cloth = 0.8 + 0.4 * noise((ex + 50) / 3, (along * Math.hypot(ax, ay) + 50) / 3, 5 + (int) q[5]);
                for (int k = 0; k < 3; k++) rgb[k] = rgb[k] * (1 - cover) + COLORS[(int) q[5]][k] * cloth * cover;
            }
            int at = ((H - 1 - y) * W + x) * 4;
            for (int k = 0; k < 3; k++) out.put(at + k, (byte) (int) (Math.min(1, rgb[k]) * 255));
            out.put(at + 3, (byte) 255);
        }
        return out;
    }

    private static double noise(double x, double y, int s) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double fx = x - ix, fy = y - iy, a = hash(ix, iy, s), b = hash(ix + 1, iy, s), c = hash(ix, iy + 1, s), d = hash(ix + 1, iy + 1, s);
        return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy;
    }

    private static double hash(int x, int y, int s) {
        int h = x * 374761393 + y * 668265263 + s * 1274126177;
        h = (h ^ h >>> 13) * 1274126177;
        return ((h ^ h >>> 16) & 0xffff) / 65535.0;
    }

    private static int texture(ByteBuffer pixels) {
        int id = AhriComposition.colorTexture(W, H);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
        GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        return id;
    }

    private static void paste(BufferedImage sheet, int column, ByteBuffer rgba) {
        for (int y = 0; y < 170 * SCALE; y++) for (int x = 0; x < 130 * SCALE; x++) {
            int at = ((H - 1 - 90 - y / SCALE) * W + 255 + x / SCALE) * 4;
            sheet.setRGB(column * 130 * SCALE + x, y, (rgba.get(at) & 255) << 16 | (rgba.get(at + 1) & 255) << 8 | rgba.get(at + 2) & 255);
        }
    }
}
