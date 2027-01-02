package com.pzoptimizer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Locale;

/**
 * Optional diagnostic for render-thread freezes, launched with -pzo_freeze_diag (or -Dpzo.freezeDiag=true).
 *
 * The reported symptom (issue #120) is: with the PZO F10 overlay open and Project Viewpoint enabled, pressing O to
 * switch to first-person stops the frame counter from advancing. The last logged render state was a
 * zombie.savefile.SavefileThumbnail$CopyTextureDrawer texture copy, then the game saved and exited.
 *
 * This class does not change any rendering. It only watches how often the render thread returns from
 * AhriFrameGeneration.afterRealFrame and, when it goes quiet for more than FREEZE_AFTER_MS, prints a one-shot
 * snapshot of:
 *   - how long it has been since the last real frame
 *   - the game thread's stack (where it is parked)
 *   - the render thread's stack (where it is parked)
 *   - the last stage the render thread reported (see AhriFrameGeneration stage markers)
 *
 * The snapshot is rate-limited: one line every QUIET_REPEAT_MS so a hard lock does not flood the log.
 */
final class AhriFreezeDiagnostics {

    private static final String FLAG = "-pzo_freeze_diag";
    private static final long FREEZE_AFTER_MS = 5_000L;
    private static final long QUIET_REPEAT_MS = 15_000L;

    private static volatile boolean requested = Boolean.getBoolean("pzo.freezeDiag")
        || Arrays.asList(System.getProperty("sun.java.command", "").split("\\s+")).contains(FLAG);

    private static volatile long lastRealFrameNs;
    private static volatile long lastLogNs;
    private static volatile boolean alarmRaised;

    /** Stage markers written by AhriFrameGeneration so we know which step the render thread died in. */
    private static volatile String stage = "idle";

    private AhriFreezeDiagnostics() {}

    static void readLaunchArgs(String[] args) {
        if (Arrays.asList(args).contains(FLAG)) requested = true;
    }

    static boolean requested() {
        return requested;
    }

    /** Render thread: called the moment afterRealFrame begins. */
    static void onRealFrameStart() {
        if (!requested) return;
        lastRealFrameNs = System.nanoTime();
        alarmRaised = false;
    }

    /** Render thread: mark which step afterRealFrame is currently in. */
    static void stage(String label) {
        if (!requested) return;
        stage = label;
    }

    /**
     * Render thread: called by a watchdog while it waits. If the real frame has been stuck for too long,
     * print a one-shot snapshot. Called from the wait loop in AhriFrameGeneration.await so it runs on the
     * render thread itself.
     */
    static void watch() {
        if (!requested || lastRealFrameNs == 0) return;
        long quietMs = (System.nanoTime() - lastRealFrameNs) / 1_000_000L;
        if (quietMs < FREEZE_AFTER_MS) return;
        if (alarmRaised && System.nanoTime() - lastLogNs < QUIET_REPEAT_MS * 1_000_000L) return;
        lastLogNs = System.nanoTime();
        alarmRaised = true;
        dump(quietMs);
    }

    private static void dump(long quietMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("[AhriFreezeDiag] render thread quiet for ").append(quietMs).append(" ms")
          .append(", stage=").append(stage);
        PZOLogger.warn(sb.toString());

        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        long[] ids = bean.getAllThreadIds();
        String gameName = null, renderName = null;
        for (long id : ids) {
            Thread t = findThread(id);
            if (t == null) continue;
            String n = t.getName();
            if (gameName == null && n.toLowerCase(Locale.ROOT).contains("game")) gameName = n;
            if (renderName == null && n.toLowerCase(Locale.ROOT).contains("render")) renderName = n;
        }
        dumpStack(bean, gameName, "game thread");
        dumpStack(bean, renderName, "render thread");
    }

    private static void dumpStack(ThreadMXBean bean, String name, String label) {
        if (name == null) {
            PZOLogger.warn("[AhriFreezeDiag] " + label + " not found by name");
            return;
        }
        Thread t = findThreadByName(name);
        if (t == null) return;
        StackTraceElement[] stack = t.getStackTrace();
        PZOLogger.warn("[AhriFreezeDiag] " + label + " (" + name + ") state=" + t.getState());
        int n = Math.min(stack.length, 12);
        for (int i = 0; i < n; i++) {
            PZOLogger.warn("[AhriFreezeDiag]   at " + stack[i]);
        }
    }

    private static Thread findThread(long id) {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getId() == id) return t;
        }
        return null;
    }

    private static Thread findThreadByName(String name) {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (name.equals(t.getName())) return t;
        }
        return null;
    }
}
