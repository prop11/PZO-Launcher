package com.pzoptimizer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Override chains: game functions that mods replace while still calling the one before, e.g.
 *   local old = ISInventoryPane.render; function ISInventoryPane:render() old(self) ... end
 * Each global table's functions are followed through their upvalues to the function they wrap, so the Overrides tab
 * can show which mod wraps which and, with the stack sampler on, what each layer costs on its own.
 *
 * Runs once per Scan press on the game thread (one level of globals, a few ms), never by itself.
 */
final class OverrideScan {
    private static final int MAX_LAYERS = 16;

    static final class Chain {
        final String name;
        final List<se.krka.kahlua.vm.LuaClosure> layers = new ArrayList<>();

        Chain(String name) {
            this.name = name;
        }
    }

    private static List<Chain> chains = new ArrayList<>();
    private static long scannedAt, tookNs;
    private static int tablesSeen, functionsSeen;
    private static String error;

    private OverrideScan() {}

    static void scan() {
        long t0 = System.nanoTime();
        List<Chain> found = new ArrayList<>();
        int tables = 0, functions = 0;
        try {
            se.krka.kahlua.vm.KahluaTable env = zombie.Lua.LuaManager.env;
            if (env == null) return;
            IdentityHashMap<Object, Boolean> seenTables = new IdentityHashMap<>();
            se.krka.kahlua.vm.KahluaTableIterator it = env.iterator();
            while (it.advance()) {
                Object v = it.getValue();
                String global = String.valueOf(it.getKey());
                if (v instanceof se.krka.kahlua.vm.LuaClosure c) {
                    functions++;
                    Chain ch = follow(global, c);
                    if (ch != null) found.add(ch);
                } else if (v instanceof se.krka.kahlua.vm.KahluaTable t && t != env && seenTables.put(t, Boolean.TRUE) == null) {
                    tables++;
                    se.krka.kahlua.vm.KahluaTableIterator ti = t.iterator();
                    while (ti.advance()) {
                        if (ti.getValue() instanceof se.krka.kahlua.vm.LuaClosure c && ti.getKey() instanceof String field) {
                            functions++;
                            Chain ch = follow(global + "." + field, c);
                            if (ch != null) found.add(ch);
                        }
                    }
                }
            }
            error = null;
        } catch (Throwable t) {
            error = t.toString();
        }
        found.sort((a, b) -> Integer.compare(b.layers.size(), a.layers.size()));
        chains = found;
        tablesSeen = tables;
        functionsSeen = functions;
        scannedAt = System.currentTimeMillis();
        tookNs = System.nanoTime() - t0;
    }

    // The chain below one function; null unless at least two layers come from different files
    private static Chain follow(String name, se.krka.kahlua.vm.LuaClosure top) {
        String field = name.substring(name.lastIndexOf('.') + 1);
        Chain ch = null;
        se.krka.kahlua.vm.LuaClosure cur = top;
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        while (cur != null && seen.put(cur, Boolean.TRUE) == null) {
            se.krka.kahlua.vm.LuaClosure below = wrapped(cur, field);
            if (below == null) break;
            if (ch == null) {
                ch = new Chain(name);
                ch.layers.add(top);
            }
            ch.layers.add(below);
            if (ch.layers.size() >= MAX_LAYERS) break;
            cur = below;
        }
        return ch;
    }

    // The function this one wraps: an upvalue closure with the field's name, or else the only upvalue closure from
    // another file
    private static se.krka.kahlua.vm.LuaClosure wrapped(se.krka.kahlua.vm.LuaClosure c, String field) {
        se.krka.kahlua.vm.UpValue[] ups = c.upvalues;
        if (ups == null || ups.length == 0 || c.prototype == null) return null;
        String file = LuaSource.originPath(c.prototype);
        se.krka.kahlua.vm.LuaClosure named = null, other = null;
        int others = 0;
        for (se.krka.kahlua.vm.UpValue u : ups) {
            Object v;
            try {
                v = u == null ? null : u.getValue();
            } catch (Throwable t) {
                continue;
            }
            if (!(v instanceof se.krka.kahlua.vm.LuaClosure lc) || lc == c || lc.prototype == null) continue;
            String f = LuaSource.originPath(lc.prototype);
            boolean otherFile = f != null && !f.equals(file);
            if (field.equals(lc.prototype.name) && otherFile) named = lc;
            else if (otherFile) {
                other = lc;
                others++;
            }
        }
        if (named != null) return named;
        return others == 1 && field.equals(c.prototype.name) ? other : null;
    }

    static boolean scanned() {
        return scannedAt != 0;
    }

    /**
     * OS scanned, seconds ago, ms taken, tables, functions, chains, error. OV per chain: id, name, layers, mods (outer
     * first, comma separated), outer ms per frame (-1 if not called by the game). OL per layer: chain id, layer, mod,
     * script, inclusive %, own % (inclusive minus the layer below), from the stack sampler.
     */
    static void rows(StringBuilder sb) {
        sb.append("OS\t").append(scannedAt == 0 ? 0 : 1).append('\t').append(scannedAt == 0 ? 0 : (System.currentTimeMillis() - scannedAt) / 1000)
            .append('\t').append(LiveProfiler.fmt(tookNs / 1e6)).append('\t').append(tablesSeen).append('\t').append(functionsSeen).append('\t')
            .append(chains.size()).append('\t').append(error == null ? "" : LiveProfiler.clean(error)).append('\n');
        long[] sampled = ProfilerSampler.windowTotals();
        java.util.IdentityHashMap<Object, Double> msBy = LuaCost.liveMsByPrototype();
        for (int id = 0; id < Math.min(200, chains.size()); id++) {
            Chain ch = chains.get(id);
            StringBuilder mods = new StringBuilder();
            for (se.krka.kahlua.vm.LuaClosure l : ch.layers) {
                if (mods.length() > 0) mods.append(", ");
                mods.append(modOf(l));
            }
            double ms = msBy.getOrDefault(ch.layers.get(0).prototype, -1.0);
            sb.append("OV\t").append(id).append('\t').append(LiveProfiler.clean(ch.name)).append('\t').append(ch.layers.size()).append('\t')
                .append(LiveProfiler.clean(mods.toString())).append('\t').append(LiveProfiler.fmt(ms)).append('\n');
            for (int i = 0; i < ch.layers.size(); i++) {
                se.krka.kahlua.vm.Prototype p = ch.layers.get(i).prototype;
                long incl = ProfilerSampler.windowIncl(p);
                long below = i + 1 < ch.layers.size() ? ProfilerSampler.windowIncl(ch.layers.get(i + 1).prototype) : 0;
                double n = Math.max(1, sampled[0]);
                sb.append("OL\t").append(id).append('\t').append(i).append('\t').append(LiveProfiler.clean(modOf(ch.layers.get(i)))).append('\t')
                    .append(LiveProfiler.clean(scriptOf(p))).append('\t').append(LiveProfiler.fmt(100.0 * incl / n)).append('\t')
                    .append(LiveProfiler.fmt(100.0 * Math.max(0, incl - below) / n)).append('\n');
            }
        }
    }

    private static String modOf(se.krka.kahlua.vm.LuaClosure c) {
        String f = c.prototype == null ? null : LuaSource.originPath(c.prototype);
        return LiveProfiler.modOf(f == null ? "?" : f.replace('\\', '/'));
    }

    private static String scriptOf(se.krka.kahlua.vm.Prototype p) {
        String f = LuaSource.originPath(p);
        return LiveProfiler.scriptOf(f == null ? "?" : f.replace('\\', '/')) + ":" + (p.name == null ? "?" : p.name);
    }
}
