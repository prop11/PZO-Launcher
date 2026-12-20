package com.pzoptimizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where the slowdown check is between launches, in Zomboid/Lua/pzo_slowcheck.txt (key=value lines). Read from premain
 * to decide what this launch is, so no game types here (same reason as BenchConfig).
 *
 * step=noahri  this launch runs PZO with the Ahri card off
 * step=stock   this launch runs with no PZO patches at all
 * step=report  normal launch; the main menu shows the report and the file goes
 *
 * Every launch step counts its tries. A check that never gets to finish a step (crash, the player quits in the menu)
 * is dropped on the third launch, so the game can't get stuck in stock mode.
 */
final class SlowCheckState {
    static final String FILE = "pzo_slowcheck.txt";
    static final String REPORT_FILE = "pzo_slowcheck_report.txt";
    private static final int MAX_TRIES = 2;

    private static volatile Map<String, String> launch;
    // True while SlowCheck has work, so the main loop only calls into it then
    static volatile boolean ticking;

    private SlowCheckState() {}

    static File file() {
        return new File(ZomboidDir.sub("Lua"), FILE);
    }

    static File reportFile() {
        return new File(ZomboidDir.sub("Lua"), REPORT_FILE);
    }

    /** This launch's state, read once, with the try counted. Empty when no check is running. */
    static synchronized Map<String, String> atLaunch() {
        if (launch != null) return launch;
        Map<String, String> s = read();
        String step = s.get("step");
        if ("noahri".equals(step) || "stock".equals(step)) {
            int tries = parseInt(s.get("tries"), 0) + 1;
            if (tries > MAX_TRIES) {
                PZOLogger.warn("[SlowCheck] Step " + step + " never finished in " + MAX_TRIES + " launches, dropping the check");
                file().delete();
                s = new LinkedHashMap<>();
            } else {
                s.put("tries", Integer.toString(tries));
                write(s);
            }
        }
        launch = s;
        String now = s.get("step");
        ticking = "noahri".equals(now) || "stock".equals(now);
        return s;
    }

    static String launchStep() {
        String step = atLaunch().get("step");
        return step == null ? "" : step;
    }

    static boolean stockLaunch() {
        return "stock".equals(launchStep());
    }

    static boolean ahriOffLaunch() {
        return "noahri".equals(launchStep());
    }

    /** A launch that has measuring to do (continues the save on its own). */
    static boolean measuringLaunch() {
        return stockLaunch() || ahriOffLaunch();
    }

    static Map<String, String> read() {
        Map<String, String> cfg = new LinkedHashMap<>();
        File f = file();
        if (!f.isFile()) return cfg;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0) cfg.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Throwable t) {
            PZOLogger.warn("[SlowCheck] Could not read " + f + ": " + t);
        }
        return cfg;
    }

    static boolean write(Map<String, String> cfg) {
        File f = file();
        try {
            f.getParentFile().mkdirs();
            try (PrintWriter w = new PrintWriter(new FileWriter(f))) {
                for (Map.Entry<String, String> e : cfg.entrySet()) {
                    w.println(e.getKey() + "=" + e.getValue().replace('\n', ' '));
                }
            }
            return true;
        } catch (Throwable t) {
            PZOLogger.warn("[SlowCheck] Could not write " + f + ": " + t);
            return false;
        }
    }

    static void clear() {
        file().delete();
    }

    static int parseInt(String v, int fallback) {
        try {
            return v == null ? fallback : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
