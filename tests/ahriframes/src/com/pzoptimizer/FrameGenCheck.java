package com.pzoptimizer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;
import org.lwjglx.opengl.Display;
import zombie.core.Core;
import zombie.core.PerformanceSettings;

/** Frame generation without the game: pacing on made up frame times, made up scenes, and the real path in a hidden window. */
final class FrameGenCheck {
    private static final double MS = 1e6;
    private static final int W = 640, H = 360;
    private static final double FLOOR = 22;
    private static int failures, traced;

    public static void main(String[] args) {
        try {
            pacing();
            rainTiming();
            packedColors();
            hooks();
            if (Boolean.getBoolean("pacingOnly")) System.exit(failures == 0 ? 0 : 1);
            GLFW.glfwInit();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            long window = GLFW.glfwCreateWindow(W, H, "Ahri frame generation", 0, 0);
            if (window == 0) throw new IllegalStateException("hidden GL context");
            GLFW.glfwMakeContextCurrent(window);
            Display.capabilities = GL.createCapabilities();
            scenes();
            denseCrowdCapacity();
            path(window);
            compatibility(window);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            failures++;
        }
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS: " : "FAIL: ") + what);
        if (!ok) failures++;
    }

    private static void rainTiming() {
        for (int fps : new int[] {24, 30, 40, 60, 120, 240}) {
            float step = RainSplashGovernor.animationStep(1f / fps);
            double duration = 1.0 / (step * fps);
            check(Math.abs(duration - 1.0 / 2.4) < 0.00001, "rain splash duration at " + fps + " real FPS");
            double chance = 1.0 - Math.exp(RainSplashGovernor.logMissChance(100, 1f / fps) * fps);
            check(Math.abs(chance - (1.0 - Math.pow(0.99, 30))) < 0.00001, "rain splash rate at " + fps + " real FPS");
        }
    }

    private static void packedColors() {
        int[] colors = {0xffffffff, 0xffccbbaa, 0xff818080, 0x7f812345, 0xff827412, 0xffc00000, 0x9cf0e0d0, 0x00000000};
        for (var order : new java.nio.ByteOrder[] {java.nio.ByteOrder.LITTLE_ENDIAN, java.nio.ByteOrder.BIG_ENDIAN}) {
            for (int alignment : new int[] {0, 1}) {
                ByteBuffer bytes = ByteBuffer.allocateDirect(4 * colors.length + alignment).position(alignment).slice().order(order);
                var floats = bytes.asFloatBuffer();
                boolean identical = true;
                for (int repeat = 0; repeat < 50_000; repeat++) {
                    for (int i = 0; i < colors.length; i++) SpriteQuadWriter.writeColor(floats, i, colors[i]);
                    for (int i = 0; i < colors.length; i++) identical &= bytes.getInt(i * 4) == colors[i];
                }
                check(identical, "raw sprite colors " + order + " alignment " + alignment);
            }
        }
    }

    // ---- pacing

    /** What the player gets: fresh = share of refreshes that show something new, late = real frame handed over to seen. */
    private record Run(double realMs, double shares, double fresh, double late, double lateMost, double lockedShare, int locks, int stops, String reason) {}

    /** The monitor. With vsync each image gets a refresh of its own, and a swap returns once at most queue are waiting. */
    private static final class Screen {
        final double refresh, offset = 3.7;
        final boolean vsync;
        final int queue;
        final java.util.TreeMap<Long, Boolean> shown = new java.util.TreeMap<>();
        long last = -1;

        Screen(double hz, boolean vsync, int queue) {
            refresh = 1000 / hz;
            this.vsync = vsync;
            this.queue = queue;
        }

        // Returns {swap returned, on the monitor}
        double[] show(double at) {
            long next = (long) Math.ceil((at - offset) / refresh);
            if (vsync) next = Math.max(next, last + 1);
            last = next;
            shown.put(next, true);
            return new double[] {vsync ? Math.max(at, offset + (next - queue) * refresh) : at, offset + next * refresh};
        }

        double began(double at) {
            return offset + Math.floor((at - offset) / refresh) * refresh;
        }

        double fresh(double from, double to) {
            long a = (long) Math.ceil((from - offset) / refresh), b = (long) Math.floor((to - offset) / refresh);
            return shown.subMap(a, true, b, true).size() / (double) (b - a + 1);
        }
    }

    private record Setup(boolean on, boolean limit, double game, double render, double cap, double jitter, double hz, int saysHz, boolean vsync, int queue, boolean hiccups) {
        // A driver that queues two never makes a swap wait here, so there only the system knows when a refresh begins
        boolean told() {
            return vsync && queue > 1;
        }
    }

