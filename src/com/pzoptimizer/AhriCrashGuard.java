package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Recovers from a driver crash or an unexplained unclean session with Ahri active. Drawing is held first; if a
 * following session without Ahri drawing still fails without a crash record, hold its game-thread work too.
 * A new PZO version or a change to the Ahri card retries the full renderer. After a crash through a null pointer only
 * the card does: updates kept crashing the same player again.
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

    // Windows gives a call through a null pointer as offset 0 in no module
    private static final Pattern NULL_CALL = Pattern.compile("^" + WindowsCrashEvents.CRASH + ".* crashed in unknown .*, offset 0x0(,|$)");
    /** Saved in place of the version when an update must not lift the hold. */
    static final String UNTIL_SWITCHED = "until_switched";
    /** Matched by ahri_null_call_crash in diagnose_rules.json. */
    static final String NULL_CALL_NOTE = "Ahri was drawing when the last session crashed";
    private static final long OLD_CRASH_MS = 14L * 24 * 60 * 60 * 1000;

    private enum Recovery { NONE, DRIVER, NULL_CALL, DRAW_UNKNOWN, GAME_UNKNOWN }

    private static boolean drawing, held, heldNow, gameHeld;
    private static String crashNote;
    // The test puts its own records here
    static BiFunction<Long, String, List<String>> records = WindowsCrashEvents::since;

    private AhriCrashGuard() {}

    /** Whether Ahri's drawing half has to stay off this session. Runs before CrashFlag marks this session as running. */
    static boolean holds() {
        gameHeld = UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriGameHeldVersion());
        held = gameHeld || drawingHeld();
        try {
            Recovery recovery = recoveryForLastSession();
            if (recovery == Recovery.NONE) {
                keepOlderHold();
            } else {
                if (recovery == Recovery.NULL_CALL) {
                    PZOConfig.setAhriHeldVersion(UNTIL_SWITCHED);
                    crashNote = NULL_CALL_NOTE;
                } else if (!heldUntilSwitched()) {
                    PZOConfig.setAhriHeldVersion(UpdateChecker.CURRENT_VERSION);
                }
                if (recovery == Recovery.GAME_UNKNOWN) PZOConfig.setAhriGameHeldVersion(UpdateChecker.CURRENT_VERSION);
                heldNow = true;
            }
            gameHeld = UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriGameHeldVersion());
            held = gameHeld || drawingHeld();
            if (held) {
                String reason = switch (recovery) {
                    case DRIVER -> "The last session crashed in the graphics driver or Ahri's native drawing";
                    case NULL_CALL -> "The last session crashed through a null pointer while Ahri was drawing";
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

    private static boolean drawingHeld() {
        return heldUntilSwitched() || UpdateChecker.CURRENT_VERSION.equals(PZOConfig.getAhriHeldVersion());
    }

    static boolean heldUntilSwitched() {
        return UNTIL_SWITCHED.equals(PZOConfig.getAhriHeldVersion());
    }

    /** A line for the crash records when Ahri is a suspect in the last session's crash, else null. */
    static String crashNote() {
        return crashNote;
    }

    // Holds saved up to 5.6 only name the version, so the Windows records have to say which kind of crash it was
    private static void keepOlderHold() {
        String version = PZOConfig.getAhriHeldVersion();
        if (version.isEmpty() || drawingHeld()) return;
        boolean nullCall = nullCall(records.apply(System.currentTimeMillis() - OLD_CRASH_MS, ""));
        PZOConfig.setAhriHeldVersion(nullCall ? UNTIL_SWITCHED : "");
    }

    static boolean nullCall(List<String> events) {
        return events.stream().anyMatch(e -> NULL_CALL.matcher(e).find());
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
        // A running second copy is not a crash
        if (CrashFlag.isAlive(pid)) return Recovery.NONE;
        boolean drew = "1".equals(last.get("ahri"));
        boolean gameOnly = !drew && "1".equals(last.get("ahri_game")) && drawingHeld();
        if (!drew && !gameOnly) return Recovery.NONE;
        long time = Long.parseLong(last.getOrDefault("time", "0"));
        if (time <= 0) return Recovery.NONE;
        // An update may have fixed anything else already
        if (!UpdateChecker.CURRENT_VERSION.equals(last.get("version"))) {
            return drew && "running".equals(last.get("state")) && nullCall(records.apply(time, pid)) ? Recovery.NULL_CALL : Recovery.NONE;
        }
        boolean crashRecord = false;
        for (File log : ReportBundle.crashLogsSince(new File(".").getAbsoluteFile(), time)) {
            if (!log.getName().equals("hs_err_pid" + pid + ".log")) continue;
            crashRecord = true;
            if (drew && blames(read(log))) return Recovery.DRIVER;
        }
        if (!"running".equals(last.get("state"))) return Recovery.NONE;
        var events = records.apply(time, pid);
        if (drew && nullCall(events)) return Recovery.NULL_CALL;
        for (String event : events) {
            if (drew && EVENT_DRIVER.matcher(event).find()) return Recovery.DRIVER;
        }
        // A definite unrelated native crash is handled by the normal crash diagnosis. Driver resets don't name a program,
        // so they prove nothing here.
        if (crashRecord || namesModule(events)) return Recovery.NONE;
        return drew ? Recovery.DRAW_UNKNOWN : Recovery.GAME_UNKNOWN;
    }

    static boolean namesModule(List<String> events) {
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
