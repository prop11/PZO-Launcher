package com.pzoptimizer;

import java.io.File;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

public class TelemetryReporter {
    public static void writeStatusFile(String json) {
        try {
            File luaDir = ZomboidDir.sub("Lua");
            Files.createDirectories(luaDir.toPath());
            Files.writeString(luaDir.toPath().resolve("pzo_status.json"), json);
        } catch (IOException | SecurityException ignored) {}
    }

    public static void updateTelemetry() {
        try {
            Runtime rt = Runtime.getRuntime();
            long maxMem = rt.maxMemory() / (1024 * 1024);
            long totalMem = rt.totalMemory() / (1024 * 1024);
            long freeMem = rt.freeMemory() / (1024 * 1024);
            long usedMem = totalMem - freeMem;

            long gcCount = 0;
            long gcTimeMs = 0;
            List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
            for (GarbageCollectorMXBean gc : gcs) {
                String name = gc.getName();
                if (name != null && name.contains("Cycles")) {
                    // Skip ZGC's concurrent background cycles (their stop-the-world pause is under a millisecond)
                    continue;
                }
                long c = gc.getCollectionCount();
                if (c > 0) gcCount += c;
                long t = gc.getCollectionTime();
                if (t > 0) gcTimeMs += t;
            }

            long avgPause = gcCount > 0 ? (gcTimeMs / gcCount) : 0;
            double cpuLoad = getProcessCpuLoad();

            String json = String.format(Locale.ROOT,
                "{\"max_mb\": %d, \"used_mb\": %d, \"free_mb\": %d, \"gc_count\": %d, \"gc_pause_avg_ms\": %d, \"threads\": %d, \"cpu_percent\": %.1f, \"intern_pool\": %d, \"gl_skipped\": %d, \"matrix_skipped\": %d, \"uniforms_skipped\": %d}",
                maxMem, usedMem, freeMem, gcCount, avgPause, Thread.activeCount(), cpuLoad, ResourceInterner.getPoolSize(),
                GLStateOptimizer.getGlCallsFiltered(), GLStateOptimizer.getMatricesSkipped(), GLStateOptimizer.getUniformsSkipped()
            );

            File luaDir = ZomboidDir.sub("Lua");
            Files.createDirectories(luaDir.toPath());
            Files.writeString(luaDir.toPath().resolve("pzo_telemetry.json"), json);
            EnhancedRenderTelemetry.flushToDisk(luaDir);
        } catch (Exception ignored) {}
    }

    private static double getProcessCpuLoad() {
        try {
            OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            Method m = os.getClass().getMethod("getProcessCpuLoad");
            m.setAccessible(true);
            Object val = m.invoke(os);
            if (val instanceof Double) {
                double d = (Double) val;
                if (d >= 0.0) return d * 100.0;
            }
        } catch (Throwable ignored) {}
        return 0.0;
    }
}
