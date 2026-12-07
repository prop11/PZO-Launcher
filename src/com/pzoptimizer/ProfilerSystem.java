package com.pzoptimizer;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.List;

/**
 * Memory and scene history for the profiler's System tab: one sample a second from a sleeping daemon thread (heap,
 * the heap's floor after collections, collections, allocation rate, zombies, objects, vehicles, frame rate), kept
 * for the last minute and, in 10 s steps, the last hour. A sample takes a few microseconds, so it runs from the first
 * Lua load whether the profiler is open or not; that is what lets the window show the last hour when it opens.
 */
final class ProfilerSystem {
    private static Thread thread;
    private static final Object lock = new Object();

    // Last 60 s
    private static final int SHORT = 60;
    private static final float[] sHeap = new float[SHORT], sAlloc = new float[SHORT], sGcMs = new float[SHORT], sFps = new float[SHORT];
    private static final int[] sGc = new int[SHORT], sZombies = new int[SHORT];
    private static int sHead, sCount;

    // Last hour in 10 s steps
    private static final int LONG = 360;
    private static final float[] lMin = new float[LONG], lMax = new float[LONG], lAvg = new float[LONG], lAlloc = new float[LONG];
    private static final int[] lGc = new int[LONG];
    private static int lHead, lCount;
    private static float accMin = Float.MAX_VALUE, accMax, accSum, accAlloc;
    private static int accN, accGc;

    // Now
    private static float heapMb, heapMaxMb, floorMb, floorBaseMb = -1, allocMbs, freedMbTotal;
    private static int zombies, objects, vehicles;
    private static long gcTotal, startMs;

    private ProfilerSystem() {}

