package com.pzoptimizer;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import se.krka.kahlua.integration.LuaReturn;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.LuaClosure;
import zombie.GameTime;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.core.PerformanceSettings;
import zombie.core.opengl.RenderThread;
import zombie.iso.IsoCamera;
import zombie.network.GameClient;

/**
 * "Find what slows my PC": measures the player's own PC with parts of PZO switched off, so a report of worse FPS
 * with PZO turns into which part costs what on that hardware.
 *
 * Part 1, in the game the player is in: PZO as set, fork/join batches on the game thread only, then PZO as set
 * again (the gap between the two PZO runs is the noise). Part 2 is a launch with the Ahri card off and part 3 a launch with no PZO
 * patches; Ahri and the class patches only change at launch. Those launches continue the save on their own,
 * measure, and close the game. The next normal launch shows the report.
 *
 * The player stands still: moving more than a few tiles or getting hurt stops the check. It measures at the player's
 * own FPS cap and VSync, since that's what they play with. Single player only. Ticked from the main loop wrapper
 * (EngineThreadGovernor), which also runs in the stock launch.
 */
final class SlowCheck {

    private enum Phase { OFF, MENU, LOADING, SETTLE, SWITCH, MEASURE, CLOSING }

    private static final long FIRST_SETTLE_NS = 4_000_000_000L;
    // A fresh launch still streams the area in and compiles shaders for a while after the first frame
    private static final long LAUNCH_SETTLE_NS = 25_000_000_000L;
    private static final long SWITCH_SETTLE_NS = 3_000_000_000L;
    private static final long MEASURE_NS = 20_000_000_000L;
    private static final long CLOSE_DELAY_NS = 6_000_000_000L;
    private static final long MENU_REQUEUE_NS = 20_000_000_000L;
    private static final long LAUNCH_TIMEOUT_NS = 600_000_000_000L;
    private static final float MAX_MOVE_TILES = 4f;
    private static final float MAX_HEALTH_LOSS = 5f;

    private record Segment(String name, String label, Runnable on, Runnable off, String skipped) {}

    private static final List<Segment> segments = new ArrayList<>();
    private static int segIndex;
    private static Phase phase = Phase.OFF;
    private static long phaseStart, launchStart, lastQueueAttempt, lastTextNs;
    private static boolean measuringLaunch;
    private static float startX, startY, startHealth = -1f, zoom = -1f;
    private static int lastFrameCount = -1;
    private static long lastFrameNs, measuredNs;
    private static int skippedFrames;
    private static final List<Long> frames = new ArrayList<>();
    private static java.lang.reflect.Field forceDoneField;

    private SlowCheck() {}

    private static boolean armed;

    // First main loop tick of a launch the state file marks for measuring (not earlier: this class names game types)
    private static void armForLaunch() {
        armed = true;
        if (!SlowCheckState.measuringLaunch()) return;
        measuringLaunch = true;
        launchStart = System.nanoTime();
        segments.clear();
        boolean stock = SlowCheckState.stockLaunch();
        segments.add(new Segment(stock ? "stock" : "noahri", stock ? "No PZO (stock game)" : "PZO with Ahri off",
            null, null, null));
        zoom = parseFloat(SlowCheckState.atLaunch().get("zoom"), -1f);
        phase = Phase.MENU;
        SlowCheckState.ticking = true;
        PZOLogger.info("[SlowCheck] Launch step " + SlowCheckState.launchStep() + ": will continue the save and measure");
    }

