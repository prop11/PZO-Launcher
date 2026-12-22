package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.util.Arrays;
import org.lwjglx.opengl.Display;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.RenderThread;

/**
 * Render thread timing for benchmarks and the profiler. Each render frame in RenderThread.lockStepRenderStep waits for
 * the main thread's frame state, submits it (SpriteRenderer.postRender) and presents (Display.update). With vsync off
 * the driver only blocks in present when the GPU is behind, so a scene dominated by present time is GPU-bound and one
 * dominated by the wait is main-thread-bound.
 */
public final class GpuFrameTimer {

    private static volatile boolean recording;
    private static int frames;
    private static long waitNs, submitNs, presentNs;
    private static long[] presentSamples = new long[4096];
    private static long[] realIntervals = new long[4096];
    private static long[] realToExtra = new long[4096];
    private static long[] extraToReal = new long[4096];
    private static long[] realSubmitIntervals = new long[4096];
    private static long[] realToExtraSubmit = new long[4096];
    private static long[] extraToRealSubmit = new long[4096];
    private static long previousReal, previousExtra;
    private static long previousRealSubmit, previousExtraSubmit;
    private static int extraFrames, skippedExtraFrames;
    // Render thread totals for LiveProfiler, guarded so the game thread never sees a torn count/sum pair
    private static final Object liveLock = new Object();
    private static long liveWaitNs, liveSubmitNs, livePresentNs, liveSubmitCount, livePresentCount;

    private GpuFrameTimer() {}

    public static void postRender(SpriteRenderer renderer) {
        if (!recording && !LiveProfiler.on) {
            renderer.postRender();
            return;
        }
        long submitStart = System.nanoTime();
        renderer.postRender();
        long submit = System.nanoTime() - submitStart;
        long wait = RenderThread.getWaitTime();
        if (LiveProfiler.on) {
            synchronized (liveLock) {
                liveSubmitNs += submit;
                liveWaitNs += wait;
                liveSubmitCount++;
            }
        }
        if (recording) recordSubmission(submit, wait);
    }

    private static synchronized void recordSubmission(long submit, long wait) {
        if (recording) {
            submitNs += submit;
            waitNs += wait;
        }
    }

    public static void displayUpdate(boolean processMessages) {
        MemoryLog.frame();
        if (AhriCompositionPatch.ON) AhriComposition.beforeSwap();
        boolean copied = AhriFramePresentation.capture();
        if (!copied && !recording && !LiveProfiler.on) {
            long start = AhriCompositionPatch.GENERATE ? System.nanoTime() : 0;
            Display.update(processMessages);
            if (AhriCompositionPatch.GENERATE) AhriFrameGeneration.afterRealFrame(start);
            return;
        }
        long t = System.nanoTime();
        Display.update(false);
        long real = System.nanoTime();
        if (processMessages) Display.processMessages();
        long extraStart = copied ? AhriFramePresentation.present(t) : 0;
        long extra = extraStart == 0 ? 0 : System.nanoTime();
        if (LiveProfiler.on) {
            synchronized (liveLock) {
                livePresentNs += real - t;
                livePresentCount++;
            }
        }
        if (recording) recordPresent(t, real, extraStart, extra, copied);
        if (AhriCompositionPatch.GENERATE) AhriFrameGeneration.afterRealFrame(t);
    }

    /** Copies presentNs, presentCount, submitNs, waitNs, submitCount atomically for LiveProfiler. */
    static void snapshotLive(long[] out) {
        synchronized (liveLock) {
            out[0] = livePresentNs;
            out[1] = livePresentCount;
            out[2] = liveSubmitNs;
            out[3] = liveWaitNs;
            out[4] = liveSubmitCount;
        }
    }