    /**
     * The game's two threads: the game thread builds a frame, waits for the free slot, hands it over. The render thread
     * waits for one, draws it, shows it, and then maybe made ones. cap: the player's own limit. Times in ms.
     */
    private static Run simulate(Setup s, double seconds) {
        var random = new Random(7);
        var pacer = new AhriFramePacer();
        var limit = new AhriFrameCap();
        var screen = new Screen(s.hz, s.vsync, s.queue);
        long refresh = 1_000_000_000L / s.saysHz;
        double end = seconds * 1000, half = end / 2, started = 0, built = s.game, taken = 0, renderFree = 0, first = 0, last = 0, lateSum = 0, locked = 0;
        var late = new java.util.ArrayList<Double>();
        int made = 0, real = 0, locks = 0;
        boolean held = false;
        for (int i = 0; last < end; i++) {
            double draw = s.render * Math.max(0.5, 1 + s.jitter * random.nextGaussian());
            if (s.hiccups && i % 130 == 129) draw *= 4;
            // The slot is free once the render thread took the frame before
            double pushed = Math.max(built, taken);
            taken = Math.max(pushed, renderFree);
            double idle = taken - renderFree, swap = taken + draw;
            double[] seen = screen.show(swap);
            double shown = seen[0];
            limit.worked((long) (pushed * MS) + 1, (long) ((pushed - started) * MS));
            int cap = s.limit ? limit.cap((long) (pushed * MS) + 1) : 0;
            if (cap > 0 != held) {
                held = !held;
                if (held) locks++;
            }
            double wait = cap == 0 ? s.cap : Math.max(s.cap, 1000.0 / cap);
            started = Math.max(pushed, started + wait);
            double build = s.game * Math.max(0.5, 1 + s.jitter * random.nextGaussian());
            // Now and then something else gets in the way
            if (s.hiccups && i % 90 == 89) build *= 4;
            built = started + build;
            boolean count = shown > half;
            renderFree = shown + 0.05;
            if (s.on) {
                long now = (long) (shown * MS) + 1;
                if (s.told()) {
                    if (i % 30 == 0) pacer.refreshBegan((long) (screen.began(shown) * MS));
                } else if (s.vsync && shown - swap > 1) pacer.refreshed(now, refresh);
                if (limit.justHeld()) pacer.startOver();
                int n = pacer.plan(now, (long) (idle * MS), refresh, s.vsync, true);
                limit.shown(now, s.saysHz, s.vsync, true, n);
                for (int k = 0; k < n; k++) {
                    double due = Math.max(renderFree, shown + pacer.due(k) / MS);
                    if (built < due) {
                        renderFree = Math.max(renderFree, built);
                        break;
                    }
                    double done = screen.show(due)[0];
                    if (s.vsync && !s.told() && done - due > 1) pacer.refreshed((long) (done * MS), refresh);
                    renderFree = done + 0.6;
                    if (count) made++;
                }
                if (n > 0) pacer.free((long) ((renderFree - shown) * MS));
            }
            if (count) {
                if (real++ == 0) first = shown;
                late.add(seen[1] - pushed);
                lateSum += seen[1] - pushed;
                if (held) locked += shown - last;
            }
            last = shown;
        }
        late.sort(null);
        return new Run((last - first) / (real - 1), made / (double) real, screen.fresh(first, last - 50), lateSum / real, late.get(late.size() * 99 / 100),
            locked / (last - first), locks, pacer.stops, pacer.reason);
    }

    private static void pacing() {
        Object[][] cases = {
            // name, game ms, render ms, cap ms, jitter, wanted: 1 on, 0 off, -1 either
            {"30 FPS, light drawing", 33.0, 8.0, 0.0, 0.05, 1},
            {"45 FPS, half the time drawing", 22.0, 11.0, 0.0, 0.08, 1},
            {"60 FPS cap", 9.0, 5.0, 16.667, 0.1, 1},
            {"60 FPS cap, heavy drawing", 12.0, 13.5, 16.667, 0.05, -1},
            {"60 FPS cap with hiccups", 9.0, 5.0, 16.667, 0.1, 1},
            {"40 FPS with hiccups", 25.0, 6.0, 0.0, 0.1, 1},
            {"90 FPS", 11.0, 4.0, 0.0, 0.1, 1},
            {"drawing is the slow part", 9.0, 16.0, 0.0, 0.05, 0},
            {"both threads full", 14.0, 13.8, 0.0, 0.05, 0},
            {"200 FPS on a 144 Hz monitor", 5.0, 2.0, 0.0, 0.05, 0},
            {"12 FPS", 83.0, 8.0, 0.0, 0.05, 0},
        };
        for (Object[] c : cases) {
            double game = (double) c[1], render = (double) c[2], cap = (double) c[3], jitter = (double) c[4];
            boolean hiccups = c[0].toString().endsWith("hiccups");
            Run off = simulate(new Setup(false, false, game, render, cap, jitter, 144, 144, false, 1, hiccups), 100);
            Run on = simulate(new Setup(true, false, game, render, cap, jitter, 144, 144, false, 1, hiccups), 100);
            double lost = on.realMs / off.realMs - 1, later = on.late - off.late;
            int wanted = (int) c[5];
            boolean ok = lost < 0.01 && later < 0.3 && on.lateMost - off.lateMost < 1.5
                && (wanted != 1 || on.shares > 0.9 && on.stops == 0) && (wanted != 0 || on.shares < 0.05);
            check(ok, c[0] + ": " + compare(off, on));
        }
        slowMonitors();
        limits();
    }

