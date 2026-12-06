package com.pzoptimizer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import zombie.iso.IsoGridSquare;

/**
 * The patched renderOneLevel_Translucent verifies, and TranslucentSort's clear/contains/sort build the same list in the
 * same order as stock's clear/contains/comparingInt sort: duplicates across the three source lists, equal keys, keys
 * that overflow int, lists past the short-scan size, and one list reused level after level (as tempSquares is).
 */
public final class TSortCheck {

    public static void main(String[] args) throws Exception {
        int bad = 0;
        try {
            Class.forName(TranslucentSortPatch.OWNER.replace('/', '.'), true, TSortCheck.class.getClassLoader());
        } catch (VerifyError | ClassFormatError e) {
            System.out.println("FAIL patched FBORenderCell does not verify: " + e);
            bad++;
        } catch (Throwable t) {
            // Static init may need a running game; verification already happened by then
            if (t instanceof ExceptionInInitializerError || t instanceof NoClassDefFoundError) {
                System.out.println("note FBORenderCell init: " + t);
            } else throw t;
        }
        boolean ok = TSortAgent.failure == null && TSortAgent.patched == 3;
        System.out.println((ok ? "ok   " : "FAIL ") + "renderOneLevel_Translucent patched, which=" + TSortAgent.patched
            + (TSortAgent.failure == null ? "" : " (" + TSortAgent.failure + ")"));
        if (!ok) bad++;

        sun.misc.Unsafe u = unsafe();
        Random r = new Random(5);
        IsoGridSquare[] pool = new IsoGridSquare[900];
        for (int i = 0; i < pool.length; i++) {
            IsoGridSquare s = (IsoGridSquare) u.allocateInstance(IsoGridSquare.class);
            // Few distinct coordinates so equal keys are common
            s.x = r.nextInt(40) - 5;
            s.y = r.nextInt(40) - 5;
            pool[i] = s;
        }
        ArrayList<IsoGridSquare> mine = new ArrayList<>(), stock = new ArrayList<>();
        long cases = 0, wrong = 0;
        for (int step = 0; step < 6000; step++) {
            List<IsoGridSquare> items = pick(r, pool), outlines = pick(r, pool), objects = pick(r, pool);
            int worldRight = switch (r.nextInt(4)) {
                case 0 -> 256 * (1 + r.nextInt(80));
                case 1 -> 1;
                case 2 -> Integer.MAX_VALUE / 7;
                default -> 0x40000000;
            };
            TranslucentSort.active = r.nextInt(20) != 0;
            build(stock, items, outlines, objects, worldRight, false);
            build(mine, items, outlines, objects, worldRight, true);
            cases++;
            if (stock.size() != mine.size()) {
                wrong++;
            } else {
                for (int i = 0; i < stock.size(); i++) {
                    if (stock.get(i) != mine.get(i)) {
                        wrong++;
                        break;
                    }
                }
            }
        }
        TranslucentSort.active = true;
        System.out.println((wrong == 0 ? "ok   " : "FAIL ") + cases + " levels, " + wrong + " lists different from stock");
        if (wrong != 0) bad++;
        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }

    static void build(ArrayList<IsoGridSquare> sorted, List<IsoGridSquare> items, List<IsoGridSquare> outlines,
                      List<IsoGridSquare> objects, int worldRight, boolean patched) {
        if (patched) TranslucentSort.clear(sorted); else sorted.clear();
        sorted.addAll(items);
        for (IsoGridSquare s : outlines) {
            if (!(patched ? TranslucentSort.contains(sorted, s) : sorted.contains(s))) sorted.add(s);
        }
        for (IsoGridSquare s : objects) {
            if (!(patched ? TranslucentSort.contains(sorted, s) : sorted.contains(s))) sorted.add(s);
        }
        if (patched) TranslucentSort.sort(sorted, worldRight);
        else sorted.sort(Comparator.comparingInt(o -> o.x + o.y * worldRight));
    }

    static List<IsoGridSquare> pick(Random r, IsoGridSquare[] pool) {
        int n = switch (r.nextInt(4)) {
            case 0 -> r.nextInt(4);
            case 1 -> r.nextInt(20);
            case 2 -> r.nextInt(120);
            default -> r.nextInt(600);
        };
        List<IsoGridSquare> l = new ArrayList<>();
        int span = 1 + r.nextInt(pool.length);
        for (int i = 0; i < n; i++) l.add(pool[r.nextInt(span)]);
        return l;
    }

    static sun.misc.Unsafe unsafe() throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (sun.misc.Unsafe) f.get(null);
    }
}