    private static synchronized void recordPresent(long start, long real, long extraStart, long extra, boolean copied) {
        if (!recording) return;
        if (frames == presentSamples.length) {
            int capacity = frames * 2;
            presentSamples = Arrays.copyOf(presentSamples, capacity);
            realIntervals = Arrays.copyOf(realIntervals, capacity);
            realToExtra = Arrays.copyOf(realToExtra, capacity);
            extraToReal = Arrays.copyOf(extraToReal, capacity);
            realSubmitIntervals = Arrays.copyOf(realSubmitIntervals, capacity);
            realToExtraSubmit = Arrays.copyOf(realToExtraSubmit, capacity);
            extraToRealSubmit = Arrays.copyOf(extraToRealSubmit, capacity);
        }
        presentSamples[frames] = real - start;
        realIntervals[frames] = previousReal == 0 ? 0 : real - previousReal;
        realToExtra[frames] = extra == 0 ? 0 : extra - real;
        extraToReal[frames] = previousExtra == 0 ? 0 : real - previousExtra;
        realSubmitIntervals[frames] = previousRealSubmit == 0 ? 0 : start - previousRealSubmit;
        realToExtraSubmit[frames] = extraStart == 0 ? 0 : extraStart - start;
        extraToRealSubmit[frames] = previousExtraSubmit == 0 ? 0 : start - previousExtraSubmit;
        presentNs += real - start;
        previousReal = real;
        previousExtra = extra;
        previousRealSubmit = start;
        previousExtraSubmit = extraStart;
        if (extra != 0) extraFrames++;
        else if (copied) skippedExtraFrames++;
        frames++;
    }

    // The benchmark thread opens and closes each sample window.
    public static synchronized void start() {
        frames = 0;
        extraFrames = skippedExtraFrames = 0;
        previousReal = previousExtra = 0;
        previousRealSubmit = previousExtraSubmit = 0;
        waitNs = submitNs = presentNs = 0;
        recording = true;
    }

    /** Stops recording and returns per-frame averages as JSON, or null if no frames came in. */
    public static synchronized String stopJson() {
        recording = false;
        int n = frames;
        if (n == 0) return null;
        return String.format(java.util.Locale.ROOT,
            "{\"frames\": %d, \"wait_ms\": %.3f, \"submit_ms\": %.3f, \"present_ms\": %.3f, \"present_p99_ms\": %.3f,"
                + " \"swap_return_timing\": {\"extra_frames\": %d, \"real_to_real\": %s,"
                + " \"real_to_extra\": %s, \"extra_to_real\": %s},"
                + " \"swap_submit_timing\": {\"skipped_extra_frames\": %d, \"real_to_real\": %s,"
                + " \"real_to_extra\": %s, \"extra_to_real\": %s}}",
            n, waitNs / 1e6 / n, submitNs / 1e6 / n, presentNs / 1e6 / n,
            percentileMs(sortedSamples(presentSamples), 0, 0.99), extraFrames,
            intervalJson(realIntervals), intervalJson(realToExtra), intervalJson(extraToReal), skippedExtraFrames,
            intervalJson(realSubmitIntervals), intervalJson(realToExtraSubmit), intervalJson(extraToRealSubmit));
    }

    private static long[] sortedSamples(long[] source) {
        long[] samples = Arrays.copyOf(source, frames);
        Arrays.sort(samples);
        return samples;
    }

    private static String intervalJson(long[] source) {
        long[] samples = sortedSamples(source);
        int first = 0;
        while (first < samples.length && samples[first] == 0) first++;
        if (first == samples.length) return "null";
        return String.format(java.util.Locale.ROOT, "{\"p50_ms\": %.3f, \"p99_ms\": %.3f}",
            percentileMs(samples, first, 0.50), percentileMs(samples, first, 0.99));
    }

    private static double percentileMs(long[] samples, int first, double fraction) {
        int index = first + Math.min(samples.length - first - 1, (int) ((samples.length - first) * fraction));
        return samples[index] / 1e6;
    }

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "lockStepRenderStep", "()Z");
        if (m == null) return false;
        int n = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode mi)) continue;
            MethodInsnNode repl = null;
            if (mi.getOpcode() == Opcodes.INVOKESTATIC && "org/lwjglx/opengl/Display".equals(mi.owner)
                    && "update".equals(mi.name) && "(Z)V".equals(mi.desc)) {
                repl = new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/GpuFrameTimer", "displayUpdate", "(Z)V", false);
            } else if (mi.getOpcode() == Opcodes.INVOKEVIRTUAL && "zombie/core/SpriteRenderer".equals(mi.owner)
                    && "postRender".equals(mi.name) && "()V".equals(mi.desc)) {
                repl = new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/GpuFrameTimer", "postRender",
                    "(Lzombie/core/SpriteRenderer;)V", false);
            }
            if (repl != null) {
                m.instructions.set(mi, repl);
                insn = repl;
                n++;
            }
        }
        return n == 2;
    }
}
