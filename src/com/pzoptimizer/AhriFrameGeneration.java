package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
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
 * Shows one made image after every real one. The real frame goes out the moment it's done, as without this. The made one
 * follows about half a frame later: the same image with the camera, characters and vehicles moved to where they are by
 * then. The game thread knows that before it draws the next frame (nextFrame), long before that frame can be seen.
 *
 * A real frame never waits for a made one. If the next is ready first, the made one is dropped.
 *
 * Off unless the player turns it on in the Ahri card (LaunchOptimization.AHRI_FRAME_GENERATION).
 */
public final class AhriFrameGeneration {
    private static final AhriFramePacer pacer = new AhriFramePacer();
    private static AhriInterpolator interpolator;
    private static boolean failed;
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

    /** Game thread, right before it draws a frame: all positions in it are final. */
    public static void nextFrame() {
        if (failed || AhriComposition.failed()) return;
        filling = (filling + 1) % coming.length;
        AhriFrame frame = coming[filling];
        frame.capture(AhriComposition.nextNumber());
        next = frame;
    }

    /** Render thread, right after a real frame was shown. */
    static void afterRealFrame() {
        if (failed || !AhriCompositionPatch.inputReady) return;
        try {
            // Compiling takes a moment, better at the first world image than in the middle of moving
            if (interpolator == null && AhriComposition.ready(1)) prepare();
            long shown = System.nanoTime();
            long hold = pacer.plan(shown, RenderThread.getWaitTime(), shortestInterval(), usable());
            report(shown);
            if (hold == 0) {
                single++;
                madeNs = 0;
                return;
            }
            // The render loop reads input when this returns. Read it now instead, when it always was read
            GameWindow.GameInput.poll();
            Mouse.poll();
            GameKeyboard.poll();
            polled = true;
            long due = await(shown, hold);
            if (due == 0) {
                dropped++;
                madeNs = 0;
            } else {
                long start = System.nanoTime();
                if (aim(pacer.moment())) {
                    draw();
                    AhriComposition.drawLayer();
                    long swap = System.nanoTime();
                    Display.swapBuffers();
                    generated++;
                    drawNs += (swap - start - drawNs) / 8;
                    sample(shown, swap, System.nanoTime() - start);
                }
            }
            pacer.free(System.nanoTime() - shown);
        } catch (Throwable error) {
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

    /**
     * Waits until it's time to draw the made frame, doing what the render thread does while it waits: jobs other threads
     * hand it. Counted from when the graphics card is done with the real frame. 0 when the next real frame came first.
     */
    private static long await(long shown, long hold) throws Throwable {
        long due = shown + hold - drawNs, latest = due + hold / 2;
        long fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GL11C.glFlush();
        var states = SpriteRenderer.instance.states;
        try {
            boolean onScreen = false;
            while (true) {
                if (!onScreen) {
                    int done = GL32C.glClientWaitSync(fence, 0, 0L);
                    onScreen = done == GL32C.GL_ALREADY_SIGNALED || done == GL32C.GL_CONDITION_SATISFIED;
                    if (onScreen) due = Math.max(due, Math.min(latest, System.nanoTime() + hold - drawNs));
                }
                long left = due - System.nanoTime();
                synchronized (states) {
                    if (states.getReady() != null || !(boolean) Access.RENDER_WORK.invokeExact()) return 0;
                    // Woken as soon as the game thread hands over a frame or a job
                    if (left > 1_700_000L) states.wait(onScreen ? (left - 700_000L) / 1_000_000L : 1L);
                }
                if (left <= 0) return onScreen ? due : 0;
                if (left <= 1_700_000L) Thread.onSpinWait();
            }
        } finally {
            GL32C.glDeleteSync(fence);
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

    // With vsync a second image per frame has to fit in the refresh rate, or the swaps would hold the game back
    private static long shortestInterval() {
        long now = System.nanoTime();
        if (refreshAsked == 0 || now - refreshAsked > 1_000_000_000L) {
            refreshAsked = now;
            var mode = Display.getDesktopDisplayMode();
            int hz = mode == null ? 0 : mode.getFrequency();
            if (hz <= 0) hz = 60;
            refreshNs = 1_000_000_000L / hz;
        }
        return Core.getInstance().getOptionVSync() ? refreshNs * 2 * 49 / 50 : refreshNs;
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

    private static void sample(long real, long made, long cost) {
        if (measuring) {
            int at = samples++ % toMade.length;
            toMade[at] = made - real;
            toReal[at] = madeNs == 0 ? 0 : real - madeNs;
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
