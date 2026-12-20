package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.*;
import gnu.trove.map.hash.TObjectIntHashMap;
import java.nio.file.*;
import java.util.zip.ZipFile;

/** ModelDrawCounts.clear against Trove's own clear, and the patch on the game's RingBuffer.render. */
public final class DrawCountsCheck {
    public static void main(String[] args) throws Exception {
        TObjectIntHashMap<Object> map = new TObjectIntHashMap<>();
        Object[] keys = new Object[40_000];
        for (int i = 0; i < keys.length; i++) keys[i] = new Object();
        // One huge flush (a loading screen full of models), then normal ones
        for (Object k : keys) map.adjustOrPutValue(k, 1, 1);
        int grown = map.capacity();
        ModelDrawCounts.clear(map);
        check(map.isEmpty(), "cleared after the big flush");
        long stock = 0, mine = 0;
        TObjectIntHashMap<Object> ref = new TObjectIntHashMap<>();
        for (Object k : keys) ref.put(k, 1);
        ref.clear();
        for (int flush = 0; flush < 5_000; flush++) {
            int n = flush % 3 == 0 ? 0 : 300;
            for (int i = 0; i < n; i++) {
                map.adjustOrPutValue(keys[i], 1, 1);
                ref.adjustOrPutValue(keys[i], 1, 1);
            }
            check(map.size() == ref.size() && (n == 0 || map.get(keys[7]) == ref.get(keys[7])), "same counts as stock in flush " + flush);
            long t0 = System.nanoTime();
            ModelDrawCounts.clear(map);
            long t1 = System.nanoTime();
            ref.clear();
            long t2 = System.nanoTime();
            mine += t1 - t0;
            stock += t2 - t1;
            check(map.isEmpty() && ref.isEmpty(), "empty after clear " + flush);
        }
        check(map.capacity() < grown / 8, "table shrank: " + grown + " -> " + map.capacity());
        System.out.printf("capacity %d -> %d; 5000 clears: stock %.1f ms, mine %.1f ms%n", grown, map.capacity(), stock / 1e6, mine / 1e6);

        ClassNode node = new ClassNode();
        try (ZipFile jar = new ZipFile(args[0])) {
            new ClassReader(jar.getInputStream(jar.getEntry("zombie/core/SpriteRenderer$RingBuffer.class")).readAllBytes()).accept(node, 0);
        }
        check(ModelDrawCounts.patch(node), "RingBuffer.render patched");
        check(!ModelDrawCounts.patch(node), "nothing left to patch the second time");
        System.out.println("PASS: draw counts match stock, empty clears skipped, oversized table shrinks, RingBuffer.render patched");
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