    private static String compare(Run off, Run on) {
        return String.format("%.1f -> %.1f real FPS, new image in %.0f%% -> %.0f%% of refreshes, real frames seen %+.2f ms later (99%% %+.2f), %.2f made each, limited %.0f%% of the time (%d times), %d stops (%s)",
            1000 / off.realMs, 1000 / on.realMs, off.fresh * 100, on.fresh * 100, on.late - off.late, on.lateMost - off.lateMost, on.shares, on.lockedShare * 100, on.locks, on.stops, on.reason);
    }

    // 60 and 75 Hz, 25 to 62 FPS, light drawing: everything between real frames should be filled
    private static void slowMonitors() {
        for (int hz : new int[] {60, 75}) for (boolean vsync : new boolean[] {false, true}) for (int queue = 1; queue <= (vsync ? 2 : 1); queue++) {
            for (int fps : new int[] {25, 32, 37, 42, 45, 50, 55, 62}) {
                Run off = simulate(new Setup(false, false, 1000.0 / fps, 5, 0, 0.06, hz - 0.06, hz, vsync, queue, false), 120);
                Run on = simulate(new Setup(true, true, 1000.0 / fps, 5, 0, 0.06, hz - 0.06, hz, vsync, queue, false), 120);
                double most = Math.min(1, fps * 1.0 / hz);
                boolean slow = fps < hz * 0.62, lockOk = slow ? on.locks == 1 : fps < hz * 0.72 ? on.locks <= 3 : on.locks == 0;
                double floor = fps > hz ? off.fresh - 0.01 : 0.93;
                double wantedMs = on.lockedShare > 0.5 ? Math.max(1000.0 / (hz / 2), off.realMs) : off.realMs;
                boolean ok = on.fresh >= floor && lockOk && (on.lockedShare > 0.05 && on.lockedShare < 0.95 || on.realMs < wantedMs * 1.03) && on.late - off.late < 0.35 * 1000 / hz;
                check(ok, hz + " Hz " + (vsync ? "vsync, " + queue + " queued" : "no vsync") + ", " + fps + " FPS: " + compare(off, on));
            }
        }
    }

    private static void limits() {
        int[][] table = {{120, 60, 58}, {144, 72, 70}, {165, 82, 80}, {240, 120, 118}, {60, 30, 29}, {75, 37, 58}};
        for (int[] t : table) if (t[0] >= 100) check(AhriFrameCap.half(t[0], true) == t[1] && AhriFrameCap.half(t[0], false) == t[2],
            t[0] + " Hz is limited to " + AhriFrameCap.half(t[0], true) + " with vsync and " + AhriFrameCap.half(t[0], false) + " without");
        for (boolean vsync : new boolean[] {false, true}) {
            Run fast = simulate(new Setup(true, true, 5, 3, 0, 0.06, 144, 144, vsync, 1, false), 60);
            check(fast.locks == 1 && fast.lockedShare > 0.95 && fast.fresh > 0.95, "200 FPS on 144 Hz" + (vsync ? ", vsync: " : ": ") + compare(fast, fast));
            Run own = simulate(new Setup(true, true, 5, 3, 1000.0 / 45, 0.06, 144, 144, vsync, 1, false), 60);
            check(Math.abs(1000 / own.realMs - 45) < 0.5, "a lower limit of the player's stays" + (vsync ? ", vsync: " : ": ") + compare(own, own));
            // Too much drawing for made frames at any limit: the limit must not stay
            Run full = simulate(new Setup(true, true, 5, 27, 0, 0.03, 60, 60, vsync, 1, false), 600);
            check(full.lockedShare < 0.15, "all drawing, limit doesn't help" + (vsync ? ", vsync: " : ": ") + compare(full, full));
        }
    }

    // ---- the FPS limit in the game's own classes

