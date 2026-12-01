package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;

/**
 * obj:getX() on a Java object starts with a lookup: the class's metatable (a per-thread map), its __index table, the
 * name in that table, and up the superclass index tables through their metatables when it isn't there. Four or more
 * hash lookups for every call, and the answer for one class and name almost never changes.
 *
 * Here that walk is done once per (thread, class, name) exactly as KahluaThread.tableget does it, and the answer is
 * kept. Every table the walk read (each table, its metatable chain and any reload table it forwards to) is marked
 * watched, and any write to a watched table (rawset, setMetatable, wipe, a reload redirect) bumps LuaLookupEpoch, which
 * drops every kept answer. So a mod that patches a Java class's methods from Lua sees its change at once. Walks that
 * end in an __index function, a non-table, an error or anything that isn't a plain KahluaTableImpl aren't kept and
 * run Kahlua's own code. Off in debug mode, where reads can hit data breakpoints.
 */
public final class LuaLookupCache {
    public static final Object MISS = new Object();
    public static volatile boolean active = true;

    // Game thread in practice, read for the log line
    static long hits, fills, refused;

    private static final int SIZE = 4096, MASK = SIZE - 1;

    // One object per slot, so a reader never sees half of another thread's write
    private record Entry(Object thread, Class<?> cls, String key, Object value, int epoch) {}

    private static final Entry[] slots = new Entry[SIZE];

    private static volatile int state; // 0 unknown, 1 ready, -1 off

    private static final class Fields {
        static final VarHandle WATCHED;

        static {
            try {
                WATCHED = MethodHandles.privateLookupIn(KahluaTableImpl.class, MethodHandles.lookup())
                    .findVarHandle(KahluaTableImpl.class, "pzoWatched", boolean.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("KahluaTableImpl has no watched flag", e);
            }
        }
    }

    private LuaLookupCache() {}

    private static boolean ready() {
        int s = state;
        if (s != 0) return s > 0;
        synchronized (LuaLookupCache.class) {
            if (state == 0) {
                try {
                    Object probe = Fields.WATCHED;
                    state = 1;
                } catch (Throwable t) {
                    // KahluaTableImpl loaded before the patch: no write bumps the epoch, so nothing may be kept
                    state = -1;
                    PZOLogger.warn("[LuaLookupCache] Stood down, Java method lookups stay stock: " + t);
                }
            }
            return state > 0;
        }
    }

    /** Start of KahluaThread.tableget. */
    public static Object get(Object thread, Object obj, Object key) {
        if (!active || obj == null || obj instanceof KahluaTable || !(key instanceof String name)) return MISS;
        if (zombie.core.Core.debug || !ready()) return MISS;
        Class<?> cls = obj.getClass();
        int at = (cls.hashCode() * 0x9E3779B1 + name.hashCode()) & MASK;
        Entry e = slots[at];
        if (e != null && e.cls == cls && e.thread == thread && e.epoch == LuaLookupEpoch.value && name.equals(e.key)) {
            hits++;
            return e.value;
        }
        return fill((KahluaThread) thread, obj, cls, name, at);
    }

    // KahluaThread.tableget from a non-table object, step for step; MISS whenever stock has to decide
    private static Object fill(KahluaThread thread, Object obj, Class<?> cls, String key, int at) {
        int epoch = LuaLookupEpoch.value;
        Object meta = thread.getmetatable(obj, true);
        if (!(meta instanceof KahluaTable metaTable)) return miss();
        Object cur = metaTable.rawget("__index");
        if (cur == null || cur instanceof JavaFunction || cur instanceof LuaClosure) return miss();
        Object[] deps = new Object[8];
        int n = 0;
        deps[n++] = metaTable;
        Object result = MISS;
        // tableget allows 100 steps and the object itself took the first
        for (int i = 99; i > 0; i--) {
            if (!(cur instanceof KahluaTable t)) return miss();
            if (n == deps.length) deps = java.util.Arrays.copyOf(deps, n * 2);
            deps[n++] = t;
            Object res = t.rawget(key);
            if (res != null) {
                result = res;
                break;
            }
            KahluaTable m = t.getMetatable();
            Object next = m == null ? null : m.rawget("__index");
            if (m != null) {
                if (n == deps.length) deps = java.util.Arrays.copyOf(deps, n * 2);
                deps[n++] = m;
            }
            if (next == null) {
                result = null;
                break;
            }
            if (next instanceof JavaFunction || next instanceof LuaClosure) return miss();
            cur = next;
        }
        if (result == MISS) return miss();
        for (int i = 0; i < n; i++) {
            if (!watch(deps[i])) return result;
        }
        // A write during the walk can only come from another thread; the old epoch keeps the entry from being used then
        slots[at] = new Entry(thread, cls, key, result, epoch);
        fills++;
        return result;
    }

    private static Object miss() {
        refused++;
        return MISS;
    }

    // The table, the tables its rawget falls back to (its metatable chain) and any reload table it forwards to
    private static boolean watch(Object o) {
        for (int depth = 0; o != null; depth++) {
            if (depth > 32 || !(o instanceof KahluaTableImpl t)) return false;
            Fields.WATCHED.set(t, true);
            KahluaTableImpl reload;
            try {
                reload = t.getRewriteTable();
            } catch (ClassCastException e) {
                return false;
            }
            if (reload != null && !watch(reload)) return false;
            o = t.getMetatable();
        }
        return true;
    }

    public static String report() {
        return "hits " + hits + ", kept " + fills + ", left to Kahlua " + refused + ", epoch " + LuaLookupEpoch.value;
    }
}
