package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Per-mod Lua cost per session, kept on disk (Zomboid/PZO/profiler_history.tsv) so the profiler can say "ModZ got 3x
 * slower after its update on Dec 4". A mod's "version" is the newest mod.info time in its folder, which changes when
 * Steam updates it. Written when a recording stops or the profiler closes, once enough frames were measured; this
 * session's lines are replaced each time. One line: session, date, mod, version time, ms per frame, frames.
 */
final class ProfilerHistory {
    private static final int SESSIONS_KEPT = 60;
    private static final long MIN_FRAMES = 3000;
    private static final long SESSION = System.currentTimeMillis();
    private static final HashMap<String, Long> stamps = new HashMap<>();
    private static List<String[]> cache;

    private ProfilerHistory() {}

    private static File file() {
        File dir = ZomboidDir.sub("PZO");
        dir.mkdirs();
        return new File(dir, "profiler_history.tsv");
    }

    /** Newest mod.info time under the mod's folder (its root and one level down, where B42 keeps it), or 0. */
    static long stampOf(String where) {
        String p = where.replace('\\', '/');
        int m = p.lastIndexOf("/mods/");
        if (m < 0) return 0;
        int end = p.indexOf('/', m + 6);
        String root = end > 0 ? p.substring(0, end) : p;
        Long cached = stamps.get(root);
        if (cached != null) return cached;
        long best = 0;
        File r = new File(root);
        File info = new File(r, "mod.info");
        if (info.isFile()) best = info.lastModified();
        File[] subs = r.listFiles(File::isDirectory);
        if (subs != null) for (File s : subs) {
            File i = new File(s, "mod.info");
            if (i.isFile()) best = Math.max(best, i.lastModified());
        }
        stamps.put(root, best);
        return best;
    }

    /** Recording stopped or the profiler closed: store this session's numbers. */
    static synchronized void save(Map<String, Double> modMs, Map<String, String> modWhere, long frames) {
        if (frames < MIN_FRAMES || modMs.isEmpty()) return;
        try {
            List<String[]> rows = new ArrayList<>(load());
            String sid = Long.toString(SESSION);
            rows.removeIf(r -> r[0].equals(sid));
            String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date(SESSION));
            for (Map.Entry<String, Double> e : modMs.entrySet()) {
                String mod = e.getKey();
                if (mod.startsWith("@") || e.getValue() < 0.005) continue;
                String w = modWhere.get(mod);
                long stamp = w == null ? 0 : stampOf(w);
                rows.add(new String[] {sid, date, LiveProfiler.clean(mod), Long.toString(stamp), LiveProfiler.fmt(e.getValue()), Long.toString(frames)});
            }
            LinkedHashSet<String> sessions = new LinkedHashSet<>();
            for (String[] r : rows) sessions.add(r[0]);
            if (sessions.size() > SESSIONS_KEPT) {
                List<String> drop = new ArrayList<>(sessions).subList(0, sessions.size() - SESSIONS_KEPT);
                rows.removeIf(r -> drop.contains(r[0]));
            }
            StringBuilder sb = new StringBuilder();
            for (String[] r : rows) sb.append(String.join("\t", r)).append('\n');
            Files.write(file().toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            cache = rows;
        } catch (Throwable t) {
            PZOLogger.warn("[ProfilerHistory] could not save: " + t);
        }
    }

    private static List<String[]> load() {
        if (cache != null) return cache;
        List<String[]> rows = new ArrayList<>();
        try {
            File f = file();
            if (f.isFile()) {
                for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                    String[] c = line.split("\t", -1);
                    if (c.length >= 6) rows.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        cache = rows;
        return rows;
    }

    private static double median(List<Double> v) {
        Double[] a = v.toArray(new Double[0]);
        Arrays.sort(a);
        int n = a.length;
        return n == 0 ? 0 : (n % 2 == 1 ? a[n / 2] : (a[n / 2 - 1] + a[n / 2]) / 2);
    }

    /**
     * PU per mod that got slower with its newest version: mod, ms before, ms now, times slower, update date, sessions
     * since, sessions before. PH: sessions on file. Only flagged at 2x or more and at least 0.3 ms per frame more.
     */
    static synchronized void rows(StringBuilder sb) {
        List<String[]> rows = load();
        LinkedHashSet<String> sessions = new LinkedHashSet<>();
        HashMap<String, List<String[]>> byMod = new HashMap<>();
        for (String[] r : rows) {
            sessions.add(r[0]);
            byMod.computeIfAbsent(r[2], k -> new ArrayList<>()).add(r);
        }
        sb.append("PH\t").append(sessions.size()).append('\n');
        for (Map.Entry<String, List<String[]>> e : byMod.entrySet()) {
            List<String[]> list = e.getValue();
            long newest = 0;
            for (String[] r : list) newest = Math.max(newest, parseLong(r[3]));
            if (newest == 0) continue;
            List<Double> now = new ArrayList<>(), before = new ArrayList<>();
            long prevStamp = 0;
            for (String[] r : list) {
                long st = parseLong(r[3]);
                if (st == newest) now.add(parseDouble(r[4]));
                else if (st < newest) prevStamp = Math.max(prevStamp, st);
            }
            if (now.isEmpty() || prevStamp == 0) continue;
            for (String[] r : list) if (parseLong(r[3]) == prevStamp) before.add(parseDouble(r[4]));
            if (before.isEmpty()) continue;
            double a = median(before), b = median(now);
            if (b >= 2 * a && b - a >= 0.3) {
                sb.append("PU\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(a)).append('\t').append(LiveProfiler.fmt(b))
                    .append('\t').append(LiveProfiler.fmt(a > 0 ? b / a : 99)).append('\t')
                    .append(new SimpleDateFormat("yyyy-MM-dd").format(new Date(newest))).append('\t').append(now.size()).append('\t')
                    .append(before.size()).append('\n');
            }
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static double parseDouble(String s) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