    private static void hooks() throws Exception {
        for (String name : AhriFrameCapPatch.TARGETS) {
            var node = new com.pzoptimizer.shaded.asm.tree.ClassNode();
            try (var in = PerformanceSettings.class.getResourceAsStream("/" + name + ".class")) {
                new com.pzoptimizer.shaded.asm.ClassReader(in.readAllBytes()).accept(node, 0);
            }
            check(AhriFrameCapPatch.patch(node), name + " asks for the limit in place");
        }
        check(!AhriFrameCapPatch.TARGETS.contains("zombie/core/Core"), "the options file keeps the player's own limit");
        long now = System.nanoTime();
        AhriCompositionPatch.inputReady = true;
        PerformanceSettings.setLockFPS(144);
        for (int i = 0; i < 100; i++) {
            long at = now - (99 - i) * 20_000_000L;
            AhriFrameCap.live.shown(at, 144, true, true, 1);
            AhriFrameCap.live.worked(at, 5_000_000L);
        }
        PerformanceSettings.instance.setFramerateUncapped(true);
        check(!AhriFrameCap.uncapped(PerformanceSettings.instance) && AhriFrameCap.lockFps() == 72, "an uncapped game runs at " + AhriFrameCap.lockFps());
        PerformanceSettings.setLockFPS(45);
        PerformanceSettings.instance.setFramerateUncapped(false);
        check(AhriFrameCap.lockFps() == 45, "a player's 45 stays 45");
        check(PerformanceSettings.getLockFPS() == 45 && !PerformanceSettings.instance.isFramerateUncapped(), "the player's setting is untouched");
        Thread.sleep(600);
        PerformanceSettings.setLockFPS(144);
        check(!AhriFrameCap.uncapped(PerformanceSettings.instance) && AhriFrameCap.lockFps() == 144, "no limit without world images, like in menus");
        int hz = 0;
        long began = Long.MIN_VALUE;
        for (int h = 24; h < 500 && began == Long.MIN_VALUE; h++) began = WindowsRefresh.began(hz = h);
        System.out.println(began == Long.MIN_VALUE ? "note: Windows told no refresh time here"
            : String.format("note: Windows says %d Hz or close, last refresh %.1f ms ago", hz, (System.nanoTime() - began) / 1e6));
    }

    // ---- made up scenes

    private static double hash(int x, int y, int s) {
        int h = x * 374761393 + y * 668265263 + s * 1274126177;
        h = (h ^ h >>> 13) * 1274126177;
        return ((h ^ h >>> 16) & 0xffff) / 65535.0;
    }