    static synchronized void ensureStarted() {
        if (thread != null) return;
        startMs = System.currentTimeMillis();
        thread = new Thread(ProfilerSystem::run, "PZO-ProfilerStats");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private static void run() {
        long lastGc = -1, lastGcMs = -1, lastAlloc = -1, lastFrames = LiveProfiler.framesEver;
        float lastHeap = -1;
        com.sun.management.ThreadMXBean tb = null;
        try {
            tb = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        } catch (Throwable ignored) {
        }
        while (true) {
            try {
                Thread.sleep(1000);
                Runtime rt = Runtime.getRuntime();
                float used = (rt.totalMemory() - rt.freeMemory()) / 1048576f;
                long gcCount = 0, gcMs = 0;
                for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
                    gcCount += Math.max(0, b.getCollectionCount());
                    gcMs += Math.max(0, b.getCollectionTime());
                }
                long floor = 0;
                List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
                for (MemoryPoolMXBean p : pools) {
                    if (p.getType() != MemoryType.HEAP) continue;
                    java.lang.management.MemoryUsage u = p.getCollectionUsage();
                    if (u != null) floor += u.getUsed();
                }
                long alloc = -1;
                if (tb != null) {
                    long[] ids = tb.getAllThreadIds();
                    long[] bytes = tb.getThreadAllocatedBytes(ids);
                    alloc = 0;
                    for (long b : bytes) if (b > 0) alloc += b;
                }
                long frames = LiveProfiler.framesEver;
                int z = 0, o = 0, v = 0;
                try {
                    zombie.iso.IsoCell cell = zombie.iso.IsoWorld.instance == null ? null : zombie.iso.IsoWorld.instance.currentCell;
                    if (cell != null) {
                        z = cell.getZombieList().size();
                        o = cell.getObjectList().size();
                        v = cell.getVehicles().size();
                    }
                } catch (Throwable ignored) {
                }
                int gcs = lastGc < 0 ? 0 : (int) Math.max(0, gcCount - lastGc);
                float gcPause = lastGcMs < 0 ? 0 : Math.max(0, gcMs - lastGcMs);
                // Threads that ended take their counts with them, so a drop reads as nothing allocated
                float allocMb = lastAlloc < 0 || alloc < 0 ? 0 : Math.max(0, (alloc - lastAlloc) / 1048576f);
                float fps = Math.max(0, frames - lastFrames);
                synchronized (lock) {
                    heapMb = used;
                    heapMaxMb = rt.maxMemory() / 1048576f;
                    floorMb = floor / 1048576f;
                    if (floorMb > 0 && System.currentTimeMillis() - startMs < 300_000L && (floorBaseMb < 0 || floorMb < floorBaseMb)) {
                        floorBaseMb = floorMb;
                    }
                    allocMbs = allocMb;
                    if (gcs > 0 && lastHeap >= 0) freedMbTotal += Math.max(0, lastHeap + allocMb - used);
                    gcTotal += gcs;
                    zombies = z;
                    objects = o;
                    vehicles = v;
                    sHeap[sHead] = used;
                    sAlloc[sHead] = allocMb;
                    sGc[sHead] = gcs;
                    sGcMs[sHead] = gcPause;
                    sZombies[sHead] = z;
                    sFps[sHead] = fps;
                    sHead = (sHead + 1) % SHORT;
                    if (sCount < SHORT) sCount++;
                    accMin = Math.min(accMin, used);
                    accMax = Math.max(accMax, used);
                    accSum += used;
                    accAlloc += allocMb;
                    accGc += gcs;
                    if (++accN == 10) {
                        lMin[lHead] = accMin;
                        lMax[lHead] = accMax;
                        lAvg[lHead] = accSum / accN;
                        lAlloc[lHead] = accAlloc / accN;
                        lGc[lHead] = accGc;
                        lHead = (lHead + 1) % LONG;
                        if (lCount < LONG) lCount++;
                        accMin = Float.MAX_VALUE;
                        accMax = accSum = accAlloc = 0;
                        accN = accGc = 0;
                    }
                }
                lastGc = gcCount;
                lastGcMs = gcMs;
                lastAlloc = alloc;
                lastFrames = frames;
                lastHeap = used;
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * SY heap MB, max MB, floor MB, floor in the first 5 min, GCs in 60 s, GCs in 10 s, GCs since start, MB freed per
     * GC, allocation MB/s (last 10 s), zombies, objects, vehicles, minutes running; S1 per second (oldest first): heap,
     * alloc MB, GCs, GC ms, zombies, fps; S10 per 10 s: min, max, avg heap, alloc MB/s, GCs.
     */
    static void rows(StringBuilder sb) {
        synchronized (lock) {
            int gc60 = 0, gc10 = 0;
            float alloc10 = 0;
            for (int i = 0; i < sCount; i++) {
                int idx = Math.floorMod(sHead - 1 - i, SHORT);
                gc60 += sGc[idx];
                if (i < 10) {
                    gc10 += sGc[idx];
                    alloc10 += sAlloc[idx];
                }
            }
            sb.append("SY\t").append(LiveProfiler.fmt(heapMb)).append('\t').append(LiveProfiler.fmt(heapMaxMb)).append('\t')
                .append(LiveProfiler.fmt(floorMb)).append('\t').append(LiveProfiler.fmt(floorBaseMb)).append('\t').append(gc60).append('\t')
                .append(gc10).append('\t').append(gcTotal).append('\t').append(LiveProfiler.fmt(gcTotal > 0 ? freedMbTotal / gcTotal : 0)).append('\t')
                .append(LiveProfiler.fmt(alloc10 / Math.max(1, Math.min(10, sCount)))).append('\t').append(zombies).append('\t').append(objects)
                .append('\t').append(vehicles).append('\t').append((System.currentTimeMillis() - startMs) / 60000).append('\n');
            for (int i = sCount - 1; i >= 0; i--) {
                int idx = Math.floorMod(sHead - 1 - i, SHORT);
                sb.append("S1\t").append(LiveProfiler.fmt(sHeap[idx])).append('\t').append(LiveProfiler.fmt(sAlloc[idx])).append('\t')
                    .append(sGc[idx]).append('\t').append(LiveProfiler.fmt(sGcMs[idx])).append('\t').append(sZombies[idx]).append('\t')
                    .append(LiveProfiler.fmt(sFps[idx])).append('\n');
            }
            for (int i = lCount - 1; i >= 0; i--) {
                int idx = Math.floorMod(lHead - 1 - i, LONG);
                sb.append("S10\t").append(LiveProfiler.fmt(lMin[idx])).append('\t').append(LiveProfiler.fmt(lMax[idx])).append('\t')
                    .append(LiveProfiler.fmt(lAvg[idx])).append('\t').append(LiveProfiler.fmt(lAlloc[idx])).append('\t').append(lGc[idx]).append('\n');
            }
        }
    }
}
