package com.pzoptimizer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Memory tab's "Lua globals" scan: walks every table reachable from a global, a little each frame (1 ms), and adds
 * up a rough size per global with its likely owner (the mod most of its functions come from). Lua tables only:
 * Java objects behind userdata, textures and sounds are counted, not sized. A table reachable from two globals counts
 * for the first. Runs on the game thread from LiveProfiler.onFrame, only after Scan was pressed.
 */
final class LuaGlobalsScan {
    private static final long BUDGET_NS = 1_000_000L;
    private static final long MAX_ENTRIES = 3_000_000L;

    private static final class Item {
        final String name;
        long tables, entries, bytes, functions, userdata;
        final HashMap<String, Integer> owners = new HashMap<>();

        Item(String name) {
            this.name = name;
        }
    }

    private static boolean running, capped;
    private static List<Item> items = new ArrayList<>(), done = new ArrayList<>();
    private static int globalsTotal, globalsDone;
    private static long visitedTables, entriesTotal, bytesTotal, startNs, tookNs;
    private static String error;
    private static IdentityHashMap<Object, Boolean> visited;
    private static ArrayDeque<Object[]> queue; // {table, item}
    private static List<Object[]> globals;

    private LuaGlobalsScan() {}

    static boolean running() {
        return running;
    }

    static void start() {
        if (running) return;
        try {
            se.krka.kahlua.vm.KahluaTable env = zombie.Lua.LuaManager.env;
            if (env == null) return;
            globals = new ArrayList<>();
            se.krka.kahlua.vm.KahluaTableIterator it = env.iterator();
            while (it.advance()) {
                if (it.getValue() instanceof se.krka.kahlua.vm.KahluaTable t && t != env) {
                    globals.add(new Object[] {String.valueOf(it.getKey()), t});
                }
            }
        } catch (Throwable t) {
            error = t.toString();
            return;
        }
        items = new ArrayList<>();
        visited = new IdentityHashMap<>();
        visited.put(zombie.Lua.LuaManager.env, Boolean.TRUE);
        queue = new ArrayDeque<>();
        globalsTotal = globals.size();
        globalsDone = 0;
        visitedTables = entriesTotal = bytesTotal = 0;
        capped = false;
        error = null;
        startNs = System.nanoTime();
        running = true;
    }

    /** A slice of the scan; from LiveProfiler.onFrame. */
    static void step() {
        if (!running) return;
        long until = System.nanoTime() + BUDGET_NS;
        try {
            while (System.nanoTime() < until) {
                if (queue.isEmpty()) {
                    if (globalsDone >= globals.size()) {
                        finish();
                        return;
                    }
                    Object[] g = globals.get(globalsDone++);
                    Item item = new Item((String) g[0]);
                    items.add(item);
                    if (visited.put(g[1], Boolean.TRUE) == null) queue.add(new Object[] {g[1], item});
                    continue;
                }
                Object[] q = queue.poll();
                walk((se.krka.kahlua.vm.KahluaTable) q[0], (Item) q[1]);
                if (entriesTotal >= MAX_ENTRIES) {
                    capped = true;
                    finish();
                    return;
                }
            }
        } catch (Throwable t) {
            error = t.toString();
            finish();
        }
    }

    // One table in one go: Kahlua's iterator doesn't survive the table changing between frames
    private static void walk(se.krka.kahlua.vm.KahluaTable t, Item item) {
        item.tables++;
        visitedTables++;
        long bytes = 48;
        se.krka.kahlua.vm.KahluaTableIterator it = t.iterator();
        while (it.advance()) {
            item.entries++;
            entriesTotal++;
            bytes += 40 + sizeOf(it.getKey(), item) + sizeOf(it.getValue(), item);
            Object v = it.getValue();
            if (v instanceof se.krka.kahlua.vm.KahluaTable sub && visited.put(sub, Boolean.TRUE) == null) {
                queue.add(new Object[] {sub, item});
            }
        }
        item.bytes += bytes;
        bytesTotal += bytes;
    }

