package com.pzoptimizer;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The game's crashes as Windows recorded them (Application log, "Application Error" event 1000), and what the graphics
 * drivers logged ({@link DriverEvents}).
 *
 * Some native crashes never reach the JVM's crash handler: a fast fail (0xc0000409), heap corruption or a crash on a
 * driver thread end the process with no hs_err log and nothing in console.txt. Windows still logs which module it died
 * in, so that record goes into the diagnosis and the report. Read through wevtutil's XML so the field names don't
 * depend on the Windows language. Only the crash fields are kept (no computer name or user SID).
 */
final class WindowsCrashEvents {

    static final String CRASH = "Windows crash record ";

    private static final int MAX_EVENTS = 20;
    private static final int MAX_DRIVER_EVENTS = 200;
    private static final long TIMEOUT_SEC = 5;

    private static final Pattern EVENT = Pattern.compile("<Event[\\s>].*?</Event>", Pattern.DOTALL);
    private static final Pattern TIME = Pattern.compile("<TimeCreated SystemTime=['\"]([^'\"]+)['\"]");
    private static final Pattern DATA = Pattern.compile("<Data Name=['\"](\\w+)['\"]\\s*(?:/>|>(.*?)</Data>)", Pattern.DOTALL);
    private static final Pattern PLAIN_DATA = Pattern.compile("<Data\\s*(?:/>|>(.*?)</Data>)", Pattern.DOTALL);
    private static final String[] PLAIN_FIELDS = {"AppName", "AppVersion", "AppTimeStamp", "ModuleName", "ModuleVersion", "ModuleTimeStamp",
        "ExceptionCode", "FaultingOffset", "ProcessId", "ProcessCreationTime", "AppPath", "ModulePath"};
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private WindowsCrashEvents() {}

    /**
     * One line per crash of the game since {@code sinceMs}, newest first, empty off Windows or when the log can't be
     * read. {@code pid} (may be empty) narrows it to that process.
     */
    static List<String> since(long sinceMs, String pid) {
        List<String> out = new ArrayList<>();
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return out;
        long age = Math.max(60_000L, System.currentTimeMillis() - sinceMs + 60_000L);
        Set<String> exes = gameExeNames();
        String xml = query(age, exes);
        long wantPid = parsePid(pid);
        out.addAll(crashes(xml == null ? "" : xml, wantPid, exes));
        for (String[] q : DriverEvents.queries(age)) {
            String found = wevtutil(q[0], q[1], MAX_DRIVER_EVENTS);
            if (found != null) out.addAll(DriverEvents.lines(found, sinceMs, wantPid, exes));
        }
        return out;
    }

    static List<String> crashes(String xml, long wantPid, Set<String> exes) {
        List<String> out = new ArrayList<>();
        Matcher ev = EVENT.matcher(xml);
        while (ev.find()) {
            Map<String, String> d = fields(ev.group());
            String app = d.getOrDefault("AppName", "");
            if (exes.stream().noneMatch(app::equalsIgnoreCase)) continue;
            if (wantPid >= 0 && parsePid(d.get("ProcessId")) != wantPid) continue;
            out.add(line(d));
        }
        return out;
    }

    // The exe filter goes in the query so another program's crashes can't use up MAX_EVENTS. Without the field name:
    // Windows 10 writes the same values with no names.
    private static String query(long ageMs, Set<String> exes) {
        StringBuilder apps = new StringBuilder();
        for (String e : exes) {
            if (e.indexOf('\'') >= 0) continue;
            apps.append(apps.length() == 0 ? "" : " or ").append("Data='").append(e).append('\'');
        }
        return wevtutil("Application",
            "*[System[Provider[@Name='Application Error'] and (EventID=1000) and TimeCreated[timediff(@SystemTime) <= " + ageMs + "]]]"
                + (apps.length() == 0 ? "" : " and *[EventData[" + apps + "]]"), MAX_EVENTS);
    }

