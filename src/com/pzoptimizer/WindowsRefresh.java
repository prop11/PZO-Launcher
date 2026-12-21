package com.pzoptimizer;

import org.lwjgl.system.APIUtil;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.SharedLibrary;

/** When the monitor last started a refresh, from the Windows desktop compositor. */
final class WindowsRefresh {
    // DWM_TIMING_INFO has no padding: size, refresh rate as a fraction, refresh period, compose rate, last refresh
    private static final int SIZE = 292, RATE = 4, RATE_PER = 8, BEGAN = 28;
    private static final long NONE = Long.MIN_VALUE;
    private static long timing;
    private static double tick;
    private static boolean off = !System.getProperty("os.name", "").startsWith("Windows");

    private WindowsRefresh() {}

    /**
     * In System.nanoTime(), Long.MIN_VALUE when Windows can't say. It only knows one monitor, so also when that one
     * runs at another rate than hz.
     */
    static long began(int hz) {
        if (off) return NONE;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (timing == 0) open(stack);
            long info = stack.ncalloc(8, 1, SIZE);
            MemoryUtil.memPutInt(info, SIZE);
            if (JNI.callPPI(0L, info, timing) != 0) return NONE;
            int per = MemoryUtil.memGetInt(info + RATE_PER);
            if (per == 0 || Math.abs((double) MemoryUtil.memGetInt(info + RATE) / per - hz) > 1.5) return NONE;
            // Java's clock on Windows is this same counter
            long began = (long) (MemoryUtil.memGetLong(info + BEGAN) * tick);
            return Math.abs(System.nanoTime() - began) < 200_000_000L ? began : NONE;
        } catch (Throwable error) {
            off = true;
            PZOLogger.info("[Ahri] No refresh times from Windows: " + error);
            return NONE;
        }
    }

    private static void open(MemoryStack stack) {
        SharedLibrary kernel = APIUtil.apiCreateLibrary("kernel32");
        long frequency = stack.ncalloc(8, 1, 8);
        if (JNI.callPI(frequency, address(kernel, "QueryPerformanceFrequency")) == 0) throw new IllegalStateException("no counter");
        tick = 1e9 / MemoryUtil.memGetLong(frequency);
        timing = address(APIUtil.apiCreateLibrary("dwmapi"), "DwmGetCompositionTimingInfo");
    }

    private static long address(SharedLibrary library, String name) {
        long at = library.getFunctionAddress(name);
        if (at == 0) throw new IllegalStateException(name + " is missing");
        return at;
    }
}
