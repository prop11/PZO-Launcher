package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Recovers from a driver crash or an unexplained unclean session with Ahri active. Drawing is held first; if a
 * following session without Ahri drawing still fails without a crash record, hold its game-thread work too.
 * A new PZO version or a change to the Ahri card retries the full renderer.
 */
final class AhriCrashGuard {

    // Same driver list as gpu_driver_crash in diagnose_rules.json
    private static final String DRIVER =
        "(nvoglv64|nvwgf2umx|atio6axx|atig6pxx|amdxc64|ig\\w*icd64|libnvidia-glcore|libGLX_nvidia|libgallium)";
    private static final Pattern LOG_DRIVER = Pattern.compile("^# C\\s+\\[" + DRIVER, Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
    private static final Pattern EVENT_DRIVER = Pattern.compile(
        "crashed in " + DRIVER + "|^" + DriverEvents.CRASH, Pattern.CASE_INSENSITIVE);
    // Code outside every DLL: Windows can't say whose, and a graphics driver runs code like that too
    private static final String UNKNOWN_MODULE = " crashed in unknown";
    // The crashed thread's own stack comes first in the log, up to the blank line after its Java frames
    private static final Pattern AHRI_FRAME = Pattern.compile(
        "com\\.pzoptimizer\\.(Ahri(?!Game|CrashGuard)\\w+|SpriteOpenGLBackend|ChunkOpenGLBackend)\\b");

    private enum Recovery { NONE, DRIVER, DRAW_UNKNOWN, GAME_UNKNOWN }

    private static boolean drawing, held, heldNow, gameHeld;

    private AhriCrashGuard() {}

    /** Whether Ahri's drawing half has to stay off this session. Runs before CrashFlag marks this session as running. */
    static boolean holds() {
        gameHeld = UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriGameHeldVersion());
        held = gameHeld || UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion());
        try {
            Recovery recovery = recoveryForLastSession();
            if (recovery != Recovery.NONE) {
                PZOConfig.setAhriHeldVersion(UpdateChecker.CURRENT_VERSION);
                if (recovery == Recovery.GAME_UNKNOWN) PZOConfig.setAhriGameHeldVersion(UpdateChecker.CURRENT_VERSION);
                heldNow = true;
            }
            gameHeld = UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriGameHeldVersion());
            held = gameHeld || UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion());
            if (held) {
                String reason = switch (recovery) {
                    case DRIVER -> "The last session crashed in the graphics driver or Ahri's native drawing";
                    case DRAW_UNKNOWN -> "The last session crashed or was closed for an unknown reason while Ahri was drawing";
                    case GAME_UNKNOWN -> "The last session crashed or was closed for an unknown reason even with Ahri drawing held";
                    case NONE -> "Ahri recovery is still active from an earlier session";
                };
                PZOLogger.warn("[Ahri] " + reason + ": " + (gameHeld ? "drawing and game-thread work stay off" : "drawing stays off")
                    + ". Switch the Ahri Renderer card off and on to try it again.");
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

    static boolean isGameHeld() {
        return gameHeld;
    }

    /** The recovery was triggered by the session just before this one. */
    static boolean isHeldNow() {
        return heldNow;
    }

    private static Recovery recoveryForLastSession() throws Exception {
        File flag = new File(new File(PZOEngineBridge.getZomboidDir(), "Lua"), CrashFlag.FILE_NAME);
        if (!flag.isFile()) return Recovery.NONE;
        Map<String, String> last = new HashMap<>();
        for (String line : Files.readAllLines(flag.toPath(), StandardCharsets.UTF_8)) {
            int eq = line.indexOf('=');
            if (eq > 0) last.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        String pid = last.getOrDefault("pid", "");
        // An update may have fixed it already. A running second copy is not a crash.
        if (!UpdateChecker.CURRENT_VERSION.equals(last.get("version")) || CrashFlag.isAlive(pid)) return Recovery.NONE;
        boolean drew = "1".equals(last.get("ahri"));
        boolean gameOnly = !drew && "1".equals(last.get("ahri_game"))
            && UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion());
        if (!drew && !gameOnly) return Recovery.NONE;
        long time = Long.parseLong(last.getOrDefault("time", "0"));
        if (time <= 0) return Recovery.NONE;
        boolean crashRecord = false;
        for (File log : ReportBundle.crashLogsSince(new File(".").getAbsoluteFile(), time)) {
            if (!log.getName().equals("hs_err_pid" + pid + ".log")) continue;
            crashRecord = true;
            if (drew && blames(read(log))) return Recovery.DRIVER;
        }
        if (!"running".equals(last.get("state"))) return Recovery.NONE;
        var events = WindowsCrashEvents.since(time, pid);
        for (String event : events) {
            if (drew && EVENT_DRIVER.matcher(event).find()) return Recovery.DRIVER;
        }
        // A definite unrelated native crash is handled by the normal crash diagnosis. Driver resets don't name a program,
        // so they prove nothing here.
        if (crashRecord || namesModule(events)) return Recovery.NONE;
        return drew ? Recovery.DRAW_UNKNOWN : Recovery.GAME_UNKNOWN;
    }

    static boolean namesModule(java.util.List<String> events) {
        return events.stream().anyMatch(e -> e.startsWith(WindowsCrashEvents.CRASH) && !e.contains(UNKNOWN_MODULE));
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
