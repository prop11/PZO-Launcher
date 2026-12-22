package com.pzoptimizer;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The profiler's export files: the rows LiveProfiler and LuaCost send to the Lua window, written out with names. The
 * .txt is for people (a forum post, a mod author), the .json for tools. Row tags and their columns are listed once in
 * COLUMNS, so a new row only needs an entry there.
 */
final class ProfilerExport {
    private ProfilerExport() {}

    private static final Map<String, String[]> COLUMNS = new HashMap<>();
    private static final Map<String, String[]> REC_COLUMNS = new HashMap<>();
    private static final Map<String, String> TITLES = new HashMap<>();

    private static void row(String tag, String title, String... cols) {
        COLUMNS.put(tag, cols);
        TITLES.put(tag, title);
    }

    private static void recRow(String tag, String... cols) {
        REC_COLUMNS.put(tag, cols);
    }

    static {
        row("S", "Frames, last 10 s", "fps", "low1_fps", "p99_ms", "worst_ms", "frames_over_33ms", "frames");
        row("B", "Average frame, last 2 s (ms)", "update", "chunks", "lua", "render", "other", "gc", "present", "lua_in_chunks",
            "render_submit", "render_wait");
        row("O", "Overview", "lua_ms_per_frame", "profiler_cost_ms", "window_cost_ms", "top_mod", "top_mod_ms", "paused", "allocs",
            "errors", "spikes", "untimed_calls");
        row("W", "Frame time per second, last minute", "seconds_ago", "avg_ms", "max_ms");
        row("Y", "Lua cost per second by mod", "seconds_ago", "other_ms", "mod_and_ms...");
        row("TG", "Frame limit", "lock_fps", "refresh_hz");
        row("M", "Mods", "mod", "ms_per_frame", "total_ms", "calls", "max_ms", "kb_per_frame", "handlers", "share_pct");
        row("H", "Scripts", "mod", "event_or_caller", "kind", "script", "ms_per_frame", "total_ms", "calls", "avg_ms", "max_ms",
            "kb_per_frame", "kb_total");
        row("E", "Events and callers", "label", "kind", "ms_per_frame", "total_ms", "calls", "max_ms", "handlers");
        row("P", "Spikes", "seconds_ago", "mod", "event_or_caller", "script", "total_ms", "self_ms");
        row("X", "Lua errors", "count", "mod", "where", "first_s_ago", "last_s_ago", "while_loading", "message", "text");
        row("A", "Loading", "phase", "seconds", "handler_ms", "file_ms", "done", "enabled");
        row("LM", "Loading by mod", "mod", "file_ms", "handler_ms", "calls", "max_ms", "files");
        row("LH", "Loading, slowest scripts", "mod", "event_or_caller", "kind", "script", "ms", "calls", "max_ms");
        row("NP", "Commands received by player", "player", "count", "handler_ms", "max_ms");
        row("NM", "Commands handled by mod", "mod", "count", "handler_ms", "max_ms");
        row("N", "Network commands", "direction", "module", "command", "count", "handler_ms", "max_ms");
        row("G", "Garbage by mod", "mod", "kb_per_frame", "kb_total", "handlers", "calls");
        row("GS", "Lua globals scan", "running", "globals_done", "globals", "tables", "entries", "kb", "seconds", "capped", "error");
        row("GT", "Lua globals", "name", "kb", "tables", "entries", "functions", "userdata", "owner");
        row("SY", "Memory now", "heap_mb", "heap_max_mb", "floor_mb", "floor_first_5min_mb", "gcs_60s", "gcs_10s", "gcs_total",
            "freed_mb_per_gc", "alloc_mb_s", "zombies", "objects", "vehicles", "minutes");
        row("S1", "Memory per second", "heap_mb", "alloc_mb", "gcs", "gc_ms", "zombies", "fps");
        row("S10", "Memory per 10 s, last hour", "heap_min_mb", "heap_max_mb", "heap_avg_mb", "alloc_mb_s", "gcs");
        row("GF", "Frames with a GC", "frames", "avg_ms", "worst_ms", "other_frames_avg_ms");
        row("JS", "Stack samples", "lua_samples", "java_samples", "in_lua_pct", "torn", "source", "in_update_pct", "in_render_pct");
        row("LP", "Lua samples by mod", "mod", "self_pct", "incl_pct");
        row("LF", "Lua functions by self time", "self_pct", "incl_pct", "mod", "function", "id");
        row("J", "Game thread Java samples", "view", "pct", "method");
        row("CO", "Profiler cost", "measuring_ms_per_frame", "window_ms_per_frame", "frames_10s");
        row("Q", "Recording extras", "lua_errors", "allocs");
        row("VP", "Vehicle physics by activity", "activity", "updates", "substeps", "total_ms", "avg_ms", "max_ms");
        row("BB", "Stutter recorder", "on", "auto_ms", "seconds_held");
        row("K", "Stutter captures", "id", "manual", "seconds_ago", "frames", "worst_ms", "top_mod", "top_script", "top_ms", "gc_ms",
            "chunks_ms", "biggest_part", "biggest_part_ms", "stall_thread", "stall_state", "stall_share_pct", "stall_owner", "stall_where");
        row("FD", "Stutter worst frame", "frame", "ms", "update", "chunks", "lua", "render", "other", "gc", "calls", "lua_ms",
            "capture_id", "manual");
        row("ST", "Stall thread verdict", "thread", "state", "share_pct", "samples", "owner", "where");
        row("SF", "Stall stack frame", "thread", "frame");
        row("CT", "Stutter frame top Lua", "mod", "event_or_caller", "kind", "script", "own_ms", "calls", "max_ms");
        row("CL", "Stutter frame timeline", "start_us", "len_us", "depth", "mod", "event_or_caller", "script");
        row("FR", "Stutter frame strip", "frame", "ms");
        row("PD", "Added to an event more than once", "event", "mod", "script", "times", "same_closure");
        row("PG", "Event handlers that keep growing", "event", "at_start", "now", "minutes", "top_mod", "top_mod_added");
        row("PS", "Event storms", "event", "most_in_one_frame", "seconds_ago", "frames_over");
        row("PE", "Time in calls that failed", "mod", "event_or_caller", "script", "failed_calls", "failed_ms", "calls");
        row("PH", "Session history", "sessions");
        row("PU", "Slower after an update", "mod", "ms_before", "ms_now", "times_slower", "updated", "sessions_since", "sessions_before");
        row("PN", "Lua table scans", "scans", "minutes_since");
        row("PT", "Lua tables that keep growing", "global", "owner", "kb_before", "kb_now", "entries_before", "entries_now", "minutes");
        row("OS", "Override scan", "scanned", "seconds_ago", "ms", "tables", "functions", "chains", "error");
        row("OV", "Override chains", "id", "function", "layers", "mods", "outer_ms_per_frame");
        row("OL", "Override layers", "chain", "layer", "mod", "script", "incl_pct", "own_pct");
        row("HC", "Throttled scripts", "key", "every_nth_frame", "mute_seconds_left", "skipped", "ran");

        // Recording report uses distinct layouts for S, C, K, T, F, M and H
        recRow("S", "fps", "low1_fps", "p99_ms", "worst_ms", "frames_over_33ms", "frames", "seconds", "gc_total_ms", "gc_max_ms");
        recRow("C", "zombies_avg", "zombies_max", "animals_avg", "animals_max", "driving_pct", "raining_pct", "heap_peak_pct", "heap_max_mb");
        recRow("K", "cap_fps", "steady_fps", "median_fps", "hitches", "hitch_seconds", "refresh_hz", "game_limit", "result");
        recRow("F", "at_s", "ms", "update", "chunks", "lua", "render", "other", "gc", "saving", "top_lua_ms", "top_lua", "lua_in_chunks");
        recRow("M", "mod", "ms_per_frame", "slow1_pct", "calls", "top_handler", "kb_per_frame");
        recRow("H", "mod", "event_or_caller", "script", "ms_per_frame", "slow1_pct", "calls", "kind", "max_ms", "kb_per_frame");
    }

