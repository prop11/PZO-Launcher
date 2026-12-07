package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mod mistakes the Problems tab points out:
 * - one function added to an event twice (it then runs twice every time),
 * - events whose handler count keeps growing after the game started (handlers added and never removed),
 * - event storms: an event fired thousands of times in one frame,
 * plus, from elsewhere, Lua tables that keep growing (LuaGlobalsScan), time spent in calls that failed (LuaCost) and
 * mods that got slower after an update (ProfilerHistory).
 *
 * The handler lists are read when the tab asks (game thread); storms are counted only while the profiler measures.
 */
final class ModChecks {
    private static final int STORM = 1000;
    // Events that fire once per object by design, so big counts are normal
    private static final String[] PER_OBJECT = {"OnZombieUpdate", "OnPlayerUpdate", "LoadGridsquare", "ReuseGridsquare",
        "OnObjectAboutToBeRemoved", "OnRenderTick", "OnPreUIDraw", "OnPostUIDraw", "OnTick", "OnTickEvenPaused", "OnFETick",
        "OnPostFloorLayerDraw", "OnPostFloorSquareDraw", "OnDoTileBuilding", "OnDoTileBuilding2", "OnDoTileBuilding3",
        "OnCharacterCollide", "OnObjectCollide", "OnAIStateChange", "OnAnimalTracks", "OnLoadedTileDefinitions"};

    // Storms: per event name (the game's Event.name strings, so identity works), count this frame and the worst seen
    private static final IdentityHashMap<String, int[]> perFrame = new IdentityHashMap<>();
    private static final HashMap<String, long[]> storms = new HashMap<>(); // name -> {max per frame, last at ms, frames over}
    private static final ArrayList<String> countedThisFrame = new ArrayList<>();

    // Handler counts per event and mod when the game started, for the growth check
    private static HashMap<String, HashMap<String, Integer>> baseline;
    private static long baselineAt;

    private static final class Lists {
        static final VarHandle EVENTS;
        static {
            VarHandle v = null;
            try {
                v = MethodHandles.privateLookupIn(zombie.Lua.LuaEventManager.class, MethodHandles.lookup())
                    .findStaticVarHandle(zombie.Lua.LuaEventManager.class, "EventList", ArrayList.class);
            } catch (Throwable t) {
                PZOLogger.warn("[ModChecks] event list not readable: " + t);
            }
            EVENTS = v;
        }
    }

    private ModChecks() {}

    /** Every event trigger while the profiler measures (LuaEventPatches.enter). */
    static void trigger(String name) {
        int[] c = perFrame.get(name);
        if (c == null) {
            c = new int[1];
            perFrame.put(name, c);
        }
        if (c[0]++ == 0) countedThisFrame.add(name);
    }

    /** End of a measured frame. */
    static void endFrame() {
        for (int i = 0, n = countedThisFrame.size(); i < n; i++) {
            String name = countedThisFrame.get(i);
            int[] c = perFrame.get(name);
            if (c[0] >= STORM && !perObject(name)) {
                long[] s = storms.computeIfAbsent(name, k -> new long[3]);
                s[0] = Math.max(s[0], c[0]);
                s[1] = System.currentTimeMillis();
                s[2]++;
            }
            c[0] = 0;
        }
        countedThisFrame.clear();
    }

