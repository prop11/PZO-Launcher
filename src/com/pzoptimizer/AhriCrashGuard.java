package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Keeps Ahri from crashing every launch on a graphics driver it doesn't get on with. If the last session drew with Ahri
 * and died in the driver (or inside Ahri's own native calls), Ahri's drawing half stays off and the game draws its own
 * way. Ahri Game stays on. It lasts until PZO is updated or the player changes the Ahri card.
 */
final class AhriCrashGuard {

    // Same driver list as gpu_driver_crash in diagnose_rules.json
    private static final String DRIVER =
        "(nvoglv64|nvwgf2umx|atio6axx|atig6pxx|amdxc64|ig\\w*icd64|libnvidia-glcore|libGLX_nvidia|libgallium)";
    private static final Pattern LOG_DRIVER = Pattern.compile("^# C\\s+\\[" + DRIVER, Pattern.MULTILINE);
    private static final Pattern EVENT_DRIVER = Pattern.compile("crashed in " + DRIVER);
    // The crashed thread's own stack comes first in the log, up to the blank line after its Java frames
    private static final Pattern AHRI_FRAME = Pattern.compile(
        "com\\.pzoptimizer\\.(Ahri(?!Game|CrashGuard)\\w+|SpriteOpenGLBackend|ChunkOpenGLBackend)\\b");

    private static boolean drawing, held, heldNow;

    private AhriCrashGuard() {}

    /** Whether Ahri's drawing half has to stay off this session. Runs before CrashFlag marks this session as running. */
    static boolean holds() {
        try {
            if (lastSessionCrashed()) {
                PZOConfig.setAhriHeldVersion(UpdateChecker.CURRENT_VERSION);
                heldNow = true;
            }
            held = UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion());
            if (held) {
                PZOLogger.warn("[Ahri] " + (heldNow ? "The last session crashed in the graphics driver" : "An earlier session crashed in the graphics driver")
                    + ": Ahri's drawing stays off. Switch the Ahri Renderer card off and on to try it again.");
            }
        } catch (Throwable t) {
            PZOLogger.warn("[Ahri] Crash check failed: " + t);
        }
        return held;
    }

    static void drawing(boolean on) {
        drawing = on;
    }

    /** Written into the session file, so the next launch knows Ahri was drawing. */
    static boolean isDrawing() {
        return drawing;
    }

    static boolean isHeld() {
        return held;
    }

    /** The crash happened in the session just before this one. */
    static boolean isHeldNow() {
        return heldNow;
    }

    private static boolean lastSessionCrashed() throws Exception {
        File flag = new File(new File(PZOEngineBridge.getZomboidDir(), "Lua"), CrashFlag.FILE_NAME);
        if (!flag.isFile()) return false;
        Map<String, String> last = new HashMap<>();
        for (String line : Files.readAllLines(flag.toPath(), StandardCharsets.UTF_8)) {
            int eq = line.indexOf('=');
            if (eq > 0) last.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        String pid = last.getOrDefault("pid", "");
        // An update may have fixed it already
        if (!"1".equals(last.get("ahri")) || !UpdateChecker.CURRENT_VERSION.equals(last.get("version"))
                || CrashFlag.isAlive(pid)) return false;
        long time = Long.parseLong(last.getOrDefault("time", "0"));
        if (time <= 0) return false;
        for (File log : ReportBundle.crashLogsSince(new File(".").getAbsoluteFile(), time)) {
            if (log.getName().equals("hs_err_pid" + pid + ".log") && blames(read(log))) return true;
        }
        if (!"running".equals(last.get("state"))) return false;
        for (String event : WindowsCrashEvents.since(time, pid)) {
            if (EVENT_DRIVER.matcher(event).find()) return true;
        }
        return false;
    }

    static boolean blames(String log) {
        if (LOG_DRIVER.matcher(log).find()) return true;
        int from = log.indexOf("\nJava frames:");
        if (from < 0) return false;
        int end = log.indexOf("\n\n", from + 1);
        return AHRI_FRAME.matcher(end < 0 ? log.substring(from) : log.substring(from, end)).find();
    }

    private static String read(File log) throws Exception {
        return new String(Files.readAllBytes(log.toPath()), StandardCharsets.ISO_8859_1).replace("\r\n", "\n");
    }
}
