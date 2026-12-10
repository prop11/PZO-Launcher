package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The Java version the game's launcher starts, for launch options only some runtimes know. An option a runtime doesn't
 * know stops the game starting, so nothing is assumed: it is read from jre64/release in the game folder, the runtime
 * ProjectZomboid64.json is used with. Installs that bring their own Java fall back to the JVM this code runs in.
 */
final class JvmRuntime {

    /** Object headers of 8 bytes instead of 12. A supported option from Java 25 (JEP 519), experimental in 24. */
    static final String COMPACT_HEADERS = "-XX:+UseCompactObjectHeaders";

    private JvmRuntime() {}

    static int featureVersion(File gameDir) {
        if (gameDir != null) {
            for (String dir : new String[] {"jre64", "jre"}) {
                int v = fromReleaseFile(new File(new File(gameDir, dir), "release"));
                if (v > 0) return v;
            }
        }
        return Runtime.version().feature();
    }

    // JAVA_VERSION="25.0.5" -> 25, "1.8.0_402" -> 8, -1 if unreadable
    static int fromReleaseFile(File release) {
        if (!release.isFile()) return -1;
        try {
            for (String line : Files.readAllLines(release.toPath(), StandardCharsets.UTF_8)) {
                if (!line.startsWith("JAVA_VERSION=")) continue;
                String[] parts = line.substring("JAVA_VERSION=".length()).replace("\"", "").trim().split("[._+-]");
                int major = Integer.parseInt(parts[0]);
                if (major == 1 && parts.length > 1) major = Integer.parseInt(parts[1]);
                return major;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    /** The saved choice, not this launch's: the launch file is written for the next one. */
    static boolean wantCompactHeaders(File gameDir) {
        return PZOConfig.launchOptimization(LaunchOptimization.COMPACT_HEADERS) && featureVersion(gameDir) >= 25;
    }
}