    private static long sizeOf(Object o, Item item) {
        if (o instanceof String s) return 40 + 2L * s.length();
        if (o instanceof Double) return 16;
        if (o instanceof se.krka.kahlua.vm.LuaClosure c) {
            item.functions++;
            if (c.prototype != null) {
                String file = LuaSource.originPath(c.prototype);
                if (file != null) item.owners.merge(LiveProfiler.modOf(file), 1, Integer::sum);
            }
            return 64;
        }
        if (o == null || o instanceof Boolean || o instanceof se.krka.kahlua.vm.KahluaTable) return 0;
        item.userdata++;
        return 16;
    }

    // The scan before the last one, by global, for the growth check
    private static HashMap<String, long[]> previous = new HashMap<>();
    private static long previousAt, doneAt;

    private static void finish() {
        running = false;
        tookNs = System.nanoTime() - startNs;
        items.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        if (!done.isEmpty() && !capped) {
            HashMap<String, long[]> prev = new HashMap<>();
            for (Item i : done) prev.put(i.name, new long[] {i.bytes, i.entries});
            previous = prev;
            previousAt = doneAt;
        }
        doneAt = System.currentTimeMillis();
        done = items;
        items = new ArrayList<>();
        visited = null;
        queue = null;
        globals = null;
    }

    /**
     * Problems tab: PT per global that grew between the last two scans by at least 20% and 256 KB: name, owner,
     * KB before, KB now, entries before, entries now, minutes between. PN: scans done (0, 1 or 2+), minutes since last.
     */
    static void growthRows(StringBuilder sb) {
        int scans = done.isEmpty() ? 0 : (previous.isEmpty() ? 1 : 2);
        sb.append("PN\t").append(scans).append('\t').append(doneAt == 0 ? 0 : (System.currentTimeMillis() - doneAt) / 60000).append('\n');
        if (previous.isEmpty() || running) return;
        long minutes = Math.max(0, (doneAt - previousAt) / 60000);
        for (Item i : done) {
            long[] was = previous.get(i.name);
            if (was == null) continue;
            if (i.bytes - was[0] >= 256 * 1024 && i.bytes >= was[0] * 1.2) {
                sb.append("PT\t").append(LiveProfiler.clean(i.name)).append('\t').append(LiveProfiler.clean(ownerOf(i))).append('\t')
                    .append(was[0] / 1024).append('\t').append(i.bytes / 1024).append('\t').append(was[1]).append('\t').append(i.entries)
                    .append('\t').append(minutes).append('\n');
            }
        }
    }

    private static String ownerOf(Item i) {
        String best = "";
        int n = 0;
        for (Map.Entry<String, Integer> e : i.owners.entrySet()) {
            if (e.getValue() > n) {
                n = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    /**
     * GS running, globals done, globals total, tables, entries, KB, seconds, capped, error; GT per global (top 60):
     * name, KB, tables, entries, functions, userdata, owner.
     */
    static void rows(StringBuilder sb) {
        sb.append("GS\t").append(running ? 1 : 0).append('\t').append(globalsDone).append('\t').append(globalsTotal).append('\t')
            .append(visitedTables).append('\t').append(entriesTotal).append('\t').append(LiveProfiler.fmt(bytesTotal / 1024.0)).append('\t')
            .append(LiveProfiler.fmt((running ? System.nanoTime() - startNs : tookNs) / 1e9)).append('\t').append(capped ? 1 : 0).append('\t')
            .append(LiveProfiler.clean(error == null ? "" : error)).append('\n');
        List<Item> list = running ? new ArrayList<>(items) : done;
        if (running) list.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        for (int i = 0; i < Math.min(60, list.size()); i++) {
            Item it = list.get(i);
            sb.append("GT\t").append(LiveProfiler.clean(it.name)).append('\t').append(LiveProfiler.fmt(it.bytes / 1024.0)).append('\t')
                .append(it.tables).append('\t').append(it.entries).append('\t').append(it.functions).append('\t').append(it.userdata)
                .append('\t').append(LiveProfiler.clean(ownerOf(it))).append('\n');
        }
    }
}
