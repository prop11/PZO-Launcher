package com.pzoptimizer;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import se.krka.kahlua.j2se.KahluaTableImpl;

/**
 * Inline caches for compiled Lua (JVM_LuaInlineCache): GETGLOBAL, and GETTABLE / SELF with a constant key.
 *
 * A Kahlua table read is a HashMap lookup in the table's delegate map: hash, bucket, node, key compare. Each read site
 * of a compiled function keeps the HashMap node it found last, with the map and the map's modCount at the time. While
 * the same table comes back with the same modCount the node is still that key's node (adding or removing a key, a
 * rehash, clear: every structural change bumps modCount), and its value is read fresh, so a changed value is seen at
 * once, even when Java code writes the delegate map directly. Only a plain hit is answered here: a missing key, a
 * null value, a reload table, debug mode (read breakpoints) or a map that isn't a plain HashMap / insertion-ordered
 * LinkedHashMap returns null and the compiled code runs the interpreter's own tableget. A site that keeps seeing other
 * tables (self.x over many objects) stops filling after a while.
 *
 * Needs java.util opened to this module for HashMap's node and modCount; without it nothing is cached.
 */
public final class LuaInlineCache {

    public static volatile boolean active = true;

    // Game thread in practice; read for the log line
    static long hits, fills, offSites;

    private LuaInlineCache() {}

    /** One per read site, a static field of the compiled function's class. */
    public static final class Site {
        Entry e;
        int fills, hits;
        boolean off;

        public Site() {}
    }

    private record Entry(Map<Object, Object> map, Object key, Object node, int mod) {}

    private static final class Access {
        static final boolean READY;
        static final MethodHandle GET_NODE;
        static final VarHandle MOD, VALUE, ACCESS_ORDER, RELOAD;

        static {
            MethodHandle getNode = null;
            VarHandle mod = null, value = null, accessOrder = null, reload = null;
            boolean ok = false;
            try {
                openJavaUtil();
                MethodHandles.Lookup hm = MethodHandles.privateLookupIn(HashMap.class, MethodHandles.lookup());
                Class<?> node = Class.forName("java.util.HashMap$Node");
                getNode = hm.findVirtual(HashMap.class, "getNode", MethodType.methodType(node, Object.class))
                    .asType(MethodType.methodType(Object.class, HashMap.class, Object.class));
                mod = hm.findVarHandle(HashMap.class, "modCount", int.class);
                value = MethodHandles.privateLookupIn(node, MethodHandles.lookup()).findVarHandle(node, "value", Object.class);
                accessOrder = MethodHandles.privateLookupIn(LinkedHashMap.class, MethodHandles.lookup())
                    .findVarHandle(LinkedHashMap.class, "accessOrder", boolean.class);
                reload = MethodHandles.privateLookupIn(KahluaTableImpl.class, MethodHandles.lookup())
                    .findVarHandle(KahluaTableImpl.class, "reloadReplace", se.krka.kahlua.vm.KahluaTable.class);
                ok = true;
            } catch (Throwable t) {
                PZOLogger.warn("[LuaInlineCache] Stood down, compiled Lua reads tables the usual way: " + t);
            }
            GET_NODE = getNode;
            MOD = mod;
            VALUE = value;
            ACCESS_ORDER = accessOrder;
            RELOAD = reload;
            READY = ok;
        }

        private static void openJavaUtil() {
            Module util = HashMap.class.getModule(), me = LuaInlineCache.class.getModule();
            if (util.isOpen("java.util", me)) return;
            Instrumentation inst = PZOptimAgent.getInstrumentation();
            if (inst == null) return;
            inst.redefineModule(util, Set.of(), Map.of(), Map.of("java.util", Set.of(me)), Set.of(), Map.of());
        }
    }

    /** table[key] when this site can answer it exactly as tableget would; null means "ask tableget". */
    public static Object get(Object table, Object key, Site s) {
        if (!active || table == null || table.getClass() != KahluaTableImpl.class || key == null || zombie.core.Core.debug || !Access.READY) return null;
        KahluaTableImpl t = (KahluaTableImpl) table;
        Map<Object, Object> d = t.delegate;
        try {
            if (Access.RELOAD.get(t) != null) return null;
            Entry e = s.e;
            if (e != null && e.map == d && e.key == key && (int) Access.MOD.get((HashMap<?, ?>) d) == e.mod) {
                Object v = Access.VALUE.get(e.node);
                if (v != null) {
                    if (s.hits < 1 << 30) s.hits++;
                    hits++;
                    return v;
                }
            }
            // A site over many tables: the one map read rawget would do, so it costs no more than stock
            if (s.off) {
                Class<?> type = d.getClass();
                return type == HashMap.class || (type == LinkedHashMap.class && !(boolean) Access.ACCESS_ORDER.get(d))
                    ? d.get(key) : null;
            }
            return fill(d, key, s);
        } catch (Throwable x) {
            return null;
        }
    }

    private static Object fill(Map<Object, Object> d, Object key, Site s) throws Throwable {
        if (key == null) return null;
        Class<?> dc = d.getClass();
        if (dc != HashMap.class && dc != LinkedHashMap.class) return null;
        if (dc == LinkedHashMap.class && (boolean) Access.ACCESS_ORDER.get((LinkedHashMap<?, ?>) d)) return null;
        HashMap<?, ?> hm = (HashMap<?, ?>) d;
        int mod = (int) Access.MOD.get(hm);
        Object node = (Object) Access.GET_NODE.invokeExact(hm, key);
        if (node == null) return null;
        Object v = Access.VALUE.get(node);
        if (v == null) return null;
        // Mostly other tables or keys changing under it: plain lookups from here on
        if (s.fills < 1 << 30) s.fills++;
        if (s.fills > 64 && s.hits < s.fills * 2) {
            s.off = true;
            s.e = null;
            offSites++;
            return v;
        }
        s.e = new Entry(d, key, node, mod);
        fills++;
        return v;
    }

    static boolean ready() {
        return Access.READY;
    }

    public static String report() {
        return "hits " + hits + ", fills " + fills + ", sites given up " + offSites;
    }
}