    private static double noise(double x, double y, int s) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double fx = x - ix, fy = y - iy;
        fx = fx * fx * (3 - 2 * fx);
        fy = fy * fy * (3 - 2 * fy);
        double a = hash(ix, iy, s) * (1 - fx) + hash(ix + 1, iy, s) * fx, b = hash(ix, iy + 1, s) * (1 - fx) + hash(ix + 1, iy + 1, s) * fx;
        return a * (1 - fy) + b * fy;
    }

    private static int color(double x, double y, int s, double bright) {
        int rgb = 0xff;
        for (int c = 2; c >= 0; c--) {
            double v = 0.6 * noise(x / 9, y / 9, s + c) + 0.4 * noise(x / 40, y / 40, s + 10 + c);
            rgb = rgb << 8 | (int) (Math.min(1, v * bright) * 255);
        }
        return rgb;
    }

    // What the game would have drawn for this frame, bottom row first, as RGBA bytes
    private static ByteBuffer picture(AhriFrame f) {
        ByteBuffer out = MemoryUtil.memAlloc(W * H * 4);
        for (int v = 0; v < f.players; v++) {
            for (int y = 0; y < f.height[v]; y++) {
                for (int x = 0; x < f.width[v]; x++) {
                    double wx = f.cameraX[v] + (x + 0.5) * f.zoom[v], wy = f.cameraY[v] + (y + 0.5) * f.zoom[v];
                    int rgb = color(wx, wy, 1, 0.8);
                    double front = -1e18;
                    for (int m = 0; m < f.movers; m++) {
                        boolean car = f.moverKind[m] == AhriFrame.VEHICLE;
                        double dx = wx - f.moverX[m], dy = wy - f.moverY[m];
                        boolean hit = car ? Math.abs(dx) < 150 && dy > -90 && dy < 60 : dx * dx / 900 + (dy + 70) * (dy + 70) / 6400 < 1;
                        if (!hit || f.moverY[m] < front) continue;
                        front = f.moverY[m];
                        rgb = color(dx + 5000, dy + 5000, 100 + f.moverId[m] * 20, car ? 1.2 : 1.0);
                    }
                    int at = ((H - 1 - f.top[v] - y) * W + f.left[v] + x) * 4;
                    out.putInt(at, Integer.reverseBytes(rgb << 8 | 255));
                    out.put(at, (byte) (rgb >> 16)).put(at + 1, (byte) (rgb >> 8)).put(at + 2, (byte) rgb).put(at + 3, (byte) 255);
                }
            }
        }
        return out;
    }

    private static AhriFrame frame(int views, double t, boolean moving, boolean zooming) {
        AhriFrame f = new AhriFrame();
        f.number = 1 + Math.round(t);
        f.builtNs = (long) (t * 33e6) + 1;
        f.players = views;
        int cols = views > 1 ? 2 : 1, rows = views > 2 ? 2 : 1;
        for (int v = 0; v < views; v++) {
            f.width[v] = W / cols;
            f.height[v] = H / rows;
            f.left[v] = v % cols * f.width[v];
            f.top[v] = v / cols * f.height[v];
            f.zoom[v] = (float) (v == 1 ? 2.0 : 1.0 + (zooming ? 0.06 * t : 0));
            // Each player walks another way, far from the map's origin like the real thing
            f.cameraX[v] = (float) (20000 + v * 700 + (v % 2 == 0 ? 17 : -26) * t);
            f.cameraY[v] = (float) (90000 + v * 300 + (v < 2 ? 9 : -12) * t);
        }
        if (!moving) return f;
        for (int v = 0; v < views; v++) {
            float x = f.cameraX[v], y = f.cameraY[v], z = f.zoom[v];
            double bx = 20000 + v * 700, by = 90000 + v * 300;
            f.add(10 + v * 10, AhriFrame.VEHICLE, (float) (bx + 170 + 55 * t), (float) (by + 150 - 20 * t));
            f.add(11 + v * 10, AhriFrame.CHARACTER, (float) (bx + 230 - 11 * t), (float) (by + 170 + 6 * t));
            f.add(12 + v * 10, AhriFrame.CHARACTER, (float) (bx + 60 + 14 * t), (float) (by + 120));
        }
        return f;
    }

    private static int texture(ByteBuffer pixels) {
        int id = AhriComposition.colorTexture(W, H);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
        GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        return id;
    }

    private static double psnr(ByteBuffer a, ByteBuffer b) {
        long sum = 0;
        for (int i = 0; i < W * H * 4; i++) {
            if ((i & 3) == 3) continue;
            int d = (a.get(i) & 255) - (b.get(i) & 255);
            sum += d * d;
        }
        return sum == 0 ? 99 : 10 * Math.log10(255.0 * 255 * W * H * 3 / sum);
    }

    private static void scenes() {
        String variant = System.getProperty("variants", "");
        var made = new AhriInterpolator(variant.isEmpty() ? "" : "#define " + variant.replace(",", "\n#define ") + "\n");
        var cameraOnly = new AhriInterpolator("#define NO_MOVERS\n");
        int target = AhriComposition.colorTexture(W, H), fbo = AhriComposition.target(target, 0);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        ByteBuffer got = MemoryUtil.memAlloc(W * H * 4);
        for (int views : new int[] {1, 2, 4}) {
            for (boolean zooming : new boolean[] {false, true}) {
                AhriFrame a = frame(views, 0, true, zooming), b = frame(views, 1, true, zooming);
                ByteBuffer pa = picture(a), pb = picture(b);
                int ta = texture(pa), tb = texture(pb);
                AhriFrame next = frame(views, 2, true, zooming), to = new AhriFrame();
                for (float t : new float[] {0.25f, 0.5f}) {
                    ByteBuffer right = picture(frame(views, 1 + t, true, zooming));
                    double[] score = new double[3];
                    for (int k = 0; k < 3; k++) {
                        to.after(a, b, k == 2 ? null : next, t);
                        (k == 1 ? cameraOnly : made).ahead(ta, a, tb, b, to, W, H);
                        GL11C.glReadPixels(0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, got);
                        score[k] = psnr(got, right);
                        if (k == 0 && System.getProperty("dump") != null && t == 0.5f && !zooming) {
                            dump(views + "_made", got);
                            dump(views + "_right", right);
                        }
                    }
                    double held = psnr(pb, right);
                    // Pure noise is the hardest picture there is; the floors only guard against getting worse
                    check(score[0] > (views == 1 ? FLOOR : views == 2 ? FLOOR - 2 : FLOOR - 4) && score[0] > score[1] + 2 && score[0] > held + 5 && Math.abs(score[2] - score[0]) < 1, String.format(
                        "%d view(s)%s, car and people %.2f frames ahead: made %.1f dB (%.1f without the next positions), camera only %.1f, no made frame %.1f",
                        views, zooming ? ", zooming" : "", t, score[0], score[2], score[1], held));
                    MemoryUtil.memFree(right);
                }
                GL11C.glDeleteTextures(new int[] {ta, tb});
                MemoryUtil.memFree(pa);
                MemoryUtil.memFree(pb);
            }
        }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        int error = GL11C.glGetError();
        check(error == 0, "no OpenGL error in the made up scenes (" + error + ")");
    }

    private static void dump(String name, ByteBuffer rgba) {
        var image = new java.awt.image.BufferedImage(W, H, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) image.setRGB(x, H - 1 - y, Integer.reverseBytes(rgba.getInt((y * W + x) * 4)) >>> 8);
        try {
            javax.imageio.ImageIO.write(image, "png", new java.io.File(System.getProperty("dump"), name + ".png"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    // ---- the path the game takes

    private static void set(Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static int[] state() {
        int unit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        int[] s = new int[24];
        int n = 0;
        for (int what : new int[] {GL30C.GL_VERTEX_ARRAY_BINDING, GL30C.GL_DRAW_FRAMEBUFFER_BINDING, GL30C.GL_READ_FRAMEBUFFER_BINDING,
                GL13C.GL_ACTIVE_TEXTURE, GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, GL11C.GL_DRAW_BUFFER, GL11C.GL_READ_BUFFER}) s[n++] = GL11C.glGetInteger(what);
        s[n++] = GL11C.glIsEnabled(GL11C.GL_BLEND) ? 1 : 0;
        s[n++] = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST) ? 1 : 0;
        s[n++] = GL30C.glGetIntegeri(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        s[n++] = GL30C.glGetIntegeri(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        for (int i = 0; i < 4; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + i);
            s[n++] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            s[n++] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        }
        GL13C.glActiveTexture(unit);
        return s;
    }

    private static void path(long window) throws Exception {
        set(Core.class, "width", W);
        set(Core.class, "height", H);
        set(Display.class, "displayFramebufferWidth", W);
        set(Display.class, "displayFramebufferHeight", H);
        Field handle = Class.forName("org.lwjglx.opengl.Display$Window").getDeclaredField("handle");
        handle.setAccessible(true);
        handle.set(null, window);
        GLFW.glfwSwapInterval(0);
        // The game sets these while it starts
        zombie.core.opengl.GLStateRenderThread.ColorMask.set(new zombie.core.opengl.GLState.C4BooleansValue().set(true, true, true, true));
        zombie.core.opengl.GLStateRenderThread.AlphaFunc.set(new zombie.core.opengl.GLState.CIntFloatValue().set(GL11.GL_GREATER, 0f));
        check(AhriCompositionPatch.GENERATE && AhriCompositionPatch.ON, "the launch property turns on frame generation and the split it needs");
        int storage = GL15C.glGenBuffers(), sampler = GL33C.glGenSamplers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, storage);
        for (String name : new String[] {"zombie/core/opengl/RenderThread", "zombie/gameStates/IngameState"}) {
            byte[] stock;
            try (var in = FrameGenCheck.class.getClassLoader().getResourceAsStream(name + ".class")) {
                stock = in.readAllBytes();
            }
            boolean loop = name.endsWith("RenderThread");
            check(AsmSupport.transform(stock, FrameGenCheck.class.getClassLoader(), name,
                loop ? AhriCompositionPatch::patchRenderLoop : AhriCompositionPatch::patchIngame) != null, "hook goes into " + name);
        }
        AhriCompositionPatch.inputReady = true;
        zombie.core.opengl.RenderThread.setWaitForRenderState(true);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, 256, GL15C.GL_STATIC_DRAW);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, storage);
        GL33C.glBindSampler(2, sampler);
        ByteBuffer[] worlds = new ByteBuffer[2];
        int[] sources = new int[2];
        long busy = 0, slowest = 0;
        for (int i = 0; i < 2; i++) {
            worlds[i] = picture(frame(1, i, true, false));
            sources[i] = AhriComposition.target(texture(worlds[i]), 0);
        }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        ByteBuffer got = MemoryUtil.memAlloc(W * H * 4), want = MemoryUtil.memAlloc(W * H * 4);
        if (System.getProperty("trace") != null) {
            GL43C.glDebugMessageCallback((src, type, id, severity, length, message, user) -> {
                if (type == GL43C.GL_DEBUG_TYPE_ERROR && traced++ < 3) new Throwable("OpenGL error").printStackTrace(System.out);
            }, 0L);
            GL11C.glEnable(GL43C.GL_DEBUG_OUTPUT);
            GL11C.glEnable(GL43C.GL_DEBUG_OUTPUT_SYNCHRONOUS);
        }
        AhriFrameGeneration.startMeasuring();
        long start = System.nanoTime();
        int wrong = 0, leaks = 0, errors = 0, frames = 150;
        for (int i = 0; i < frames; i++) {
            // 40 FPS with a render thread that waits for most of it
            long due = start + i * 25_000_000L;
            while (System.nanoTime() < due) Thread.onSpinWait();
            set(zombie.core.opengl.RenderThread.class, "waitTime", Math.max(0, 18_000_000L - busy));
            AhriFrame f = frame(1, i % 2, true, false);
            f.number = i + 1;
            GL11C.glDisable(GL11C.GL_BLEND);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, sources[i % 2]);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, 0);
            GL30C.glBlitFramebuffer(0, 0, W, H, 0, 0, W, H, GL11C.GL_COLOR_BUFFER_BIT, GL11C.GL_NEAREST);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            AhriComposition.openLayer(f);
            // A solid piece of UI
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
            GL11C.glScissor(20, 30, 100, 40);
            GL11C.glClearColor(1f, 0f, 1f, 1f);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            int[] before = state();
            before[1] = before[2] = 0;
            before[5] = before[6] = GL11C.GL_BACK;
            before[7] = before[8] = 0;
            AhriComposition.beforeSwap();
            int error = GL11C.glGetError();
            if (error != 0 && errors++ == 0) System.out.println("  OpenGL error " + error + " in frame " + i);
            int[] after = state();
            // Blending and depth go back to what the game has on record, not to what this check left
            after[7] = after[8] = 0;
            if (!Arrays.equals(before, after)) {
                if (leaks++ == 0) System.out.println("  before " + Arrays.toString(before) + "\n  after  " + Arrays.toString(after));
            }
            GL11C.glReadPixels(0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, got);
            MemoryUtil.memCopy(worlds[i % 2], want);
            for (int y = 30; y < 70; y++) for (int x = 20; x < 120; x++) want.putInt((y * W + x) * 4, 0xffff00ff);
            if (psnr(got, want) < 99 && wrong++ == 0 && System.getProperty("dump") != null) {
                dump("path_got", got);
                dump("path_want", want);
            }
            Display.swapBuffers();
            AhriFrame coming = frame(1, (i + 1) % 2, true, false);
            coming.number = i + 2;
            AhriFrameGeneration.next = coming;
            // Now and then the next real frame is there before the made one is due
            boolean early = i >= 100 && i < 110;
            if (early) zombie.core.SpriteRenderer.instance.states.setReady(zombie.core.SpriteRenderer.instance.states.getPopulating());
            before = state();
            long from = System.nanoTime();
            AhriFrameGeneration.afterRealFrame(System.nanoTime());
            busy = System.nanoTime() - from;
            if (early) {
                zombie.core.SpriteRenderer.instance.states.setReady(null);
                slowest = Math.max(slowest, busy);
            }
            after = state();
            before[7] = before[8] = after[7] = after[8] = 0;
            if (!Arrays.equals(before, after) && leaks++ == 0) System.out.println("  before " + Arrays.toString(before) + "\n  after  " + Arrays.toString(after));
            error = GL11C.glGetError();
            if (error != 0 && errors++ == 0) System.out.println("  OpenGL error " + error + " after frame " + i);
        }
        double fps = frames / ((System.nanoTime() - start) / 1e9);
        String json = AhriFrameGeneration.diagnosticJson();
        System.out.println("  " + json);
        check(wrong == 0, "the real frame is the game's own picture with its UI (" + wrong + " wrong)");
        check(leaks == 0, "bindings and state are as the game left them (" + leaks + " differ)");
        check(fps > 39, String.format("real frames keep their rate (%.1f of 40 FPS)", fps));
        int made = Integer.parseInt(json.replaceAll(".*\"generated\": (\\d+).*", "$1"));
        check(Integer.parseInt(json.replaceAll(".*\"dropped\": (\\d+).*", "$1")) >= 10 && slowest < 3_000_000L, String.format("a made frame is dropped when the real one is ready first (longest wait %.2f ms)", slowest / 1e6));
        check(made > frames * 0.8 && json.contains("\"failed\": false"), made + " made frames for " + frames + " real ones");
        // The made image with the UI on it, read before it would be swapped
        check(AhriFrameGeneration.aim(0.5f), "the last frames can be continued");
        AhriFrameGeneration.draw();
        AhriComposition.drawLayer();
        GL11C.glReadPixels(0, 0, W, H, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, got);
        ByteBuffer middle = picture(frame(1, 0.5, true, false));
        // The check goes back and forth between two moments, so the one after the newest lies between them too
        for (int y = 30; y < 70; y++) for (int x = 20; x < 120; x++) middle.putInt((y * W + x) * 4, 0xffff00ff);
        double score = psnr(got, middle);
        if (System.getProperty("dump") != null) {
            dump("path_made", got);
            dump("path_middle", middle);
        }
        check(score > FLOOR && got.getInt((40 * W + 50) * 4) == 0xffff00ff, String.format("the made frame shows the world half a frame on under the current UI (%.1f dB)", score));
        errors += GL11C.glGetError();
        check(errors == 0, "no OpenGL error on the whole path (" + errors + ")");
    }

    // Stage 4 compatibility edge cases: live resize, screenshot GL_READ_BUFFER, custom blend equation,
    // offscreen FBO / size mismatch skip, and split-screen view layout transitions.
    private static void compatibility(long window) throws Exception {
        long skippedBefore = AhriComposition.skipped;
        // 1. Offscreen FBO (TextureFBO.lastID != 0) skips cleanly and clears history
        zombie.core.textures.TextureFBO.lastID = 99;
        AhriFrame f = frame(1, 0, true, false);
        f.number = 500;
        AhriComposition.openLayer(f);
        zombie.core.textures.TextureFBO.lastID = 0;
        check(AhriComposition.skipped == skippedBefore + 1 && !AhriComposition.ready(2),
            "offscreen FBO skips composition and clears frame history");

        // 2. Size mismatch (e.g. FSR / window size disagrees with framebuffer) skips cleanly
        set(Core.class, "width", W - 16);
        AhriComposition.openLayer(f);
        set(Core.class, "width", W);
        check(AhriComposition.skipped == skippedBefore + 2 && !AhriComposition.ready(2),
            "framebuffer/screen size mismatch skips composition cleanly");

        // 3. Screenshot left GL_READ_BUFFER on GL_FRONT + custom GL_MAX blend equation before UI composite
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glViewport(0, 0, W, H);
        GL11C.glClearColor(0.2f, 0.4f, 0.6f, 1f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
        GL11C.glReadBuffer(GL11C.GL_FRONT);
        AhriFrame f1 = frame(1, 0, true, false);
        f1.number = 501;
        AhriComposition.openLayer(f1);
        GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
        GL11C.glScissor(10, 10, 40, 40);
        GL11C.glClearColor(0f, 1f, 0f, 1f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL14C.glBlendEquation(GL14C.GL_MAX);
        AhriComposition.beforeSwap();
        int readAfter = GL11C.glGetInteger(GL11C.GL_READ_BUFFER);
        int eqAfter = GL11C.glGetInteger(org.lwjgl.opengl.GL20C.GL_BLEND_EQUATION_RGB);
        GL11C.glReadBuffer(GL11C.GL_BACK);
        GL14C.glBlendEquation(GL14C.GL_FUNC_ADD);
        check(readAfter == GL11C.GL_FRONT,
            "openLayer preserves GL_FRONT read buffer left by screenshots");
        ByteBuffer px = MemoryUtil.memAlloc(4);
        GL11C.glReadPixels(20, 20, 1, 1, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, px);
        int uiPixel = px.getInt(0);
        MemoryUtil.memFree(px);
        check(uiPixel == 0xff00ff00 && eqAfter == GL14C.GL_MAX,
            "UI composite resists custom blend equation and restores it (pixel=0x" + Integer.toHexString(uiPixel) + ")");

        // 4. Split-screen view layout change invalidates history until two matching split-screen frames arrive
        AhriFrame sp1 = frame(2, 0, true, false);
        sp1.number = 502;
        AhriComposition.openLayer(sp1);
        AhriComposition.beforeSwap();
        check(!AhriComposition.ready(2), "1p -> 2p split-screen transition rejects mismatched history");
        AhriFrame sp2 = frame(2, 1, true, false);
        sp2.number = 503;
        AhriComposition.openLayer(sp2);
        AhriComposition.beforeSwap();
        check(AhriComposition.ready(2), "two consecutive 2p split-screen frames re-enable composition history");

        // 5. Live window resize reallocates targets cleanly and restores composition
        int w2 = 480, h2 = 270;
        GLFW.glfwSetWindowSize(window, w2, h2);
        set(Core.class, "width", w2);
        set(Core.class, "height", h2);
        set(Display.class, "displayFramebufferWidth", w2);
        set(Display.class, "displayFramebufferHeight", h2);
        AhriFrame r1 = frame(1, 0, true, false);
        r1.width[0] = w2; r1.height[0] = h2; r1.number = 504;
        AhriComposition.openLayer(r1);
        AhriComposition.beforeSwap();
        check(AhriComposition.width() == w2 && AhriComposition.height() == h2 && !AhriComposition.ready(2),
            "live window resize reallocates composition targets and resets history");
        AhriFrame r2 = frame(1, 1, true, false);
        r2.width[0] = w2; r2.height[0] = h2; r2.number = 505;
        AhriComposition.openLayer(r2);
        AhriComposition.beforeSwap();
        check(AhriComposition.ready(2), "composition resumes cleanly after live resize");
        int err = GL11C.glGetError();
        check(err == 0, "no OpenGL error in Stage 4 compatibility checks (" + err + ")");
    }

    private static void denseCrowdCapacity() {
        // Verify GL_R16I motion maps track >254 simultaneous movers cleanly (320 moving characters across the view)
        AhriFrame a = new AhriFrame(), b = new AhriFrame(), to = new AhriFrame();
        a.players = b.players = to.players = 1;
        a.width[0] = b.width[0] = to.width[0] = W;
        a.height[0] = b.height[0] = to.height[0] = H;
        a.zoom[0] = b.zoom[0] = to.zoom[0] = 1f;
        for (int i = 0; i < 320; i++) {
            float x = 24f + (i % 32) * 18f;
            float y = 24f + (i / 32) * 32f;
            a.add(i + 1, AhriFrame.CHARACTER, x, y);
            b.add(i + 1, AhriFrame.CHARACTER, x + 4f, y + 2f);
            to.add(i + 1, AhriFrame.CHARACTER, x + 6f, y + 3f);
        }
        int texA = solidTexture(W, H, 0xff284028), texB = solidTexture(W, H, 0xff284028);
        int outTex = solidTexture(W, H, 0xff000000);
        int fbo = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, outTex, 0);
        try {
            AhriInterpolator interp = new AhriInterpolator();
            interp.ahead(texA, a, texB, b, to, W, H);
            int err = GL11C.glGetError();
            check(interp.moversUsed == 320 && err == 0,
                "GL_R16I motion maps track 320 simultaneous movers above old 254 cap (used=" + interp.moversUsed + ", err=" + err + ")");
        } finally {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GL30C.glDeleteFramebuffers(fbo);
            GL11C.glDeleteTextures(texA);
            GL11C.glDeleteTextures(texB);
            GL11C.glDeleteTextures(outTex);
        }
    }

    private static int solidTexture(int w, int h, int abgr) {
        int id = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
        ByteBuffer buf = MemoryUtil.memAlloc(w * h * 4);
        for (int i = 0; i < w * h; i++) buf.putInt(abgr);
        buf.flip();
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, w, h, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, buf);
        MemoryUtil.memFree(buf);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        return id;
    }
}
