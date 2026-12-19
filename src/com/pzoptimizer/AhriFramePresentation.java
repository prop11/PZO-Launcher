package com.pzoptimizer;

import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryStack;
import org.lwjglx.LWJGLException;
import org.lwjglx.opengl.Display;
import zombie.core.PerformanceSettings;

/** Presents a marked GPU copy of the finished back buffer for the 2x presentation experiment. */
final class AhriFramePresentation {
    private static final String FLAG = "-pzo_frame_present_probe";
    private static final long MAX_UNCAPPED_DELAY_NS = 16_666_667L;
    private static final long MAX_LATENESS_NS = 2_000_000L;
    private static volatile boolean diagnosticRequested = Boolean.getBoolean("pzo.framePresentProbe")
        || Arrays.asList(System.getProperty("sun.java.command", "").split("\\s+")).contains(FLAG);
    private static boolean failed;
    private static int fbo, color, width, height;
    private static long previousRealSwapStart, previousExtraWorkNs;

    private AhriFramePresentation() {}

    static void readLaunchArgs(String[] args) {
        if (Arrays.asList(args).contains(FLAG)) diagnosticRequested = true;
    }

    static boolean requested() {
        return diagnosticRequested || Configured.ENABLED;
    }

    private static final class Configured {
        static final boolean ENABLED = LaunchOptimization.AHRI_FRAME_GENERATION.enabled() && !BenchConfig.isStockBaselineRequested();
    }

    static boolean capture() {
        if (!requested() || failed) return false;
        try {
            if (!GL.getCapabilities().OpenGL30) {
                throw new IllegalStateException("OpenGL 3.0 is required");
            }
            int w = Display.getFramebufferWidth();
            int h = Display.getFramebufferHeight();
            if (w <= 0 || h <= 0) return false;
            copy(w, h, true);
            return true;
        } catch (RuntimeException | LinkageError e) {
            disable(e);
            return false;
        }
    }

    static long present(long realSwapStart) {
        long workStart = System.nanoTime();
        try {
            int cap = PerformanceSettings.instance.isFramerateUncapped() ? 0 : PerformanceSettings.getLockFPS();
            // Exclude the previous extra present and its wait from the uncapped cadence estimate.
            long measuredInterval = previousRealSwapStart == 0
                ? 0 : realSwapStart - previousRealSwapStart - previousExtraWorkNs;
            long delay = midpointDelay(cap, measuredInterval);
            if (delay <= 0) return 0;
            long deadline = realSwapStart + delay;
            if (System.nanoTime() - deadline > MAX_LATENESS_NS) return 0;
            if (width != Display.getFramebufferWidth() || height != Display.getFramebufferHeight()) return 0;
            copy(width, height, false);
            long start = awaitPresentTime(deadline);
            if (start == 0) return 0;
            Display.swapBuffers();
            return start;
        } catch (RuntimeException | LinkageError | LWJGLException e) {
            disable(e);
            return 0;
        } finally {
            previousRealSwapStart = realSwapStart;
            previousExtraWorkNs = System.nanoTime() - workStart;
        }
    }

    private static long midpointDelay(int cap, long measuredInterval) {
        if (cap > 0) return (500_000_000L + cap / 2) / cap;
        return Math.min(measuredInterval / 2, MAX_UNCAPPED_DELAY_NS);
    }

    private static long awaitPresentTime(long deadline) {
        while (!Thread.currentThread().isInterrupted()) {
            long now = System.nanoTime();
            long remaining = deadline - now;
            if (remaining <= 0) return remaining >= -MAX_LATENESS_NS ? now : 0;
            LockSupport.parkNanos(remaining);
        }
        return 0;
    }

    private static void copy(int w, int h, boolean capture) {
        int read = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int draw = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int defaultReadBuffer = GL11C.GL_BACK;
        boolean scissor = GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST);
        boolean srgb = GL11C.glIsEnabled(GL30C.GL_FRAMEBUFFER_SRGB);
        try {
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            if (capture) {
                GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
                if (GL11C.glGetInteger(GL11C.GL_DRAW_BUFFER) != GL11C.GL_BACK
                        || GL11C.glGetInteger(GL13C.GL_SAMPLES) != 0) {
                    throw new IllegalStateException("Expected a single-sample default back buffer");
                }
                // Core.TakeFullScreenshot leaves the default read buffer on GL_FRONT.
                defaultReadBuffer = GL11C.glGetInteger(GL11C.GL_READ_BUFFER);
                if (defaultReadBuffer != GL11C.GL_BACK) GL11C.glReadBuffer(GL11C.GL_BACK);
                ensureBuffer(w, h);
                GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, fbo);
            } else {
                GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, fbo);
                GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, 0);
            }
            GL30C.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11C.GL_COLOR_BUFFER_BIT, GL11C.GL_NEAREST);
            if (capture) mark(w, h);
        } finally {
            if (defaultReadBuffer != GL11C.GL_BACK) GL11C.glReadBuffer(defaultReadBuffer);
            if (scissor) GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
            else GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            if (srgb) GL11C.glEnable(GL30C.GL_FRAMEBUFFER_SRGB);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, read);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, draw);
        }
    }

    private static void ensureBuffer(int w, int h) {
        if (width == w && height == h) return;
        if (fbo == 0) {
            fbo = GL30C.glGenFramebuffers();
            color = GL30C.glGenRenderbuffers();
        }
        int previous = GL11C.glGetInteger(GL30C.GL_RENDERBUFFER_BINDING);
        try {
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, color);
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL11C.GL_RGBA8, w, h);
        } finally {
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, previous);
        }
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, fbo);
        GL30C.glFramebufferRenderbuffer(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0,
            GL30C.GL_RENDERBUFFER, color);
        if (GL30C.glCheckFramebufferStatus(GL30C.GL_DRAW_FRAMEBUFFER) != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("Could not allocate the frame presentation buffer");
        }
        width = w;
        height = h;
    }

    private static void mark(int w, int h) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var box = stack.mallocInt(4);
            var mask = stack.malloc(4);
            GL11C.glGetIntegerv(GL11C.GL_SCISSOR_BOX, box);
            GL30C.glGetBooleani_v(GL11C.GL_COLOR_WRITEMASK, 0, mask);
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
            GL11C.glScissor(0, 0, Math.min(w, 96), Math.min(h, 96));
            GL30C.glColorMaski(0, true, true, true, true);
            try {
                GL30C.glClearBufferfv(GL11C.GL_COLOR, 0, stack.floats(1f, 0f, 1f, 1f));
            } finally {
                GL11C.glScissor(box.get(0), box.get(1), box.get(2), box.get(3));
                GL30C.glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
            }
        }
    }

    private static void disable(Throwable error) {
        failed = true;
        if (fbo != 0) GL30C.glDeleteFramebuffers(fbo);
        if (color != 0) GL30C.glDeleteRenderbuffers(color);
        PZOLogger.warn("[AhriFramePresentation] Disabled: " + error);
    }
}
