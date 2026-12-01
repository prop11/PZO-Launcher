package com.pzoptimizer;

/**
 * Bumped by patched KahluaTableImpl writes to a table LuaLookupCache depends on. Its own class with no imports, because
 * KahluaTableImpl calls it from the moment it exists.
 */
public final class LuaLookupEpoch {
    public static int value;

    private LuaLookupEpoch() {}

    public static void bump() {
        value++;
    }
}
