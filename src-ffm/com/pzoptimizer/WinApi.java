package com.pzoptimizer;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * pzo_native.c's Windows queries done from Java with the foreign function API (Java 22+): CPU topology, the current
 * timer resolution and the drive check. Only kernel32 and ntdll are touched, both signed by Microsoft. Built with --release 22 into the same
 * jar and only loaded by PZONative after a version check, so Java 17 never sees this class.
 */
final class WinApi implements OsApi {

    private static final int RELATION_PROCESSOR_CORE = 0;
    private static final int IOCTL_STORAGE_QUERY_PROPERTY = 0x2D1400;
    private static final int STORAGE_DEVICE_SEEK_PENALTY_PROPERTY = 7;

    private final Arena arena = Arena.global();

    private final MethodHandle getLogicalProcessorInformationEx, getVolumePathNameW, createFileW, deviceIoControl,
        closeHandle, setEnvironmentVariableW, ntQueryTimerResolution;

    private int physicalCores, performanceCores, logicalProcessors;
    private long pCoreMask;

    WinApi() {
        Linker linker = Linker.nativeLinker();
        SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32.dll", arena);
        SymbolLookup ntdll = SymbolLookup.libraryLookup("ntdll.dll", arena);

        getLogicalProcessorInformationEx = fn(linker, k32, "GetLogicalProcessorInformationEx",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
        getVolumePathNameW = fn(linker, k32, "GetVolumePathNameW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        createFileW = fn(linker, k32, "CreateFileW",
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
        deviceIoControl = fn(linker, k32, "DeviceIoControl",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        closeHandle = fn(linker, k32, "CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        setEnvironmentVariableW = fn(linker, k32, "SetEnvironmentVariableW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        ntQueryTimerResolution = fn(linker, ntdll, "NtQueryTimerResolution",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));

        // Same GPU driver hints initNative sets
        try {
            int r1 = (int) setEnvironmentVariableW.invokeExact(wide("__GL_THREADED_OPTIMIZATIONS"), wide("1"));
            int r2 = (int) setEnvironmentVariableW.invokeExact(wide("__GL_YIELD"), wide("NOTHING"));
        } catch (Throwable ignored) {}

        detectTopology();
    }

    private static MethodHandle fn(Linker linker, SymbolLookup lib, String name, FunctionDescriptor desc) {
        return lib.find(name).map(addr -> linker.downcallHandle(addr, desc)).orElse(null);
    }

    private MemorySegment wide(String s) {
        return arena.allocateFrom(s, StandardCharsets.UTF_16LE);
    }

    private void detectTopology() {
        int logical = Runtime.getRuntime().availableProcessors();
        physicalCores = performanceCores = logicalProcessors = logical;
        pCoreMask = logical >= 64 ? -1L : (1L << logical) - 1;
        if (getLogicalProcessorInformationEx == null) return;
        try (Arena a = Arena.ofConfined()) {
            MemorySegment len = a.allocate(JAVA_INT);
            int probe = (int) getLogicalProcessorInformationEx.invokeExact(RELATION_PROCESSOR_CORE, MemorySegment.NULL, len);
            int size = len.get(JAVA_INT, 0);
            if (size <= 0) return;
            MemorySegment buf = a.allocate(size, 8);
            if ((int) getLogicalProcessorInformationEx.invokeExact(RELATION_PROCESSOR_CORE, buf, len) == 0) return;

            // SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX: Relationship @0, Size @4, then PROCESSOR_RELATIONSHIP with
            // EfficiencyClass @9, GroupCount @30 and 16-byte GROUP_AFFINITY entries (Mask first) from @32
            int maxClass = 0, phys = 0, logicalCount = 0;
            for (long off = 0; off < size; ) {
                int entrySize = buf.get(JAVA_INT, off + 4);
                if (entrySize <= 0) break;
                if (buf.get(JAVA_INT, off) == RELATION_PROCESSOR_CORE) {
                    phys++;
                    maxClass = Math.max(maxClass, buf.get(JAVA_BYTE, off + 9) & 0xFF);
                    int groups = buf.get(JAVA_SHORT, off + 30) & 0xFFFF;
                    for (int g = 0; g < groups; g++) {
                        logicalCount += Long.bitCount(buf.get(JAVA_LONG, off + 32 + g * 16L));
                    }
                }
                off += entrySize;
            }
            int pCount = 0;
            long mask = 0;
            for (long off = 0; off < size; ) {
                int entrySize = buf.get(JAVA_INT, off + 4);
                if (entrySize <= 0) break;
                if (buf.get(JAVA_INT, off) == RELATION_PROCESSOR_CORE && (buf.get(JAVA_BYTE, off + 9) & 0xFF) == maxClass) {
                    pCount++;
                    if ((buf.get(JAVA_SHORT, off + 30) & 0xFFFF) > 0) mask |= buf.get(JAVA_LONG, off + 32);
                }
                off += entrySize;
            }
            if (phys > 0) {
                physicalCores = phys;
                logicalProcessors = logicalCount > 0 ? logicalCount : logical;
                performanceCores = pCount;
                if (mask != 0) pCoreMask = mask;
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public int timerResolution100ns() {
        if (ntQueryTimerResolution == null) return 156250;
        try (Arena a = Arena.ofConfined()) {
            MemorySegment min = a.allocate(JAVA_INT), max = a.allocate(JAVA_INT), cur = a.allocate(JAVA_INT);
            if ((int) ntQueryTimerResolution.invokeExact(min, max, cur) != 0) return 156250;
            return cur.get(JAVA_INT, 0);
        } catch (Throwable t) {
            return 156250;
        }
    }

    @Override
    public int physicalCores() { return physicalCores; }

    @Override
    public int performanceCores() { return performanceCores; }

    @Override
    public int logicalProcessors() { return logicalProcessors; }

    @Override
    public long performanceCoreMask() { return pCoreMask; }

    @Override
    public boolean isSolidStateDrive(String path) {
        if (path == null || getVolumePathNameW == null || createFileW == null || deviceIoControl == null) return true;
        try (Arena a = Arena.ofConfined()) {
            MemorySegment vol = a.allocate(520 * 2, 2);
            if ((int) getVolumePathNameW.invokeExact(a.allocateFrom(path, StandardCharsets.UTF_16LE), vol, 520) == 0) return true;
            String volume = vol.getString(0, StandardCharsets.UTF_16LE);
            if (volume.endsWith("\\")) volume = volume.substring(0, volume.length() - 1);

            MemorySegment dev = (MemorySegment) createFileW.invokeExact(
                a.allocateFrom("\\\\.\\" + volume, StandardCharsets.UTF_16LE), 0, 3, MemorySegment.NULL, 3, 0, MemorySegment.NULL);
            if (dev.address() == -1L || dev.address() == 0) return true;
            try {
                // STORAGE_PROPERTY_QUERY {PropertyId, QueryType 0, AdditionalParameters} -> DEVICE_SEEK_PENALTY_DESCRIPTOR
                MemorySegment query = a.allocate(12, 4);
                query.set(JAVA_INT, 0, STORAGE_DEVICE_SEEK_PENALTY_PROPERTY);
                MemorySegment result = a.allocate(12, 4);
                MemorySegment returned = a.allocate(JAVA_INT);
                int ok = (int) deviceIoControl.invokeExact(dev, IOCTL_STORAGE_QUERY_PROPERTY, query, 12, result, 12,
                    returned, MemorySegment.NULL);
                return ok == 0 || result.get(JAVA_BYTE, 8) == 0;
            } finally {
                int ignored = (int) closeHandle.invokeExact(dev);
            }
        } catch (Throwable t) {
            return true;
        }
    }
}