    // Sections that are mostly long histories: kept in the JSON, left out of the .txt
    private static boolean txtSkips(String tag) {
        return "S1".equals(tag) || "S10".equals(tag) || "Y".equals(tag) || "W".equals(tag) || "D".equals(tag);
    }

    /** Lines of the recording report that the old writer doesn't know: samples and extras. */
    static String recordingLine(String[] c) {
        switch (c[0]) {
            case "JS" -> {
                return c.length > 3 ? String.format(Locale.ROOT, "Stack samples: %s Lua (in Lua %s%%), %s Java", c[1], c[3], c[2]) : null;
            }
            case "LP" -> {
                return c.length > 3 ? String.format(Locale.ROOT, "  Lua samples %-40s self %6s%%  incl %6s%%", c[1], c[2], c[3]) : null;
            }
            case "LF" -> {
                return c.length > 4 ? String.format(Locale.ROOT, "  Lua hot %6s%% self %6s%% incl  [%s] %s", c[1], c[2], c[3], c[4]) : null;
            }
            case "J" -> {
                return c.length > 3 ? String.format(Locale.ROOT, "  Java %-5s %6s%%  %s", c[1], c[2], c[3]) : null;
            }
            case "VP" -> {
                return c.length > 6 ? String.format(Locale.ROOT,
                    "  Physics (%s): %s updates, %s substeps, %s ms total, %s ms avg, %s ms max",
                    c[1], c[2], c[3], c[4], c[5], c[6]) : null;
            }
            case "Q" -> {
                return c.length > 1 ? "Lua errors during the recording: " + c[1] : null;
            }
            default -> {
                return null;
            }
        }
    }

