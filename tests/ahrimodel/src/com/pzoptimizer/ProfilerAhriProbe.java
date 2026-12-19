package com.pzoptimizer;

/* The profiler's Java samples skip Ahri: its frames, and whatever it called, are charged to the caller. */
final class ProfilerAhriProbe {
    private ProfilerAhriProbe() {}

    static void check() {
        StackTraceElement[] packing = {
            frame("org.lwjgl.system.MemoryUtil", "memPutFloat"),
            frame("com.pzoptimizer.AhriSpritePacker", "writeVertex"),
            frame("com.pzoptimizer.AhriSpritePacker", "write"),
            frame("zombie.core.SpriteRenderer$RingBuffer", "add"),
            frame("zombie.GameWindow", "renderInternal")};
        require(ProfilerSampler.afterAhri(packing) == 3, "Ahri frames or their callees stayed in the sample");
        StackTraceElement[] stock = {frame("zombie.iso.IsoCell", "render"), frame("com.pzoptimizer.AhriWorldStatsX", "x")};
        require(ProfilerSampler.afterAhri(stock) == 2, "a sample with Ahri at the bottom was not dropped");
        StackTraceElement[] none = {frame("zombie.iso.IsoCell", "render"), frame("com.pzoptimizer.LuaJit", "call")};
        require(ProfilerSampler.afterAhri(none) == 0, "a sample without Ahri was trimmed");
        System.out.println("PASS: profiler Java samples charge Ahri frames and their callees to the caller");
    }

    private static StackTraceElement frame(String type, String method) {
        return new StackTraceElement(type, method, null, -1);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
