package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjglx.opengl.Display;
import zombie.GameWindow;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.input.Input;
import zombie.core.opengl.RenderThread;
import zombie.input.GameKeyboard;
import zombie.input.Mouse;

/**
 * Shows one or two made images after a real one. The real frame goes out the moment it's done, as without this. The made
 * ones fill the time to the next (AhriFramePacer): the same image with the camera, characters and vehicles moved to where
 * they are by then. The game thread knows that before it draws the next frame (nextFrame), long before that frame can be seen.
 *
 * A real frame never waits for a made one. If the next is ready first, the made one is dropped.
 *
 * Off unless the player turns it on in the Ahri card (LaunchOptimization.AHRI_FRAME_GENERATION).
 */
public final class AhriFrameGeneration {
    private static final AhriFramePacer pacer = new AhriFramePacer();
    private static AhriInterpolator interpolator;
    private static volatile boolean failed;
    private static volatile boolean measuring;
    private static String logged = "";
    private static long loggedNs, refreshNs, refreshAsked;
    private static volatile long generated, single, dropped, guessed;
    private static long madeNs;
    private static final long[] toMade = new long[2048], toReal = new long[2048], costs = new long[2048];
    private static int samples;

    // The game thread fills one while the render thread may still read the one before
    private static final AhriFrame[] coming = {new AhriFrame(), new AhriFrame(), new AhriFrame()};
    private static int filling;
    static volatile AhriFrame next;
    private static final AhriFrame target = new AhriFrame();
    private static boolean polled;
    private static long drawNs = 1_000_000L;
    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static int refreshHz = 60;
    private static boolean told;
    private static long toldNs;
    // For the made frames after one real frame: when that was shown, how late the graphics card was done with it
    private static long fence, late, lastShown;

    private static final class Access {
        static final MethodHandle RENDER_WORK;

        static {
            try {
                Method method = RenderThread.class.getDeclaredMethod("waitForRenderStateCallback");
                method.setAccessible(true);
                RENDER_WORK = MethodHandles.lookup().unreflect(method);
            } catch (ReflectiveOperationException error) {
                throw new ExceptionInInitializerError(error);
            }
        }
    }

    private AhriFrameGeneration() {}

    static boolean failed() {
        return failed || AhriComposition.failed();
    }

    /** Game thread, right before it draws a frame: all positions in it are final. */
    public static void nextFrame() {
        if (failed()) return;
        AhriFrameCap.drawing();
        filling = (filling + 1) % coming.length;
        AhriFrame frame = coming[filling];
        frame.capture(AhriComposition.nextNumber());
        next = frame;
    }

    /** Render thread, right after a real frame was shown. swapStart: when its swap began. */
    static void afterRealFrame(long swapStart) {
        if (failed || !AhriCompositionPatch.inputReady) return;
        AhriFreezeDiagnostics.onRealFrameStart();
        AhriFreezeDiagnostics.stage("afterRealFrame:enter");
        try {
            // Compiling takes a moment, better at the first world image than in the middle of moving
            if (interpolator == null && AhriComposition.ready(1)) prepare();
            long shown = System.nanoTime();
            lastShown = shown;
            long refresh = refreshInterval();
            boolean vsync = Core.getInstance().getOptionVSync(), usable = usable();
            if (vsync) {
                askWindows(shown);
                swapped(swapStart, shown);
            }
            if (AhriFrameCap.live.justHeld()) pacer.startOver();
            int count = pacer.plan(shown, RenderThread.getWaitTime(), refresh, vsync, usable);
            report(shown);
            if (AhriComposition.ready(1)) AhriFrameCap.live.shown(shown, refreshHz, vsync, usable, count);
            if (count == 0) {
                single++;
                madeNs = 0;
                return;
            }
            // The render loop reads input when this returns. Read it now instead, when it always was read
            GameWindow.GameInput.poll();
            Mouse.poll();
            GameKeyboard.poll();
            polled = true;
            fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            GL11C.glFlush();
            late = 0;
            try {
                for (int i = 0; i < count; i++) {
                    if (!await(shown + pacer.due(i), vsync ? 0 : pacer.due(0) / 2)) {
                        dropped++;
                        madeNs = 0;
                        break;
                    }
                    AhriFreezeDiagnostics.stage("madeFrame:aim");
                    long start = System.nanoTime();
                    if (!aim(pacer.moment(i))) break;
                    AhriFreezeDiagnostics.stage("madeFrame:draw");
                    draw();
                    AhriComposition.drawLayer();
                    AhriFreezeDiagnostics.stage("madeFrame:swapBuffers");
                    long swap = System.nanoTime();
                    Display.swapBuffers();
                    AhriFreezeDiagnostics.stage("madeFrame:afterSwap");
                    long end = System.nanoTime();
                    if (vsync) swapped(swap, end);
                    generated++;
                    drawNs += (swap - start - drawNs) / 8;
                    sample(shown, swap, end - start, i == 0);
                }
            } finally {
                if (fence != 0) GL32C.glDeleteSync(fence);
                fence = 0;
            }
            pacer.free(System.nanoTime() - shown);
            AhriFreezeDiagnostics.stage("afterRealFrame:done");
        } catch (Throwable error) {
            AhriFreezeDiagnostics.stage("afterRealFrame:error");
            failed = true;
            PZOLogger.warn("[Ahri] Frame generation off for this session: " + error);
        }
    }

