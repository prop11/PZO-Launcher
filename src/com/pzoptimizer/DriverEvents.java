package com.pzoptimizer;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the graphics drivers wrote to the Windows event logs. NVIDIA's OpenGL driver can end the game itself and only
 * leave a record under its own name, which "Application Error" never shows.
 *
 * The source names aren't documented and change per PC (AMD's here is amduw23g-206915-0f6fb46c), so they are matched by
 * how they start.
 */
final class DriverEvents {

    static final String CRASH = "NVIDIA OpenGL driver error ";
    static final String RESET = "Graphics driver reset ";
    static final String OTHER = "Graphics driver event ";
    static final String MEMORY = "Graphics memory warning ";

    private static final Pattern EVENT = Pattern.compile("<Event[\\s>].*?</Event>", Pattern.DOTALL);
    private static final Pattern PROVIDER = Pattern.compile("<Provider Name=['\"]([^'\"]*)['\"]");
    private static final Pattern ID = Pattern.compile("<EventID[^>]*>(\\d+)</EventID>");
    private static final Pattern LEVEL = Pattern.compile("<Level>(\\d+)</Level>");
    private static final Pattern TIME = Pattern.compile("<TimeCreated SystemTime=['\"]([^'\"]+)['\"]");
    private static final Pattern DATA = Pattern.compile("<Data(?:\\s+Name=['\"]([^'\"]*)['\"])?\\s*>(.*?)</Data>", Pattern.DOTALL);
    private static final Pattern VENDOR = Pattern.compile(
        "(nvidia|nvlddm|amdkmd|amdwddm|amduw|amd crash defender|atikmd|atierecord|igfx|igdkmd|intel.*graphics).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern PID = Pattern.compile("\\bpid\\s*[=:]\\s*(0x[0-9a-f]+|\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUMP_DAY = Pattern.compile("-(20\\d{6})-\\d{4}[^\\\\]*\\.dmp", Pattern.CASE_INSENSITIVE);
    // Folders can hold the Windows user name
    private static final Pattern FOLDERS = Pattern.compile("(?:\\\\\\\\\\?\\\\)?[A-Za-z]:\\\\(?:[^\\\\\\r\\n\"<>|]*\\\\)*");
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private DriverEvents() {}

    /** wevtutil queries, log name first. Errors and warnings only, plus Windows' own GPU reset records. */
    static String[][] queries(long ageMs) {
        String recent = "TimeCreated[timediff(@SystemTime) <= " + ageMs + "]";
        return new String[][] {
            {"Application", "*[System[(Level=1 or Level=2 or Level=3) and " + recent + "]]"},
            {"Application", "*[System[Provider[@Name='Windows Error Reporting'] and (EventID=1001) and " + recent
                + "]] and *[EventData[Data[@Name='EventName']='LiveKernelEvent']]"},
            {"System", "*[System[(Level=1 or Level=2 or Level=3) and " + recent + "]]"},
            {"System", "*[System[Provider[@Name='Display'] and (EventID=4101) and " + recent + "]]"},
        };
    }

    /** One line per graphics driver record. {@code wantPid} below zero takes any run of the game. */
    static List<String> lines(String xml, long sinceMs, long wantPid, Set<String> exes) {
        Set<String> out = new LinkedHashSet<>();
        Matcher ev = EVENT.matcher(xml);
        while (ev.find()) {
            String event = ev.group();
            String provider = first(PROVIDER, event);
            String id = first(ID, event);
            Map<String, String> named = new HashMap<>();
            StringBuilder text = new StringBuilder();
            Matcher d = DATA.matcher(event);
            while (d.find()) {
                String value = WindowsCrashEvents.unescape(d.group(2)).trim();
                if (d.group(1) != null) named.put(d.group(1), value);
                if (!value.isEmpty()) text.append(text.length() == 0 ? "" : " ").append(value);
            }
            String line = null;
            if (provider.equals("Windows Error Reporting")) {
                line = reset(named, sinceMs);
            } else if (provider.equals("Display")) {
                if (id.equals("4101")) line = RESET + time(event) + ": " + clean(text.toString()) + " stopped responding and was restarted";
            } else if (VENDOR.matcher(provider).matches()) {
                line = vendor(provider, id, first(LEVEL, event), time(event), text.toString(), wantPid, exes);
            }
            if (line != null) out.add(line);
        }
        return new ArrayList<>(out);
    }

    private static String vendor(String provider, String id, String level, String time, String text, long wantPid, Set<String> exes) {
        String shown = provider + " event " + id + ": " + clean(text);
        Matcher pid = PID.matcher(text);
        if (!pid.find()) return OTHER + time + ": " + shown;
        String lower = text.toLowerCase(Locale.ROOT);
        boolean ours = wantPid >= 0 ? WindowsCrashEvents.parsePid(pid.group(1)) == wantPid
            : exes.stream().anyMatch(e -> lower.contains(e.toLowerCase(Locale.ROOT)));
        if (!ours) return null;
        // "The Nvidia Quadro driver detected high GPU memory usage": a warning, the game often keeps running
        if (lower.contains("gpu memory usage")) return MEMORY + time + ": " + shown;
        return (provider.toLowerCase(Locale.ROOT).startsWith("nvidia") && !level.equals("3") ? CRASH : OTHER) + time + ": " + shown;
    }

    // Windows logs the same reset again days later when it retries the upload, so the dump's own date decides
    private static String reset(Map<String, String> d, long sinceMs) {
        String code = d.getOrDefault("P1", "").toLowerCase(Locale.ROOT);
        if (!code.equals("141") && !code.equals("117")) return null;
        Matcher dump = DUMP_DAY.matcher(d.getOrDefault("AttachedFiles", ""));
        if (!dump.find()) return null;
        String name = dump.group(1);
        LocalDate day;
        try {
            day = LocalDate.parse(name, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (java.time.DateTimeException e) {
            return null;
        }
        if (day.isBefore(Instant.ofEpochMilli(sinceMs).atZone(ZoneId.systemDefault()).toLocalDate())) return null;
        return RESET + day + ": Windows code " + code + ", " + dump.group().substring(1);
    }

    private static String first(Pattern p, String event) {
        Matcher m = p.matcher(event);
        return m.find() ? WindowsCrashEvents.unescape(m.group(1)) : "";
    }

    private static String time(String event) {
        String t = first(TIME, event);
        try {
            return SHOWN.format(Instant.parse(t));
        } catch (java.time.DateTimeException e) {
            return t.isEmpty() ? "?" : t;
        }
    }

    private static String clean(String text) {
        String s = FOLDERS.matcher(text).replaceAll("").replaceAll("\\s+", " ").trim();
        return s.length() > 400 ? s.substring(0, 400) + "..." : s;
    }
}
