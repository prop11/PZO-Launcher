package com.pzoptimizer;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.util.concurrent.ConcurrentHashMap;
import zombie.Lua.LuaManager;

/**
 * Throttles mods that rewrite a file every frame or tick (PZ_Map and PZ_Pulse rewrite heartbeat.txt ~120 times a
 * second), which stalls the main thread on NTFS. Writes to heartbeat/pulse/ping files within 2 s of the last one get a
 * LuaFileWriter that writes to nowhere. Every other file is left alone, so a mod saving its settings twice in a row
 * keeps both saves. Hooked in Java (DiskIOPacerPatch), not by a Lua wrapper: 42.23 finds the calling mod from the
 * nearest Lua frame, and a wrapper frame would hide the mod.
 */
public final class DiskIOPacer {

    private static final ConcurrentHashMap<String, Long> lastWriteTimestamps = new ConcurrentHashMap<>();
    private static volatile LuaManager.GlobalObject.LuaFileWriter cachedDummyWriter = null;
    private static final long HEARTBEAT_THROTTLE_MS = 2000L;

    public static void initialize() {
        PZOLogger.success("[DiskIOPacer] Armed: File I/O Throttle & Heartbeat Journal Contention Defense");
    }

    public static LuaManager.GlobalObject.LuaFileWriter getDummyFileWriter() {
        if (cachedDummyWriter == null) {
            try {
                PrintWriter pw = new PrintWriter(OutputStream.nullOutputStream());
                cachedDummyWriter = new LuaManager.GlobalObject.LuaFileWriter(pw);
            } catch (Throwable t) {
                PZOLogger.warn("[DiskIOPacer] Notice creating dummy writer: " + t.getMessage());
            }
        }
        return cachedDummyWriter;
    }

    /** Called first thing in getFileWriter: a writer to nowhere, or null to let the game open the file. */
    public static LuaManager.GlobalObject.LuaFileWriter throttled(String filename, boolean append) {
        try {
            return shouldThrottle(filename, append) ? getDummyFileWriter() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Same for 42.22's getModFileWriter, keyed by mod and file. */
    public static LuaManager.GlobalObject.LuaFileWriter throttledMod(String modId, String filename, boolean append) {
        if (filename == null) return null;
        return throttled(modId + "/" + filename, append);
    }

    public static boolean shouldThrottle(String filename, boolean append) {
        if (filename == null) return false;
        String lower = filename.toLowerCase().replace('\\', '/');

        if (lower.contains("heartbeat") || lower.contains("pulse") || lower.contains("temp_print_log") || lower.contains("ping.txt")) {
            long now = System.currentTimeMillis();
            Long last = lastWriteTimestamps.get(lower);
            if (last != null && (now - last) < HEARTBEAT_THROTTLE_MS) {
                return true;
            }
            lastWriteTimestamps.put(lower, now);
        }
        return false;
    }
}