    private static boolean usable() {
        if (!AhriComposition.ready(2)) return false;
        AhriFrame now = AhriComposition.frame(0), last = AhriComposition.frame(1);
        return !now.paused && !last.paused && now.follows(last);
    }

    // Works out what the made frame shows. False when the next frame is a jump
    static boolean aim(float moment) {
        AhriFrame now = AhriComposition.frame(0), then = next;
        if (then != null && then.number != now.number + 1) then = null;
        if (then == null) guessed++;
        else if (then.paused || !then.sameViews(now) || !then.follows(now)) return false;
        target.after(AhriComposition.frame(1), now, then, moment);
        return true;
    }

    private static void askWindows(long now) {
        if (now - toldNs < 500_000_000L) return;
        toldNs = now;
        long began = WindowsRefresh.began(refreshHz);
        told = began != Long.MIN_VALUE;
        if (told) pacer.refreshBegan(began);
    }

    // A swap that took a while waited for the monitor, so it returned right as a refresh began
    private static void swapped(long start, long end) {
        if (!told && end - start > 1_000_000L) pacer.refreshed(end, refreshNs);
    }

    /**
     * Waits until it's time to draw a made frame, doing what the render thread does while it waits: jobs other threads
     * hand it. The time counts from when the graphics card is done with the real frame, at most slip later. With vsync
     * (slip 0) the refresh won't wait for that. False when the next real frame came first.
     */
    private static boolean await(long at, long slip) throws Throwable {
        long due = at + late - drawNs;
        var states = SpriteRenderer.instance.states;
        AhriFreezeDiagnostics.stage("await:enter");
        while (true) {
            if (fence != 0) {
                AhriFreezeDiagnostics.stage("await:waitFence");
                int done = GL32C.glClientWaitSync(fence, 0, 0L);
                if (done == GL32C.GL_ALREADY_SIGNALED || done == GL32C.GL_CONDITION_SATISFIED) {
                    GL32C.glDeleteSync(fence);
                    fence = 0;
                    late = Math.min(slip, System.nanoTime() - lastShown);
                    due = at + late - drawNs;
                }
            }
            long left = due - System.nanoTime();
            AhriFreezeDiagnostics.stage("await:waitRenderWork");
            synchronized (states) {
                if (states.getReady() != null || !(boolean) Access.RENDER_WORK.invokeExact()) return false;
                // Woken as soon as the game thread hands over a frame or a job
                if (left > 1_700_000L) states.wait(fence == 0 ? (left - 700_000L) / 1_000_000L : 1L);
            }
            AhriFreezeDiagnostics.watch();
            if (left <= 0) return fence == 0;
            if (left <= 1_700_000L) Thread.onSpinWait();
        }
    }

    public static void pollControllers(Input input) {
        if (!polled) input.poll();
    }

    public static void pollMouse() {
        if (!polled) Mouse.poll();
    }

    public static void pollKeyboard() {
        if (!polled) GameKeyboard.poll();
        // The last of the three
        polled = false;
    }

    private static long refreshInterval() {
        long now = System.nanoTime();
        if (refreshAsked == 0 || now - refreshAsked > 1_000_000_000L) {
            refreshAsked = now;
            int hz = windowHz();
            if (hz <= 0) {
                var mode = Display.getDesktopDisplayMode();
                hz = mode == null ? 0 : mode.getFrequency();
            }
            refreshHz = hz <= 0 ? 60 : hz;
            refreshNs = 1_000_000_000L / refreshHz;
        }
        return refreshNs;
    }

    // The monitor most of the window is on, the desktop mode is always the main one's. Not every Linux desktop says
    // where a window is, so there I don't ask
    private static int windowHz() {
        long window = Display.getWindow();
        if (window == 0 || !WINDOWS) return 0;
        long full = GLFW.glfwGetWindowMonitor(window);
        if (full != 0) {
            GLFWVidMode mode = GLFW.glfwGetVideoMode(full);
            return mode == null ? 0 : mode.refreshRate();
        }
        PointerBuffer monitors = GLFW.glfwGetMonitors();
        if (monitors == null || monitors.limit() < 2) return 0;
        int[] x = new int[1], y = new int[1], w = new int[1], h = new int[1], left = new int[1], top = new int[1];
        GLFW.glfwGetWindowPos(window, x, y);
        GLFW.glfwGetWindowSize(window, w, h);
        long most = 0;
        int hz = 0;
        for (int i = 0; i < monitors.limit(); i++) {
            GLFWVidMode mode = GLFW.glfwGetVideoMode(monitors.get(i));
            if (mode == null) continue;
            GLFW.glfwGetMonitorPos(monitors.get(i), left, top);
            long wide = Math.min(x[0] + w[0], left[0] + mode.width()) - Math.max(x[0], left[0]);
            long high = Math.min(y[0] + h[0], top[0] + mode.height()) - Math.max(y[0], top[0]);
            if (wide <= 0 || high <= 0 || wide * high <= most) continue;
            most = wide * high;
            hz = mode.refreshRate();
        }
        return hz;
    }

