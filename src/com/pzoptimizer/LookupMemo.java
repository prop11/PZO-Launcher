package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import sun.misc.Unsafe;
import zombie.iso.IsoObject;

public final class LookupMemo {
    static final String FIELD = "pzo$lookupMemo";
    private static final int BONE_MAPS = 16;
    private static final ThreadLocal<LookupMemo[]> BONES = ThreadLocal.withInitial(() -> new LookupMemo[BONE_MAPS]);

    private final HashMap<?, ?> map;
    private final int version;
    private final Map.Entry<?, ?>[] entries;

    private LookupMemo(HashMap<?, ?> map, int version, Map.Entry<?, ?>[] entries) {
        this.map = map;
        this.version = version;
        this.entries = entries;
    }

    public static int boneIndex(HashMap<String, Integer> map, String name, int fallback) {
        if (map == null) return fallback;
        if (canMemo(map, 256)) {
            var memos = BONES.get();
            int slot = System.identityHashCode(map) & (BONE_MAPS - 1);
            var memo = memos[slot];
            int version = MapVersion.get(map);
            if (!matches(memo, map, version)) memos[slot] = memo = capture(map, version);
            if (memo != null && memo.entries != null) {
                var entry = memo.entry(name);
                return entry == null ? fallback : (Integer) entry.getValue();
            }
        }
        if (map.getClass() != HashMap.class) return map.containsKey(name) ? map.get(name) : fallback;
        Integer value = map.get(name);
        return value != null ? value : map.containsKey(name) ? map.get(name) : fallback;
    }

    public static Object component(HashMap<?, ?> map, Object key, Object owner) {
        var memo = owner instanceof IsoObject ? forOwner(map, owner, EcsField.HANDLE, 8) : null;
        return memo == null || memo.entries == null ? map.get(key) : memo.value(key, null);
    }

    public static Object shaderParameter(HashMap<Object, Object> map, Object key, Object fallback, Object owner) {
        var memo = forOwner(map, owner, ShaderField.HANDLE, 64);
        return memo == null || memo.entries == null ? map.getOrDefault(key, fallback) : memo.value(key, fallback);
    }

    private static LookupMemo forOwner(HashMap<?, ?> map, Object owner, VarHandle field, int limit) {
        if (field == null || !canMemo(map, limit)) return null;
        var memo = (LookupMemo) field.getVolatile(owner);
        int version = MapVersion.get(map);
        if (matches(memo, map, version)) return memo;
        var updated = capture(map, version);
        if (updated != null) field.compareAndSet(owner, memo, updated);
        return updated;
    }

    private static boolean canMemo(HashMap<?, ?> map, int limit) {
        return map.getClass() == HashMap.class && !map.isEmpty() && map.size() <= limit && MapVersion.OFFSET >= 0;
    }

    private static boolean matches(LookupMemo memo, HashMap<?, ?> map, int version) {
        return memo != null && memo.map == map && memo.version == version;
    }

    private static LookupMemo capture(HashMap<?, ?> map, int version) {
        int capacity = Integer.highestOneBit(Math.max(1, map.size())) * 4;
        var entries = new Map.Entry<?, ?>[capacity];
        try {
            for (var entry : map.entrySet()) {
                // I use live entries so replacing a value stays visible without rebuilding.
                if (!entry.getClass().getName().equals("java.util.HashMap$Node")) {
                    return new LookupMemo(map, version, null);
                }
                entries[index(entries, entry.getKey())] = entry;
            }
        } catch (ConcurrentModificationException changed) {
            return null;
        }
        return MapVersion.get(map) == version ? new LookupMemo(map, version, entries) : null;
    }

    private static int index(Map.Entry<?, ?>[] entries, Object key) {
        int hash = key == null ? 0 : key.hashCode();
        int mask = entries.length - 1;
        int slot = (hash ^ (hash >>> 16)) & mask;
        for (var entry = entries[slot]; entry != null && !Objects.equals(key, entry.getKey()); entry = entries[slot]) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private Map.Entry<?, ?> entry(Object key) {
        return entries[index(entries, key)];
    }

    private Object value(Object key, Object fallback) {
        var entry = entry(key);
        return entry == null ? fallback : entry.getValue();
    }

    private static VarHandle bind(String owner) {
        try {
            var type = Class.forName(owner, false, LookupMemo.class.getClassLoader());
            return MethodHandles.lookup().findVarHandle(type, FIELD, LookupMemo.class);
        } catch (ReflectiveOperationException | LinkageError absent) {
            return null;
        }
    }

    private static final class EcsField {
        static final VarHandle HANDLE = bind("zombie.iso.IsoObject");
    }

    private static final class ShaderField {
        static final VarHandle HANDLE = bind("zombie.core.rendering.ShaderPropertyBlock");
    }

    private static final class MapVersion {
        static final Unsafe UNSAFE = bindUnsafe();
        static final long OFFSET = bindOffset();

        static int get(HashMap<?, ?> map) {
            return UNSAFE.getInt(map, OFFSET);
        }

        private static Unsafe bindUnsafe() {
            try {
                var field = Unsafe.class.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                return (Unsafe) field.get(null);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return null;
            }
        }

        private static long bindOffset() {
            try {
                return UNSAFE == null ? -1 : UNSAFE.objectFieldOffset(HashMap.class.getDeclaredField("modCount"));
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return -1;
            }
        }
    }
}
