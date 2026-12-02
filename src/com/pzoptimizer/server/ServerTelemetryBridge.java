package com.pzoptimizer.server;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import zombie.ZomboidFileSystem;

/** Publishes TPS, memory, GC pause and thread metrics for server admins and Discord bots. */
public class ServerTelemetryBridge {
    public static void startTelemetryDaemon() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(5000);
                    writeTelemetry();
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable ignored) {}
            }
        });
        t.setName("PZO-Server-Telemetry");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
        PZOServerLogger.success("ServerTelemetryBridge active (Streaming metrics to pzo_server_telemetry.json every 5s)");
    }

    private static void writeTelemetry() {
        try {
            ZomboidFileSystem fileSystem = ZomboidFileSystem.instance;
            // GameServer processes -cachedir before initializing the filesystem.
            if (!fileSystem.isInitialized()) return;
            Path luaDir = Path.of(fileSystem.getCacheDir(), "Lua");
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
                "{\"server_optimized\": true, \"max_mb\": %d, \"used_mb\": %d, \"free_mb\": %d, \"gc_count\": %d, \"gc_pause_avg_ms\": %d, \"threads\": %d, \"cpu_percent\": %.1f, \"timestamp\": %d}",
                maxMem, usedMem, freeMem, gcCount, avgPause, Thread.activeCount(), cpuLoad, System.currentTimeMillis()
            );

            Files.createDirectories(luaDir);
            Files.writeString(luaDir.resolve("pzo_server_telemetry.json"), json);
        } catch (Throwable ignored) {}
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
