package com.pzoptimizer;

import java.util.HashMap;
import java.util.Locale;

/**
 * JVM_ItemParamSwitch. Item.DoParam tests each item script line against about 360 names with equalsIgnoreCase, one
 * after another, and boot reads every line of every item. A map from the lower-cased name to the test that would have
 * matched first lets DoParam jump straight to it. Names the map doesn't know (and any odd case-folding the map can't
 * mirror) run the stock chain as before, so the result is always the stock one.
 */
public final class ItemParamSwitch {
    static volatile String[] keys;
    private static volatile HashMap<String, Integer> index;

    private ItemParamSwitch() {}

    public static int index(String param) {
        if (param == null) return -1;
        HashMap<String, Integer> map = index;
        if (map == null) {
            String[] k = keys;
            if (k == null) return -1;
            map = new HashMap<>(k.length * 2);
            for (int i = 0; i < k.length; i++) map.putIfAbsent(k[i], i);
            index = map;
        }
        String trimmed = param.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("!")) return -1;
        Integer a = map.get(lower);
        // Tests on the untrimmed name (marked with a leading "!", which no item name has) only match a name with no spaces around it
        Integer b = trimmed.length() == param.length() ? map.get("!" + lower) : null;
        if (a == null) return b == null ? -1 : b;
        return b == null ? a : Math.min(a, b);
    }
}