    static void writeLive(PrintWriter w, Map<String, String> live) {
        w.println("=== Live state (since the last reset) ===");
        for (Map.Entry<String, String> e : live.entrySet()) {
            String lastTag = null;
            for (String line : e.getValue().split("\n")) {
                if (line.isEmpty()) continue;
                String[] c = line.split("\t", -1);
                String[] cols = COLUMNS.get(c[0]);
                if (cols == null || txtSkips(c[0])) continue;
                if (!c[0].equals(lastTag)) {
                    lastTag = c[0];
                    w.println();
                    w.println(TITLES.get(c[0]) + ":");
                }
                StringBuilder sb = new StringBuilder("  ");
                for (int i = 1; i < c.length; i++) {
                    String name = i - 1 < cols.length ? cols[i - 1] : "";
                    String v = "text".equals(name) ? c[i].replace('\r', '\n').replace("\n", "\n      ") : c[i];
                    if (i > 1) sb.append(",  ");
                    if (!name.isEmpty() && !name.endsWith("...")) sb.append(name).append('=');
                    sb.append(v);
                }
                w.println(sb);
            }
        }
    }

    static void writeJson(File out, String report, Map<String, String> live) {
        try (PrintWriter w = new PrintWriter(out, StandardCharsets.UTF_8)) {
            w.print("{\"pzo\":");
            str(w, UpdateChecker.CURRENT_VERSION);
            w.print(",\"hardware\":");
            str(w, HardwareProbe.getSummary());
            w.print(",\"recording\":");
            rows(w, report, true);
            w.print(",\"live\":{");
            boolean first = true;
            for (Map.Entry<String, String> e : live.entrySet()) {
                if (!first) w.print(',');
                first = false;
                str(w, e.getKey());
                w.print(':');
                rows(w, e.getValue(), false);
            }
            w.println("}}");
        } catch (Throwable t) {
            PZOLogger.warn("[ProfilerExport] JSON export failed: " + t);
        }
    }

    // Rows as a list of objects named by REC_COLUMNS / COLUMNS; unknown rows as a list of values
    private static void rows(PrintWriter w, String text, boolean recording) {
        w.print('[');
        boolean first = true;
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            String[] c = line.split("\t", -1);
            if (!first) w.print(',');
            first = false;
            w.print("{\"row\":");
            str(w, c[0]);
            if (recording && "T".equals(c[0]) && c.length > 1) {
                w.print(",\"seconds\":");
                value(w, c[1]);
                w.print(",\"slices\":[");
                for (int i = 2; i < c.length; i++) {
                    if (i > 2) w.print(',');
                    value(w, c[i]);
                }
                w.print("]}");
                continue;
            }
            String[] cols = recording ? REC_COLUMNS.getOrDefault(c[0], COLUMNS.get(c[0])) : COLUMNS.get(c[0]);
            if (cols == null || (cols.length > 0 && cols[cols.length - 1].endsWith("..."))) {
                w.print(",\"values\":[");
                for (int i = 1; i < c.length; i++) {
                    if (i > 1) w.print(',');
                    value(w, c[i]);
                }
                w.print(']');
            } else {
                for (int i = 1; i < c.length && i - 1 < cols.length; i++) {
                    w.print(',');
                    str(w, cols[i - 1]);
                    w.print(':');
                    value(w, "text".equals(cols[i - 1]) ? c[i].replace('\r', '\n') : c[i]);
                }
            }
            w.print('}');
        }
        w.print(']');
    }

    private static void value(PrintWriter w, String v) {
        if (v.matches("-?\\d+(\\.\\d+)?")) w.print(v);
        else str(w, v);
    }

    private static void str(PrintWriter w, String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        w.print(sb.append('"'));
    }
}
