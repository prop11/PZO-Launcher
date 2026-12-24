package com.pzoptimizer;

import zombie.core.Core;
import zombie.core.opengl.VBORenderer;

/*
 * Step 3.2: consecutive plain trees (no stencil, not fading) share one VBORenderer flush instead of one each.
 *
 * Stock pushes each tree's model-view on the matrix stack and flushes right away, because the VBO runs read the stack
 * top when they start. A batched tree records its matrix as a push command in front of its runs and a pop after them,
 * so its runs still see their own matrix whenever the flush comes. Plain trees all set the same GL state (depth mask,
 * depth func, stencil off) and keep whatever blend came before, so a group drawn in one flush gets the state each tree
 * had. A stencil or fading tree flushes the group first, before it changes any state, and keeps the stock path.
 */
public final class AhriTreeBatch {
    private static final int MODEL_VIEW = 5888;
    // A tree is at most three quads; the rest covers run alignment
    private static final int TREE_VERTICES = 16;
    private static boolean open, pushed, announced;
    private static volatile boolean failed;
    static volatile long batched, flushesSaved;

    private AhriTreeBatch() {}

    /** Each tree, after its matrix is pushed and before it sets any GL state. */
    public static void treeReady(boolean stencil, boolean transparent, boolean windDeformed) {
        pushed = false;
        try {
            VBORenderer vbor = VBORenderer.getInstance();
            if (failed || stencil || transparent || windDeformed || AhriBenchSwitches.stockWorld || ViewpointStanddownGovernor.ownViewNow()) {
                close(vbor);
                return;
            }
            // Never let the buffer fill inside a tree, so a flush only ever lands between finished trees
            vbor.reserve(TREE_VERTICES);
            vbor.cmdPushAndLoadMatrix(MODEL_VIEW, Core.getInstance().modelViewMatrixStack.peek());
            pushed = true;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Batching plain trees into shared flushes");
            }
        } catch (Throwable t) {
            fail(t);
            throw t;
        }
    }

    /** Replaces the flush after the tree's textures. */
    public static void treeDone(VBORenderer vbor) {
        if (!pushed) {
            vbor.flush();
            return;
        }
        pushed = false;
        vbor.cmdPopMatrix(MODEL_VIEW);
        batched++;
        if (open) flushesSaved++;
        open = true;
    }

    /** End of FBORenderTrees.render(), before its projection is popped. */
    public static void endTrees() {
        close(VBORenderer.getInstance());
    }

    private static void close(VBORenderer vbor) {
        if (!open) return;
        open = false;
        vbor.flush();
        AhriGlState.invalidate();
    }

    private static void fail(Throwable t) {
        if (failed) return;
        failed = true;
        PZOLogger.warn("[Ahri] Tree batching off for this session: " + t);
    }

    static String diagnosticJson() {
        return "{\"batched\": " + batched + ", \"flushes_saved\": " + flushesSaved + ", \"failed\": " + failed + "}";
    }
}
