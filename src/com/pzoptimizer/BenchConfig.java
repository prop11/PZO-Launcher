package com.pzoptimizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.HashMap;
import java.util.Map;

/**
 * Reads the benchmark config (Zomboid/Lua/pzo-bench.txt) without touching BenchmarkHarness. Loading BenchmarkHarness
 * pulls IsoGameCharacter, IsoZombie, IsoPlayer, IsoGridSquare and others in through the verifier; asked from premain
 * that loaded them before the transformer existed, so field-adding patches fell back or stayed out (since 2026-10-22),
 * and asked from inside a transform it loads them past every transformer. No game types here.
 */
public final class BenchConfig {

    static final String CONFIG_FILE = "pzo-bench.txt";

    private BenchConfig() {}

    public static boolean isConfigured() {
        String out = read().get("out");
        return out != null && !out.isEmpty();
    }

    public static boolean isStockBaselineRequested() {
        String v = read().get("stock");
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
    }

    /** key=1 or key=true in the config. */
    public static boolean flag(String key) {
        String v = read().get(key);
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
    }

    static Map<String, String> read() {
        Map<String, String> cfg = new HashMap<>();
        File f = new File(ZomboidDir.sub("Lua"), CONFIG_FILE);
        if (!f.isFile()) return cfg;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0) cfg.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Throwable t) {
            PZOLogger.warn("[BenchConfig] Could not read " + f + ": " + t);
        }
        return cfg;
    }
}
