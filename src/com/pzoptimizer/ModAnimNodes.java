package com.pzoptimizer;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Which mod an animation node came from, for the settings screen's per-mod lists on the animation features.
 *
 * Every node is an AnimNodeAsset loaded from its file's absolute path, so the asset table gives node -> path, and a
 * mod's nodes are the ones under its "/mods/<folder>/" (the same tokens the other per-mod lists send). Game thread
 * only. No game type is touched until the first lookup.
 */
public final class ModAnimNodes {

    /** One list: path tokens, and a generation that changes whenever the list does. */
    public static final class List_ {
        volatile String[] tokens = new String[0];
        volatile int gen;

        public boolean isEmpty() {
            return tokens.length == 0;
        }

        public int gen() {
            return gen;
        }

        void set(String joined) {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            if (joined != null) {
                for (String p : joined.split(";")) {
                    String t = p.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
                    if (!t.isEmpty()) out.add(t);
                }
            }
            tokens = out.toArray(new String[0]);
            gen++;
        }
    }

    // "Skip Other Mods' Animations" (AnimConditionMemo) and distant animation skipping (AnimSkipExempt)
    public static final List_ MEMO = new List_(), SKIP = new List_();

    private static Map<Object, String> paths = new IdentityHashMap<>();
    private static int tableSize = -1;

    private ModAnimNodes() {}

    /** ModApi "animMemoExempt": path tokens joined with ';'. */
    static void setMemoExempt(String joined) {
        MEMO.set(joined);
    }

    /** ModApi "animSkipExempt": path tokens joined with ';'. */
    static void setSkipExempt(String joined) {
        SKIP.set(joined);
        AnimSkipExempt.listChanged();
    }

    // Rebuilt when nodes were loaded or unloaded since the last look
    private static Map<Object, String> paths() {
        var table = zombie.core.skinnedmodel.advancedanimation.AnimNodeAssetManager.instance.getAssetTable();
        if (table.size() == tableSize) return paths;
        Map<Object, String> m = new IdentityHashMap<>(table.size() * 2);
        table.forEach((path, asset) -> {
            if (asset instanceof zombie.core.skinnedmodel.advancedanimation.AnimNodeAsset a && a.animNode != null && path != null) {
                m.put(a.animNode, path.replace('\\', '/').toLowerCase(Locale.ROOT));
            }
        });
        paths = m;
        tableSize = table.size();
        return m;
    }

    /** True when the node's file is under one of the list's mods. */
    public static boolean from(List_ list, Object node) {
        String[] tokens = list.tokens;
        if (tokens.length == 0 || node == null) return false;
        String p = paths().get(node);
        if (p == null) return false;
        for (String t : tokens) {
            if (p.contains(t)) return true;
        }
        return false;
    }

    /** True when any of the nodes is from one of the list's mods. */
    public static boolean anyFrom(List_ list, List<?> nodes) {
        if (list.tokens.length == 0) return false;
        for (Object n : nodes) {
            if (from(list, n)) return true;
        }
        return false;
    }
}