    private static String wevtutil(String log, String query, int max) {
        File tmp = null;
        try {
            tmp = File.createTempFile("pzo_wer", ".xml");
            Process p = new ProcessBuilder("wevtutil", "qe", log, "/q:" + query, "/f:xml", "/rd:true", "/c:" + max)
                .redirectErrorStream(true).redirectOutput(tmp).start();
            if (!p.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                PZOLogger.warn("[WindowsCrashEvents] wevtutil took longer than " + TIMEOUT_SEC + " s, left out");
                return null;
            }
            String text = new String(Files.readAllBytes(tmp.toPath()), Charset.defaultCharset());
            return p.exitValue() == 0 ? text : null;
        } catch (Throwable t) {
            PZOLogger.warn("[WindowsCrashEvents] could not read the Windows crash records: " + t);
            return null;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static Map<String, String> fields(String event) {
        Map<String, String> d = new HashMap<>();
        Matcher t = TIME.matcher(event);
        if (t.find()) d.put("_time", t.group(1));
        Matcher m = DATA.matcher(event);
        while (m.find()) d.put(m.group(1), unescape(m.group(2) == null ? "" : m.group(2).trim()));
        if (d.containsKey("AppName")) return d;
        m = PLAIN_DATA.matcher(event);
        for (int i = 0; i < PLAIN_FIELDS.length && m.find(); i++) d.put(PLAIN_FIELDS[i], unescape(m.group(1) == null ? "" : m.group(1).trim()));
        // Hex without the 0x there
        String pid = d.getOrDefault("ProcessId", "");
        if (!pid.isEmpty() && !pid.startsWith("0x")) d.put("ProcessId", "0x" + pid);
        return d;
    }

    // Matched by diagnose_rules.json: "crashed in <module>" and "exception 0x<code>"
    static String line(Map<String, String> d) {
        String code = d.getOrDefault("ExceptionCode", "").toLowerCase(Locale.ROOT).replaceFirst("^0x", "");
        String name = exceptionName(code);
        String modVer = d.getOrDefault("ModuleVersion", "");
        StringBuilder b = new StringBuilder(CRASH);
        b.append(shownTime(d.get("_time"))).append(": ")
            .append(d.getOrDefault("AppName", "?")).append(" (pid ").append(parsePid(d.get("ProcessId"))).append(')')
            .append(" crashed in ").append(d.getOrDefault("ModuleName", "?"))
            .append(modVer.isEmpty() ? "" : " " + modVer)
            .append(", exception 0x").append(code.isEmpty() ? "?" : code)
            .append(name.isEmpty() ? "" : " (" + name + ")");
        String off = d.getOrDefault("FaultingOffset", "");
        if (!off.isEmpty()) b.append(", offset 0x").append(off.replaceFirst("^0+(?=.)", ""));
        String path = d.getOrDefault("ModulePath", "");
        if (!path.isEmpty()) b.append(", module ").append(path);
        return b.toString();
    }

    private static String exceptionName(String code) {
        return switch (code) {
            case "c0000005" -> "access violation";
            case "c0000409" -> "fast fail / stack buffer overrun";
            case "c0000374" -> "heap corruption";
            case "c00000fd" -> "stack overflow";
            case "c000001d" -> "illegal instruction";
            case "c0000417" -> "invalid C runtime parameter";
            case "e06d7363" -> "uncaught C++ exception";
            case "40000015" -> "abort";
            case "80000003" -> "breakpoint";
            default -> "";
        };
    }

    private static String shownTime(String systemTime) {
        try {
            return SHOWN.format(Instant.parse(systemTime));
        } catch (Throwable t) {
            return systemTime == null ? "?" : systemTime;
        }
    }

    // As Windows writes them: the event query compares case-sensitively
    private static Set<String> gameExeNames() {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(List.of("ProjectZomboid64.exe", "java.exe", "javaw.exe"));
        try {
            ProcessHandle.current().info().command().ifPresent(c -> s.add(new File(c).getName()));
        } catch (Throwable ignored) {}
        return s;
    }

    // Events give "0x2558", pzo_session.txt plain decimal; -1 = unknown
    static long parsePid(String pid) {
        if (pid == null) return -1;
        String p = pid.trim();
        try {
            return p.startsWith("0x") || p.startsWith("0X") ? Long.parseLong(p.substring(2), 16) : Long.parseLong(p);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }
}
