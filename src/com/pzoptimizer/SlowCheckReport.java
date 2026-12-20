package com.pzoptimizer;

import java.util.Locale;
import java.util.Map;

/**
 * The slowdown check's report as plain text, for the player to read and paste on Discord. No game types: built in the
 * stock launch and tested offline (tests/slowcheck).
 */
final class SlowCheckReport {

    // Smaller changes than this are treated as noise, whatever the two PZO runs say
    private static final double MIN_EFFECT = 0.04;

    private SlowCheckReport() {}

    static String build(Map<String, String> s) {
        StringBuilder r = new StringBuilder();
        r.append("PZO slowdown check, ").append(s.getOrDefault("started", "")).append('\n');
        r.append("PZO ").append(s.getOrDefault("version", "?"))
            .append(" | ").append(s.getOrDefault("os", "")).append(" | Java ").append(s.getOrDefault("java", "")).append('\n');
        r.append("Hardware: ").append(s.getOrDefault("hw", "")).append('\n');
        r.append("Graphics: ").append(s.getOrDefault("gl", "")).append('\n');
        r.append("FPS cap: ").append(s.getOrDefault("cap", "?")).append(" | VSync: ").append(s.getOrDefault("vsync", "?"))
            .append(" | Zoom: ").append(s.getOrDefault("zoom", "?")).append(" | Mods: ").append(s.getOrDefault("mods", "?"))
            .append(" | Workers: ").append(s.getOrDefault("workers", "?")).append('\n');
        r.append('\n');

        double[] a = parseSeg(s.get("seg.pzo"));
        double[] b = parseSeg(s.get("seg.pzo2"));
        double[] stock = parseSeg(s.get("seg.stock"));
        double base = a != null && b != null ? (a[0] + b[0]) / 2 : a != null ? a[0] : b != null ? b[0] : 0;
        double noise = a != null && b != null && base > 0 ? Math.abs(a[0] - b[0]) / base : 0;
        double threshold = Math.max(MIN_EFFECT, noise * 1.5);

        r.append("What I found\n");
        int findings = 0;
        if (base > 0 && stock != null) {
            double d = (base - stock[0]) / stock[0];
            if (Math.abs(d) < threshold) {
                r.append("- PZO ran about the same as with its engine off (").append(pct(d)).append(").\n");
            } else if (d > 0) {
                r.append("- PZO is ").append(pct(d)).append(" faster than with its engine off.\n");
            } else {
                r.append("- PZO is ").append(pct(-d)).append(" SLOWER than with its engine off on this PC.\n");
            }
            findings++;
        }
        findings += effect(r, s, "noahri", base, threshold,
            "Ahri Renderer off", "Switch the Ahri Renderer card off in F10 (takes effect next launch).");
        findings += effect(r, s, "workers", base, threshold,
            "worker threads off", "There's no switch for this yet: please send this report to prop11.");
        if (findings == 0) r.append("- Not enough frames were measured to say anything.\n");
        if (noise > MIN_EFFECT) {
            r.append("- The two PZO runs differed by ").append(pct(noise))
                .append(", so small differences here are noise. A quieter spot gives a sharper result.\n");
        }
        String cap = s.getOrDefault("cap", "");
        if (!"uncapped".equals(cap)) {
            try {
                int c = Integer.parseInt(cap);
                if (base > c * 0.95 || (stock != null && stock[0] > c * 0.95)) {
                    r.append("- FPS reached your ").append(c)
                        .append(" FPS cap, which hides differences. Raise the cap and run the check again for a sharper result.\n");
                }
            } catch (NumberFormatException ignored) {}
        }
        r.append('\n');

        r.append("Measured (average FPS / 1% low FPS / median frame ms / frames)\n");
        row(r, s, "pzo", "PZO as you have it");
        row(r, s, "workers", "Worker threads off");
        row(r, s, "pzo2", "PZO as you have it, again");
        row(r, s, "noahri", "PZO with Ahri off (own launch)");
        row(r, s, "stock", "PZO engine off (own launch)");
        return r.toString();
    }

    // fps,low1,medianMs,frames,skipped -> {fps, low1, medianMs, frames}; null when missing or too few frames
    static double[] parseSeg(String v) {
        if (v == null) return null;
        String[] p = v.split(",");
        if (p.length < 4) return null;
        try {
            double[] d = {Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]), Double.parseDouble(p[3])};
            return d[3] < 60 ? null : d;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int effect(StringBuilder r, Map<String, String> s, String key, double base, double threshold,
                              String what, String action) {
        double[] v = parseSeg(s.get("seg." + key));
        if (v == null || base <= 0) return 0;
        double d = (v[0] - base) / base;
        if (d >= threshold) {
            r.append("- With ").append(what).append(" it ran ").append(pct(d)).append(" faster. ").append(action).append('\n');
            return 1;
        }
        if (d <= -threshold) {
            r.append("- With ").append(what).append(" it ran ").append(pct(-d)).append(" slower, so that part helps here.\n");
            return 1;
        }
        return 0;
    }

    private static void row(StringBuilder r, Map<String, String> s, String key, String label) {
        String v = s.get("seg." + key);
        r.append(String.format(Locale.ROOT, "  %-32s ", label));
        if (v == null) {
            r.append("not run\n");
            return;
        }
        String[] p = v.split(",");
        if (p.length < 4) {
            r.append(v).append('\n');
            return;
        }
        r.append(String.format(Locale.ROOT, "%6s / %6s / %6s ms / %s", p[0], p[1], p[2], p[3]));
        if (p.length > 4 && !"0".equals(p[4])) r.append(" (").append(p[4]).append(" paused or unfocused frames left out)");
        r.append('\n');
    }

    private static String pct(double d) {
        return String.format(Locale.ROOT, "%.0f%%", Math.abs(d) * 100);
    }
}
