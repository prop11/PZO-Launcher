package com.pzoptimizer;

/** A few JVM system properties set before the game starts, per OS. Thread priorities and pinning are left to Windows. */
public class StartupProperties {
    public static void apply() {
        try {
            String os = System.getProperty("os.name", "").toLowerCase();

            if (os.contains("win")) {
                applyWindowsQoS();
            } else if (os.contains("mac")) {
                applyMacQoS();
            } else {
                applyLinuxQoS();
            }
        } catch (Throwable t) {
            PZOLogger.warn("StartupProperties notice: " + t.getMessage());
        }
    }

    private static void applyWindowsQoS() {
        try {
            System.setProperty("sun.awt.keepWorkingSetOnMinimize", "true");
            System.setProperty("sun.awt.erasebackgroundonresize", "false");

            System.setProperty("java.util.concurrent.ForkJoinPool.common.threadFactory", "com.pzoptimizer.ThreadPoolTuner$NamedThreadFactory");

            System.setProperty("sun.java2d.opengl", "true");
            System.setProperty("sun.java2d.d3d", "false");

            PZOLogger.info("Startup properties set (Windows)");
        } catch (Throwable ignored) {}
    }

    private static void applyMacQoS() {
        try {
            System.setProperty("apple.awt.brushMetalLook", "false");
            System.setProperty("apple.awt.showGrowBox", "false");
            System.setProperty("apple.laf.useScreenMenuBar", "true");
            PZOLogger.info("Startup properties set (macOS)");
        } catch (Throwable ignored) {}
    }

    private static void applyLinuxQoS() {
        try {
            System.setProperty("sun.net.useExclusiveBind", "true");
            System.setProperty("java.net.preferIPv4Stack", "true");
            PZOLogger.info("Startup properties set (Linux)");
        } catch (Throwable ignored) {}
    }
}