    /** From the settings screen. "" when started, else why not: ingame, multiplayer, running. */
    static String start() {
        armed = true;
        if (phase != Phase.OFF) return "running";
        if (GameClient.client) return "multiplayer";
        IsoPlayer p = IsoPlayer.players[0];
        if (p == null || p.isDead() || !"IngameState".equals(stateName())) return "ingame";
        segments.clear();
        segments.add(new Segment("pzo", "PZO as you have it", null, null, null));
        segments.add(new Segment("workers", "Worker threads off (game thread does the batches)",
            () -> FrameWorkers.callerOnly = true, () -> FrameWorkers.callerOnly = false, null));
        segments.add(new Segment("pzo2", "PZO as you have it, again", null, null, null));

        Map<String, String> s = new java.util.LinkedHashMap<>();
        s.put("started", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new java.util.Date()));
        s.put("version", UpdateChecker.CURRENT_VERSION);
        s.put("hw", HardwareProbe.getRealSummary());
        s.put("gl", glInfo());
        s.put("os", System.getProperty("os.name", "") + " " + System.getProperty("os.version", ""));
        s.put("java", System.getProperty("java.version", ""));
        s.put("ahri", Boolean.toString(LaunchOptimization.AHRI_RENDERER.enabled()));
        s.put("workers", Integer.toString(FrameWorkers.workerCount()));
        s.put("cap", PerformanceSettings.instance.isFramerateUncapped() ? "uncapped"
            : Integer.toString(PerformanceSettings.getLockFPS()));
        s.put("vsync", Boolean.toString(Core.getInstance().getOptionVSync()));
        s.put("zoom", String.format(Locale.ROOT, "%.2f", Core.getInstance().getZoom(0)));
        s.put("mods", Integer.toString(activeModCount()));
        SlowCheckState.write(s);
        zoom = Core.getInstance().getZoom(0);
        measuringLaunch = false;
        segIndex = 0;
        pinPlayer(p);
        enter(Phase.SETTLE);
        SlowCheckState.ticking = true;
        PZOLogger.info("[SlowCheck] Started: " + s);
        return "";
    }

    static void cancel() {
        if (phase == Phase.OFF) return;
        stop("cancelled");
    }

    static boolean running() {
        return phase != Phase.OFF;
    }

    /** The finished report for the main menu, or "" when there's none waiting. */
    static String pendingReport() {
        if (!"report".equals(SlowCheckState.read().get("step"))) return "";
        try {
            return new String(java.nio.file.Files.readAllBytes(SlowCheckState.reportFile().toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** The player closed the report: the check is over (the report file stays for later). */
    static void reportSeen() {
        if ("report".equals(SlowCheckState.read().get("step"))) SlowCheckState.clear();
    }

    static void tick() {
        if (!armed && phase == Phase.OFF) armForLaunch();
        if (phase == Phase.OFF) return;
        long now = System.nanoTime();
        try {
            String state = stateName();
            if (measuringLaunch && now - launchStart > LAUNCH_TIMEOUT_NS) {
                stop("timeout in " + phase);
                return;
            }
            switch (phase) {
                case MENU -> {
                    if (!"MainScreenState".equals(state)) {
                        if (state.contains("Loading")) enter(Phase.LOADING);
                        break;
                    }
                    // Lua reloads for the save's mods drop the handler, so it goes in again while on the menu
                    if (lastQueueAttempt == 0 || now - lastQueueAttempt > MENU_REQUEUE_NS) {
                        lastQueueAttempt = now;
                        runLua(CONTINUE_LUA);
                    }
                }
                case LOADING -> {
                    if ("GameLoadingState".equals(state)) pressClickToStart();
                    IsoPlayer p = IsoPlayer.players[0];
                    if ("IngameState".equals(state) && p != null) {
                        pinPlayer(p);
                        enter(Phase.SETTLE);
                    }
                }
                case SETTLE, SWITCH, MEASURE -> {
                    IsoPlayer p = IsoPlayer.players[0];
                    if (p == null || p.isDead()) {
                        stop("player gone");
                        return;
                    }
                    if (Math.abs(p.getX() - startX) > MAX_MOVE_TILES || Math.abs(p.getY() - startY) > MAX_MOVE_TILES) {
                        stop("moved");
                        return;
                    }
                    if (startHealth - p.getBodyDamage().getHealth() > MAX_HEALTH_LOSS) {
                        stop("hurt");
                        return;
                    }
                    if (zoom > 0f) {
                        Core.getInstance().offscreenBuffer.autoZoom[0] = false;
                        Core.getInstance().offscreenBuffer.setZoomAndTargetZoom(0, zoom);
                    }
                    // The Survival Guide and similar panels pause single player on load; nobody is at the keys
                    if (measuringLaunch && phase != Phase.MEASURE && now - lastTextNs > 1_000_000_000L) unpause();
                    if (phase == Phase.SETTLE) {
                        if (now - phaseStart >= (measuringLaunch ? LAUNCH_SETTLE_NS : FIRST_SETTLE_NS)) beginSegment();
                    } else if (phase == Phase.SWITCH) {
                        if (now - phaseStart >= SWITCH_SETTLE_NS) startMeasuring();
                    } else {
                        sample(now);
                        if (measuredNs >= MEASURE_NS) endSegment();
                    }
                    showStatus(now);
                }
                case CLOSING -> {
                    if (now - phaseStart >= CLOSE_DELAY_NS) {
                        phase = Phase.OFF;
                        SlowCheckState.ticking = false;
                        Core.getInstance().quitToDesktop();
                    }
                }
                default -> { }
            }
        } catch (Throwable t) {
            PZOLogger.warn("[SlowCheck] " + t);
            stop("error: " + t.getClass().getSimpleName());
        }
    }

    private static void pinPlayer(IsoPlayer p) {
        startX = p.getX();
        startY = p.getY();
        startHealth = p.getBodyDamage().getHealth();
    }

    private static void beginSegment() {
        // Skipped parts take no time; they show up in the report as skipped
        while (segIndex < segments.size() && segments.get(segIndex).skipped() != null) {
            PZOLogger.info("[SlowCheck] Skipping " + segments.get(segIndex).name() + ": " + segments.get(segIndex).skipped());
            segIndex++;
        }
        if (segIndex >= segments.size()) {
            finishLaunch();
            return;
        }
        Segment g = segments.get(segIndex);
        if (g.on() != null) g.on().run();
        enter(Phase.SWITCH);
    }

    private static void startMeasuring() {
        frames.clear();
        measuredNs = 0;
        skippedFrames = 0;
        lastFrameCount = -1;
        enter(Phase.MEASURE);
    }

    private static void sample(long now) {
        int fc = IsoCamera.frameState.frameCount;
        if (fc == lastFrameCount) return;
        boolean counted = lastFrameCount != -1;
        lastFrameCount = fc;
        long dt = now - lastFrameNs;
        lastFrameNs = now;
        if (!counted) return;
        // A paused world or an unfocused window runs differently, so those frames don't count
        if (GameTime.isGamePaused() || !org.lwjglx.opengl.Display.isActive() || dt > 1_000_000_000L) {
            skippedFrames++;
            return;
        }
        frames.add(dt);
        measuredNs += dt;
    }

    private static void endSegment() {
        Segment g = segments.get(segIndex);
        if (g.off() != null) g.off().run();
        Map<String, String> s = SlowCheckState.read();
        s.put("seg." + g.name(), stats());
        SlowCheckState.write(s);
        PZOLogger.info("[SlowCheck] " + g.name() + ": " + s.get("seg." + g.name()));
        segIndex++;
        beginSegment();
    }

    // fps,low1,medianMs,frames,skipped
    private static String stats() {
        long[] t = new long[frames.size()];
        for (int i = 0; i < t.length; i++) t[i] = frames.get(i);
        Arrays.sort(t);
        double fps = t.length * 1e9 / Math.max(1L, measuredNs);
        double p99 = t.length == 0 ? 0 : t[Math.min(t.length - 1, (int) Math.floor(t.length * 0.99))] / 1e6;
        double median = t.length == 0 ? 0 : t[t.length / 2] / 1e6;
        double low = p99 > 0 ? 1000.0 / p99 : 0;
        return String.format(Locale.ROOT, "%.1f,%.1f,%.2f,%d,%d", fps, low, median, t.length, skippedFrames);
    }

    private static void finishLaunch() {
        Map<String, String> s = SlowCheckState.read();
        String step = s.getOrDefault("step", "");
        String next;
        if (!measuringLaunch) {
            next = Boolean.parseBoolean(s.get("ahri")) ? "noahri" : "stock";
        } else {
            next = "noahri".equals(step) ? "stock" : "report";
        }
        s.put("step", next);
        s.put("tries", "0");
        SlowCheckState.write(s);
        if ("report".equals(next)) writeReport(s);
        int part = "noahri".equals(next) ? 2 : "stock".equals(next) ? (Boolean.parseBoolean(s.get("ahri")) ? 3 : 2) : 0;
        int parts = Boolean.parseBoolean(s.get("ahri")) ? 3 : 2;
        setText("report".equals(next)
            ? "getText('UI_PZO_SlowCheck_Closing_Done')"
            : "string.format(getText('UI_PZO_SlowCheck_Closing'), '" + part + "', '" + parts + "')");
        PZOLogger.info("[SlowCheck] Launch part done, next step " + next + "; closing the game");
        enter(Phase.CLOSING);
    }

    private static void stop(String why) {
        if (phase == Phase.MEASURE || phase == Phase.SWITCH) {
            Segment g = segIndex < segments.size() ? segments.get(segIndex) : null;
            if (g != null && g.off() != null) {
                try {
                    g.off().run();
                } catch (Throwable ignored) {}
            }
        }
        boolean wasRunning = phase != Phase.OFF;
        phase = Phase.OFF;
        SlowCheckState.ticking = false;
        SlowCheckState.clear();
        PZOLogger.warn("[SlowCheck] Stopped: " + why);
        if (!wasRunning) return;
        String key = switch (why) {
            case "moved" -> "UI_PZO_SlowCheck_Stop_Moved";
            case "hurt" -> "UI_PZO_SlowCheck_Stop_Hurt";
            case "cancelled" -> "UI_PZO_SlowCheck_Stop_Cancelled";
            default -> "UI_PZO_SlowCheck_Stop_Other";
        };
        // The stock launch has no PZO until the game starts again
        String extra = measuringLaunch && SlowCheckState.stockLaunch() ? " .. ' ' .. getText('UI_PZO_SlowCheck_Stop_Stock')" : "";
        try {
            runLua("PZOSlowCheckText = getText('" + key + "')" + extra + "\nPZOSlowCheckTextUntil = getTimestampMs() + 10000\n"
                + DRAW_LUA + "return true\n");
        } catch (Throwable ignored) {}
    }

    private static void enter(Phase p) {
        phase = p;
        phaseStart = System.nanoTime();
        if (p == Phase.SETTLE || p == Phase.MEASURE) lastTextNs = 0;
    }

    private static void showStatus(long now) {
        if (now - lastTextNs < 1_000_000_000L) return;
        lastTextNs = now;
        boolean ahri = Boolean.parseBoolean(SlowCheckState.read().get("ahri"));
        int parts = ahri ? 3 : 2;
        int part = !measuringLaunch ? 1 : SlowCheckState.ahriOffLaunch() ? 2 : parts;
        long left = measuringLaunch
            ? Math.max(0, (phase == Phase.SETTLE ? LAUNCH_SETTLE_NS - (now - phaseStart) + MEASURE_NS
                : MEASURE_NS - measuredNs)) / 1_000_000_000L
            : Math.max(0, remainingPartOne(now)) / 1_000_000_000L;
        setText("string.format(getText('UI_PZO_SlowCheck_Running'), '" + part + "', '" + parts + "', '" + (left + 1) + "')");
    }

    private static long remainingPartOne(long now) {
        long left = 0;
        for (int i = segIndex; i < segments.size(); i++) {
            if (segments.get(i).skipped() != null) continue;
            left += i == segIndex
                ? (phase == Phase.MEASURE ? MEASURE_NS - measuredNs
                    : phase == Phase.SWITCH ? SWITCH_SETTLE_NS - (now - phaseStart) + MEASURE_NS
                    : FIRST_SETTLE_NS - (now - phaseStart) + SWITCH_SETTLE_NS + MEASURE_NS)
                : SWITCH_SETTLE_NS + MEASURE_NS;
        }
        return left;
    }

    // The text sits in a Lua global that a UI draw handler shows, so it works in the stock launch too
    private static void setText(String luaExpr) {
        try {
            runLua("PZOSlowCheckText = " + luaExpr + "\nPZOSlowCheckTextUntil = nil\n" + DRAW_LUA + "return true\n");
        } catch (Throwable t) {
            PZOLogger.warn("[SlowCheck] Status text: " + t.getMessage());
        }
    }

    private static final String DRAW_LUA =
        "if not PZOSlowCheckDraw then\n"
        + "  PZOSlowCheckDraw = function()\n"
        + "    if not PZOSlowCheckText then return end\n"
        + "    if PZOSlowCheckTextUntil and getTimestampMs() > PZOSlowCheckTextUntil then PZOSlowCheckText = nil return end\n"
        + "    local tm = getTextManager()\n"
        + "    local x = getCore():getScreenWidth() / 2\n"
        + "    local y = getCore():getScreenHeight() / 5\n"
        + "    tm:DrawStringCentre(UIFont.Large, x + 2, y + 2, PZOSlowCheckText, 0, 0, 0, 0.8)\n"
        + "    tm:DrawStringCentre(UIFont.Large, x, y, PZOSlowCheckText, 1, 0.85, 0.3, 1)\n"
        + "  end\n"
        + "  Events.OnPostUIDraw.Add(PZOSlowCheckDraw)\n"
        + "end\n";

    private static final String CONTINUE_LUA =
        "if PZOSlowCheckHandler then Events.OnFETick.Remove(PZOSlowCheckHandler) end\n"
        + "PZOSlowCheckHandler = function()\n"
        + "  local ms = MainScreen and MainScreen.instance\n"
        + "  if not ms or (ms.delay and ms.delay > 0) or not MainScreen.latestSaveWorld then return end\n"
        + "  Events.OnFETick.Remove(PZOSlowCheckHandler)\n"
        + "  PZOSlowCheckHandler = nil\n"
        + "  print('[PZO SlowCheck] continuing ' .. tostring(MainScreen.latestSaveWorld))\n"
        + "  MainScreen.continueLatestSave(MainScreen.latestSaveGameMode, MainScreen.latestSaveWorld)\n"
        + "end\n"
        + "Events.OnFETick.Add(PZOSlowCheckHandler)\n"
        + "return true\n";

    private static void unpause() throws Exception {
        runLua("if SurvivalGuide and SurvivalGuide.instance and SurvivalGuide.instance:isVisible() then SurvivalGuide.instance:setVisible(false) end\n"
            + "if isGamePaused() then setGameSpeed(1) end\nreturn true\n");
    }

    private static void pressClickToStart() throws Exception {
        Object state = GameWindow.states.current;
        if (forceDoneField == null) {
            forceDoneField = state.getClass().getDeclaredField("forceDone");
            forceDoneField.setAccessible(true);
        }
        forceDoneField.setBoolean(state, true);
    }

    private static String stateName() {
        Object s = GameWindow.states != null ? GameWindow.states.current : null;
        return s == null ? "" : s.getClass().getSimpleName();
    }

    private static Object[] runLua(String code) throws Exception {
        LuaClosure closure = LuaCompiler.loadstring(code, "PZOSlowCheck", LuaManager.env);
        LuaReturn ret = LuaManager.caller.protectedCall(LuaManager.thread, closure);
        if (!ret.isSuccess()) throw new IllegalStateException("Lua error: " + ret.getErrorString());
        Object[] out = new Object[ret.size()];
        for (int i = 0; i < out.length; i++) out[i] = ret.get(i);
        return out;
    }

    private static String glInfo() {
        String[] out = {""};
        try {
            RenderThread.invokeOnRenderContext(() -> out[0] = org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_RENDERER)
                + " | " + org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VERSION));
        } catch (Throwable t) {
            out[0] = "unknown";
        }
        return out[0] == null ? "unknown" : out[0];
    }

    private static int activeModCount() {
        try {
            return zombie.ZomboidFileSystem.instance.getModIDs().size();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static float parseFloat(String v, float fallback) {
        try {
            return v == null ? fallback : Float.parseFloat(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static void writeReport(Map<String, String> s) {
        String text = SlowCheckReport.build(s);
        try (PrintWriter w = new PrintWriter(new FileWriter(SlowCheckState.reportFile()))) {
            w.print(text);
        } catch (Throwable t) {
            PZOLogger.warn("[SlowCheck] Could not write the report: " + t);
        }
        PZOLogger.info("[SlowCheck] Report:\n" + text);
    }
}
