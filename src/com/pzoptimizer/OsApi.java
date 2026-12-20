package com.pzoptimizer;

/**
 * The OS queries PZONative makes, for when pzo_native64.dll isn't loaded (Smart App Control, missing file). WinApi does
 * them through the Java 22+ foreign function API straight into the signed Windows DLLs, so nothing unsigned loads.
 * Mirrors the matching functions in native/pzo_native.c.
 */
interface OsApi {
    int timerResolution100ns();
    int physicalCores();
    int performanceCores();
    int logicalProcessors();
    long performanceCoreMask();
    boolean isSolidStateDrive(String path);
}
