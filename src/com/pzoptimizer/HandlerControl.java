package com.pzoptimizer;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Throttle or mute one event handler from the profiler's Scripts tab: "every Nth frame" or "skip for N seconds".
 * Matched by the same key the Scripts tab shows (mod | script:function | event), so a kept throttle still finds its
 * handler after a reload. LuaEventPatches.call asks before each event callback; with nothing set that is one
 * volatile read.
 */
final class HandlerControl {
    static volatile boolean any;

    private static final class Control {
        int every;
        long muteUntil;
        long skipped, ran;
    }

    private static final class Entry {
        final String event;
        final Control control;

        Entry(String event, Control control) {
            this.event = event;
            this.control = control;
        }
    }

    private static final HashMap<String, Control> byKey = new HashMap<>();
    // Prototype -> what the last lookup found for it (control may be null)
    private static final IdentityHashMap<Object, Entry> cache = new IdentityHashMap<>();

    private HandlerControl() {}

    static String keyOf(String mod, String where, String event) {
        return LiveProfiler.clean(mod) + "|" + LiveProfiler.clean(LiveProfiler.scriptOf(where)) + "|" + LiveProfiler.clean(event);
    }

    // Same where as LuaCost.newHandler builds
    static String keyFor(se.krka.kahlua.vm.LuaClosure lc, String event) {
        String file = LuaSource.originPath(lc.prototype);
        String where = (file == null ? "?" : file.replace('\\', '/')) + ":" + lc.prototype.name;
        return keyOf(LiveProfiler.modOf(where), where, event);
    }

    /** True when this callback should not run now. Game thread only. */
    static boolean skip(Object closure, String event) {
        if (ModApi.anyWrapper) closure = ModApi.originalOf(closure);
        if (!(closure instanceof se.krka.kahlua.vm.LuaClosure lc) || lc.prototype == null) return false;
        Entry e = cache.get(lc.prototype);
        if (e == null || e.event != event) {
            e = new Entry(event, byKey.get(keyFor(lc, event)));
            cache.put(lc.prototype, e);
        }
        Control c = e.control;
        if (c == null) return false;
        if (c.muteUntil != 0) {
            if (System.nanoTime() < c.muteUntil) {
                c.skipped++;
                return true;
            }
            c.muteUntil = 0;
            if (c.every <= 1) {
                // The mute ran out and nothing else is set: back to normal
                remove(c);
                return false;
            }
        }
        if (c.every > 1 && (LiveProfiler.framesEver + (System.identityHashCode(lc.prototype) & 255)) % c.every != 0) {
            c.skipped++;
            return true;
        }
        c.ran++;
        return false;
    }

    private static void remove(Control c) {
        byKey.values().remove(c);
        changed();
    }

    private static void changed() {
        cache.clear();
        any = !byKey.isEmpty();
    }

    /** "set\tkey\tevery\tmuteSeconds", "clear\tkey" or "clearAll". */
    static void command(String cmd) {
        String[] a = cmd.split("\t", -1);
        switch (a[0]) {
            case "set" -> {
                if (a.length < 4) return;
                Control c = byKey.computeIfAbsent(a[1], k -> new Control());
                c.every = Math.max(1, Math.min(60, parseInt(a[2])));
                double mute = parseDouble(a[3]);
                c.muteUntil = mute > 0 ? System.nanoTime() + (long) (Math.min(600, mute) * 1e9) : 0;
                c.skipped = c.ran = 0;
                if (c.every <= 1 && c.muteUntil == 0) byKey.remove(a[1]);
            }
            case "clear" -> {
                if (a.length > 1) byKey.remove(a[1]);
            }
            case "clearAll" -> byKey.clear();
            default -> { }
        }
        changed();
    }

    /** HC per control: key, every, mute seconds left, skipped, ran. */
    static void rows(StringBuilder sb) {
        long now = System.nanoTime();
        for (Map.Entry<String, Control> e : byKey.entrySet()) {
            Control c = e.getValue();
            sb.append("HC\t").append(e.getKey().replace('\t', ' ')).append('\t').append(c.every).append('\t')
                .append(c.muteUntil > now ? (c.muteUntil - now) / 1_000_000_000L + 1 : 0).append('\t').append(c.skipped).append('\t')
                .append(c.ran).append('\n');
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 1;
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
