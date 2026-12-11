package com.pzoptimizer;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;

/** Writes PZO status, diagnostics and crash traces to ~/Zomboid/Lua/pzo_engine.log and System.out. */
public class PZOLogger {
    private static final SimpleDateFormat DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
    private static File logFile = null;
    private static PrintWriter logWriter = null;
    private static final Object LOCK = new Object();
    public static final String PREVIOUS_LOG_NAME = "pzo_engine.prev.log";
    public static final String COOP_LOG_NAME = "pzo_coop_server.log";

    static {
        try {
            File luaDir = ZomboidDir.sub("Lua");
            if (!luaDir.exists()) {
                luaDir.mkdirs();
            }
            // A hosted game's server is a second process; on pzo_engine.log it would rotate away and wipe the client's log
            boolean coopServer = Boolean.getBoolean("pzo.coopServer");
            logFile = new File(luaDir, coopServer ? COOP_LOG_NAME : "pzo_engine.log");
            String previous = coopServer ? "pzo_coop_server.prev.log" : PREVIOUS_LOG_NAME;
            // Keep the last session's log: after a crash it is the one that matters, and this launch overwrites it
            try {
                if (logFile.isFile() && logFile.length() > 0) {
                    java.nio.file.Files.move(logFile.toPath(), new File(luaDir, previous).toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable ignored) {}
            logWriter = new PrintWriter(new FileWriter(logFile, false), true); // auto-flush
        } catch (Exception e) {
            System.err.println("[PZO-LOGGER-ERR] Failed to initialize log file: " + e.getMessage());
        }

        // Uncaught exception handler so crashes get logged
        try {
            Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                error("CRITICAL UNCAUGHT EXCEPTION in thread [" + thread.getName() + "]", throwable);
                if (defaultHandler != null) {
                    defaultHandler.uncaughtException(thread, throwable);
                }
            });
        } catch (Throwable ignored) {}
    }

    public static void info(String message) {
        log("INFO", message, null);
    }

    public static void success(String message) {
        log("SUCCESS", message, null);
    }

    public static void warn(String message) {
        log("WARN", message, null);
    }

    public static void error(String message) {
        log("ERROR", message, null);
    }

    public static void error(String message, Throwable t) {
        log("ERROR", message, t);
    }

    private static void log(String level, String message, Throwable t) {
        String timestamp = DATE_FORMAT.format(new Date());
        String formatted = String.format("[%s] [%s] %s", timestamp, level, message);

        System.out.println(formatted);

        synchronized (LOCK) {
            if (logWriter != null) {
                try {
                    logWriter.println(formatted);
                    if (t != null) {
                        StringWriter sw = new StringWriter();
                        t.printStackTrace(new PrintWriter(sw));
                        logWriter.println(sw.toString());
                    }
                    logWriter.flush();
                } catch (Exception ignored) {}
            }
        }
    }

    public static String getLogFilePath() {
        return logFile != null ? logFile.getAbsolutePath() : "Unknown";
    }
}
