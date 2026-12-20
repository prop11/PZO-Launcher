package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import gnu.trove.map.hash.TObjectIntHashMap;

/**
 * Model.modelDrawCounts, cleared by SpriteRenderer$RingBuffer.render after every flush. Trove's clear wipes the whole
 * table, and the table never shrinks, so once it has grown its clear costs the same on every flush: 4.7% of the render
 * thread in the Ahri bench. I skip the clear when nothing was counted, and shrink the table when it holds far more
 * room than the busiest flush of the last few seconds needs. The counts themselves don't change.
 */
public final class ModelDrawCounts {

    private static final int WINDOW = 1024;
    private static int peak, calls;

    private ModelDrawCounts() {}

    /** Replaces Model.modelDrawCounts.clear() in RingBuffer.render. Render thread. */
    public static void clear(TObjectIntHashMap<?> map) {
        int n = map.size();
        if (n == 0) return;
        if (n > peak) peak = n;
        if (++calls >= WINDOW) {
            calls = 0;
            // Only from a busy flush, so the table is rebuilt about the size the next busy one needs
            if (n * 2 >= peak && map.capacity() > 8 * peak + 64) map.compact();
            peak = 0;
        }
        map.clear();
    }

    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "render", "()V");
        if (m == null) return false;
        return AsmSupport.redirectCalls(m, "gnu/trove/map/hash/TObjectIntHashMap", "clear", "()V",
            "com/pzoptimizer/ModelDrawCounts", "clear", "(Lgnu/trove/map/hash/TObjectIntHashMap;)V") == 1;
    }
}
