package com.pzoptimizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import zombie.iso.IsoGridSquare;

/**
 * Same results as stock renderOneLevel_Translucent's dedupe and sort (see TranslucentSortPatch), cheaper.
 *
 * Sort: stock sorts by x + y * worldRight with TimSort, which is stable. Here each square gets the long
 * (key << 32 | position) and the longs go through a primitive sort, so equal keys keep their order just the same.
 *
 * Dedupe: IsoGridSquare is final and has no equals, so contains is an identity test; an identity set over the list
 * answers it. The set follows the list as it grows and is reset whenever the method clears the list. Slots carry a
 * generation number so a reset costs nothing (IdentityHashMap.clear wipes its whole table, which lost to the plain
 * scan below about 90 squares).
 */
public final class TranslucentSort {

    public static volatile boolean active = true;

    // Game thread only (the translucent pass)
    private static long[] keys = new long[512];
    private static IsoGridSquare[] tmp = new IsoGridSquare[512];
    private static Object[] slots = new Object[256];
    private static int[] slotGen = new int[256];
    private static int gen = 1;
    private static ArrayList<?> seenList;
    private static int seenCount;

    private TranslucentSort() {}

    public static void clear(ArrayList<?> list) {
        list.clear();
        seenList = null;
    }

    public static boolean contains(ArrayList<?> list, Object o) {
        int n = list.size();
        // Short lists scan faster than they hash
        if (!active || n <= 32) {
            return list.contains(o);
        }
        if (seenList != list || n < seenCount) {
            reset(n);
            seenList = list;
            seenCount = 0;
        }
        if (n * 2 > slots.length) {
            reset(n);
            seenCount = 0;
        }
        for (; seenCount < n; seenCount++) add(list.get(seenCount));
        return has(o);
    }

    private static void reset(int n) {
        if (n * 2 > slots.length) {
            int cap = slots.length;
            while (cap < n * 4) cap <<= 1;
            slots = new Object[cap];
            slotGen = new int[cap];
            gen = 1;
            return;
        }
        if (++gen == 0) {
            java.util.Arrays.fill(slotGen, 0);
            java.util.Arrays.fill(slots, null);
            gen = 1;
        }
    }

    private static int slot(Object o) {
        int h = System.identityHashCode(o) * 0x9E3779B9;
        return (h ^ (h >>> 16)) & (slots.length - 1);
    }

    private static void add(Object o) {
        int m = slots.length - 1;
        for (int i = slot(o); ; i = (i + 1) & m) {
            if (slotGen[i] != gen) {
                slotGen[i] = gen;
                slots[i] = o;
                return;
            }
            if (slots[i] == o) return;
        }
    }

    private static boolean has(Object o) {
        int m = slots.length - 1;
        for (int i = slot(o); ; i = (i + 1) & m) {
            if (slotGen[i] != gen) return false;
            if (slots[i] == o) return true;
        }
    }

    public static void sort(ArrayList<IsoGridSquare> list, int worldRight) {
        seenList = null;
        int n = list.size();
        if (!active) {
            list.sort(Comparator.comparingInt(o -> o.x + o.y * worldRight));
            return;
        }
        if (n < 2) return;
        if (keys.length < n) {
            keys = new long[Math.max(n, keys.length * 2)];
            tmp = new IsoGridSquare[keys.length];
        }
        long[] k = keys;
        boolean ordered = true;
        long prev = Long.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            IsoGridSquare sq = list.get(i);
            long v = ((long) (sq.x + sq.y * worldRight) << 32) | i;
            k[i] = v;
            if (v < prev) ordered = false;
            prev = v;
        }
        if (ordered) return;
        Arrays.sort(k, 0, n);
        IsoGridSquare[] t = tmp;
        for (int i = 0; i < n; i++) t[i] = list.get((int) k[i]);
        for (int i = 0; i < n; i++) {
            list.set(i, t[i]);
            t[i] = null;
        }
    }
}