    private static boolean perObject(String name) {
        for (String p : PER_OBJECT) if (p.equals(name)) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<zombie.Lua.Event> events() {
        try {
            if (Lists.EVENTS == null) return List.of();
            return new ArrayList<>((ArrayList<zombie.Lua.Event>) Lists.EVENTS.get());
        } catch (Throwable t) {
            return List.of();
        }
    }

    private static String modOf(se.krka.kahlua.vm.LuaClosure c) {
        Object o = ModApi.anyWrapper ? ModApi.originalOf(c) : c;
        if (!(o instanceof se.krka.kahlua.vm.LuaClosure lc) || lc.prototype == null) return "?";
        String f = LuaSource.originPath(lc.prototype);
        return LiveProfiler.modOf(f == null ? "?" : f.replace('\\', '/'));
    }

    private static String scriptOf(se.krka.kahlua.vm.LuaClosure c) {
        Object o = ModApi.anyWrapper ? ModApi.originalOf(c) : c;
        if (!(o instanceof se.krka.kahlua.vm.LuaClosure lc) || lc.prototype == null) return "?";
        String f = LuaSource.originPath(lc.prototype);
        return LiveProfiler.scriptOf(f == null ? "?" : f.replace('\\', '/')) + ":" + lc.prototype.name;
    }

    // The baseline waits a minute after OnGameStart, so handlers mods add as the game settles don't count as growth
    static volatile long baselineDue;

    static void gameStarted() {
        baselineDue = System.nanoTime() + 60_000_000_000L;
    }

    static void baselineTick() {
        if (System.nanoTime() < baselineDue) return;
        baselineDue = 0;
        takeBaseline();
    }

    /** Handler counts per event and mod, to compare with later. */
    static void takeBaseline() {
        HashMap<String, HashMap<String, Integer>> b = new HashMap<>();
        for (zombie.Lua.Event e : events()) {
            HashMap<String, Integer> byMod = new HashMap<>();
            for (se.krka.kahlua.vm.LuaClosure c : new ArrayList<>(e.callbacks)) byMod.merge(modOf(c), 1, Integer::sum);
            b.put(e.name, byMod);
        }
        baseline = b;
        baselineAt = System.currentTimeMillis();
    }

    /**
     * Problems tab rows from here. PD duplicate: event, mod, script, times, same closure (1) or same function in new
     * closures (0). PG growth: event, at start, now, minutes, mod that added most, how many it added. PS storm: event,
     * most in one frame, seconds since, frames over the limit.
     */
    static void rows(StringBuilder sb) {
        List<zombie.Lua.Event> evs = events();
        for (zombie.Lua.Event e : evs) {
            ArrayList<se.krka.kahlua.vm.LuaClosure> cbs = new ArrayList<>(e.callbacks);
            if (cbs.size() < 2) continue;
            IdentityHashMap<Object, int[]> byClosure = new IdentityHashMap<>(), byProto = new IdentityHashMap<>();
            IdentityHashMap<Object, se.krka.kahlua.vm.LuaClosure> example = new IdentityHashMap<>();
            for (se.krka.kahlua.vm.LuaClosure c : cbs) {
                byClosure.computeIfAbsent(c, k -> new int[1])[0]++;
                if (c.prototype != null) {
                    byProto.computeIfAbsent(c.prototype, k -> new int[1])[0]++;
                    example.putIfAbsent(c.prototype, c);
                }
            }
            IdentityHashMap<Object, Boolean> reported = new IdentityHashMap<>();
            for (Map.Entry<Object, int[]> x : byClosure.entrySet()) {
                if (x.getValue()[0] < 2) continue;
                se.krka.kahlua.vm.LuaClosure c = (se.krka.kahlua.vm.LuaClosure) x.getKey();
                reported.put(c.prototype, Boolean.TRUE);
                sb.append("PD\t").append(LiveProfiler.clean(e.name)).append('\t').append(LiveProfiler.clean(modOf(c))).append('\t')
                    .append(LiveProfiler.clean(scriptOf(c))).append('\t').append(x.getValue()[0]).append("\t1\n");
            }
            for (Map.Entry<Object, int[]> x : byProto.entrySet()) {
                // Several closures of one function can be on purpose (one per object); many of them rarely are
                if (x.getValue()[0] < 3 || reported.containsKey(x.getKey())) continue;
                se.krka.kahlua.vm.LuaClosure c = example.get(x.getKey());
                sb.append("PD\t").append(LiveProfiler.clean(e.name)).append('\t').append(LiveProfiler.clean(modOf(c))).append('\t')
                    .append(LiveProfiler.clean(scriptOf(c))).append('\t').append(x.getValue()[0]).append("\t0\n");
            }
        }
        HashMap<String, HashMap<String, Integer>> b = baseline;
        if (b != null) {
            long minutes = (System.currentTimeMillis() - baselineAt) / 60000;
            for (zombie.Lua.Event e : evs) {
                HashMap<String, Integer> was = b.get(e.name);
                int before = 0;
                if (was != null) for (int v : was.values()) before += v;
                int now = e.callbacks.size();
                if (now - before < 20) continue;
                HashMap<String, Integer> byMod = new HashMap<>();
                for (se.krka.kahlua.vm.LuaClosure c : new ArrayList<>(e.callbacks)) byMod.merge(modOf(c), 1, Integer::sum);
                String topMod = "?";
                int topAdded = 0;
                for (Map.Entry<String, Integer> m : byMod.entrySet()) {
                    int added = m.getValue() - (was == null ? 0 : was.getOrDefault(m.getKey(), 0));
                    if (added > topAdded) {
                        topAdded = added;
                        topMod = m.getKey();
                    }
                }
                sb.append("PG\t").append(LiveProfiler.clean(e.name)).append('\t').append(before).append('\t').append(now).append('\t')
                    .append(minutes).append('\t').append(LiveProfiler.clean(topMod)).append('\t').append(topAdded).append('\n');
            }
        }
        long nowMs = System.currentTimeMillis();
        for (Map.Entry<String, long[]> s : storms.entrySet()) {
            long[] a = s.getValue();
            sb.append("PS\t").append(LiveProfiler.clean(s.getKey())).append('\t').append(a[0]).append('\t').append((nowMs - a[1]) / 1000)
                .append('\t').append(a[2]).append('\n');
        }
    }

    static void reset() {
        storms.clear();
    }
}