    private static void prepare() {
        if (!GL.getCapabilities().OpenGL43) throw new IllegalStateException("OpenGL 4.3 is required");
        interpolator = new AhriInterpolator();
    }

    static void draw() {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        int vao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int[] sampler = new int[4], storage = new int[2];
        long[] start = new long[2], size = new long[2];
        int active = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        for (int i = 0; i < 4; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + i);
            sampler[i] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            if (sampler[i] != 0) GL33C.glBindSampler(i, 0);
        }
        GL13C.glActiveTexture(active);
        int generic = GL11C.glGetInteger(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING);
        for (int i = 0; i < 2; i++) {
            storage[i] = GL30C.glGetIntegeri(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, i);
            start[i] = GL32C.glGetInteger64i(GL43C.GL_SHADER_STORAGE_BUFFER_START, i);
            size[i] = GL32C.glGetInteger64i(GL43C.GL_SHADER_STORAGE_BUFFER_SIZE, i);
        }
        try {
            int a = AhriComposition.texture(1), b = AhriComposition.texture(0);
            AhriFrame from = AhriComposition.frame(1), to = AhriComposition.frame(0);
            AhriComposition.fullScreen();
            interpolator.ahead(a, from, b, to, target, AhriComposition.width(), AhriComposition.height());
        } finally {
            GL42C.glBindImageTexture(0, 0, 0, false, 0, GL15C.GL_READ_ONLY, GL11C.GL_RGBA8);
            for (int i = 0; i < 2; i++) {
                if (size[i] > 0) GL30C.glBindBufferRange(GL43C.GL_SHADER_STORAGE_BUFFER, i, storage[i], start[i], size[i]);
                else GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, i, storage[i]);
            }
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, generic);
            for (int i = 0; i < 4; i++) if (sampler[i] != 0) GL33C.glBindSampler(i, sampler[i]);
            GL30C.glBindVertexArray(vao);
            GL11.glPopAttrib();
            // Without this the AMD driver drops the next draw, and the made image goes out without its UI
            GL11C.glFlush();
            AhriComposition.forgetState();
        }
    }

    private static void report(long now) {
        if (pacer.reason.equals(logged) || now - loggedNs < 5_000_000_000L) return;
        logged = pacer.reason;
        loggedNs = now;
        PZOLogger.info("[Ahri] Frame generation: " + (logged.equals("on")
            ? "on, real frames every " + String.format(Locale.ROOT, "%.1f", pacer.interval() / 1e6) + " ms" : "not now, " + logged));
    }

    private static void sample(long real, long made, long cost, boolean first) {
        if (measuring) {
            int at = samples++ % toMade.length;
            toMade[at] = first ? made - real : 0;
            toReal[at] = !first || madeNs == 0 ? 0 : real - madeNs;
            costs[at] = cost;
        }
        madeNs = made;
    }

    static void startMeasuring() {
        samples = 0;
        generated = single = dropped = guessed = 0;
        measuring = true;
    }

    static String diagnosticJson() {
        measuring = false;
        int n = Math.min(samples, toMade.length);
        return String.format(Locale.ROOT, "{\"generated\": %d, \"real_only\": %d, \"dropped\": %d, \"guessed\": %d, \"state\": \"%s\", \"stops\": %d, \"last_stop\": \"%s\","
            + " \"failed\": %b, \"real_to_made_ms\": %s, \"made_to_real_ms\": %s, \"cost_ms\": %s}", generated, single, dropped, guessed,
            pacer.reason, pacer.stops, pacer.lastStop, failed, spread(toMade, n), spread(toReal, n), spread(costs, n));
    }

    private static String spread(long[] from, int n) {
        long[] sorted = Arrays.stream(from, 0, n).filter(v -> v > 0).sorted().toArray();
        if (sorted.length == 0) return "null";
        return String.format(Locale.ROOT, "{\"p1\": %.3f, \"p50\": %.3f, \"p99\": %.3f}", sorted[sorted.length / 100] / 1e6,
            sorted[sorted.length / 2] / 1e6, sorted[sorted.length * 99 / 100] / 1e6);
    }
}
