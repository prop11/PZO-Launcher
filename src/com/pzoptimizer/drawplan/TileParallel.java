package com.pzoptimizer.drawplan;

import com.pzoptimizer.AhriGame;
import com.pzoptimizer.ModDrawLists;
import java.util.Arrays;
import zombie.core.SpriteRenderer;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.fboRenderChunk.ObjectRenderInfo;

/**
 * Ahri Game step 3.5: parallel tile draw recording on FrameWorkers.
 *
 * Each Plan owns a reusable TileDrawBuffer (subclass of GenericSpriteRenderState).
 * After Plan.build() finishes a chunk on a worker thread, TileParallel.recordChunk()
 * materializes cached static translucent draws from TileReplay's immutable frame table
 * directly into the chunk's TileDrawBuffer.
 *
 * On the game thread, Hook.draw() validates that no ModDrawLists stretch is open and
 * that the square is neither blacked-out nor obscuring, then splices contiguous pre-recorded
 * runs into the populating SpriteRenderState in place via ModDrawLists.spliceRange().
 */
public final class TileParallel {
    private static final boolean PROP_ON = !"false".equalsIgnoreCase(System.getProperty("pzo.ahriTileParallel", "true"));

    public static volatile boolean enabled = PROP_ON;
    public static long workerChunksRecorded;
    public static long workerObjectsRecorded;
    public static long splicedRuns;
    public static long splicedObjects;
    public static long splicedDraws;
    public static long spliceSkippedModDraw;

    private TileParallel() {}

    /** Reusable per-chunk draw buffer recorded by FrameWorkers and spliced on the game thread. */
    static final class TileDrawBuffer extends GenericSpriteRenderState {
        TileDrawBuffer() {
            super(-1);
        }

        void resetForFrame() {
            // Only resets count; retains pooled TextureDraw slots swapped back from target.
            this.numSprites = 0;
            this.postRender.clear();
        }
    }

    static boolean canRecordOnWorkers() {
        return enabled && AhriGame.on() && TileReplay.isFrameActive() && !ModDrawLists.isOpen();
    }

    /**
     * Worker thread: materialize eligible cached object draws for a completed Plan into plan.drawBuf.
     * Touches only read-only world/TileReplay state and writes exclusively to plan's private arrays/buffer.
     */
    static void recordChunk(Plan plan, int player) {
        if (!canRecordOnWorkers() || player != 0 || plan.nObj == 0) return;

        plan.ensureDrawSlots(plan.nObj);
        TileDrawBuffer buf = plan.drawBuf;
        if (buf == null) {
            buf = plan.drawBuf = new TileDrawBuffer();
        }
        buf.resetForFrame();

        float shiftX = TileReplay.frameShiftX;
        float shiftY = TileReplay.frameShiftY;
        int recordedObjs = 0;

        for (int lev = 0; lev < plan.nLev && !Hook.cancel; lev++) {
            if (plan.kind[lev] != Plan.PLAN) continue;
            int sqFrom = plan.sqFrom[lev];
            int sqTo = plan.sqTo[lev];
            for (int si = sqFrom; si < sqTo && !Hook.cancel; si++) {
                Object sqObj = plan.sq[si];
                int objStart = plan.sqObj[si];
                int nTrans = plan.sqT[si];
                int nSE = plan.sqSE[si];
                int endTransSE = objStart + nTrans + nSE;

                for (int oi = objStart; oi < endTransSE; oi++) {
                    if (plan.tree[oi]) continue;
                    Object obj = plan.objs[oi];
                    if (obj == null || obj.getClass() != IsoObject.class) continue;
                    ObjectRenderInfo info = ((IsoObject) obj).getRenderInfo(0);
                    if (info == null || info.cutawayOutline) continue;

                    TileReplay.Entry entry = TileReplay.lookupReadOnly(obj, sqObj, info);
                    if (entry == null) continue;

                    int start = buf.numSprites;
                    int written = TileReplay.replayInto(entry, buf, shiftX, shiftY);
                    if (written > 0) {
                        plan.objBufStart[oi] = start;
                        plan.objBufCount[oi] = written;
                        plan.objBufEntry[oi] = entry;
                        recordedObjs++;
                    }
                }
            }
        }

        if (recordedObjs > 0) {
            plan.hasWorkerDraws = true;
            workerChunksRecorded++;
            workerObjectsRecorded += recordedObjs;
        }
    }

    /**
     * Game thread only: check if a square is eligible for splicing pre-recorded worker draws.
     */
    static boolean canSpliceSquare(Plan plan, Object sqRaw) {
        if (!enabled || !plan.hasWorkerDraws || !TileReplay.isFrameActive()) return false;
        if (ModDrawLists.isOpen()) {
            spliceSkippedModDraw++;
            return false;
        }
        if (!(sqRaw instanceof IsoGridSquare sq)) return false;
        if (TileReplay.frameCell != null && TileReplay.frameCell.renderWindowFrameOutline) return false;
        try {
            if (TileReplay.frameCell != null && TileReplay.frameCell.isBlackedOutBuildingSquare(sq)) return false;
        } catch (Throwable ignored) {
            return false;
        }
        return !isObscuringOnGameThread(sq);
    }

    private static boolean isObscuringOnGameThread(IsoGridSquare sq) {
        return TileReplay.isSquareObscuring(sq);
    }

    /**
     * Game thread only: splice a contiguous pre-recorded run of objects starting at startIdx up to endIdx.
     * Returns the number of objects consumed (0 if startIdx is not pre-recorded or cannot be spliced).
     */
    static int trySpliceRun(Plan plan, int startIdx, int endIdx, Object targetLayer, int player) throws Throwable {
        if (player != 0 || plan.drawBuf == null || !plan.hasWorkerDraws || !TileReplay.isFrameActive()) return 0;
        if (plan.objBufCount == null || plan.objBufCount[startIdx] <= 0) return 0;
        if (ModDrawLists.isOpen()) {
            spliceSkippedModDraw++;
            return 0;
        }

        GenericSpriteRenderState state = SpriteRenderer.instance.states.getPopulatingActiveState();
        if (state == null) return 0;

        int bufStart = plan.objBufStart[startIdx];
        int totalDraws = 0;
        int countObjs = 0;
        int[] gl = TileReplay.captureGLState();
        long carried = ModDrawLists.carriedStamp(state);

        for (int oi = startIdx; oi < endIdx; oi++) {
            int c = plan.objBufCount[oi];
            if (c <= 0) break;
            if (plan.objBufStart[oi] != bufStart + totalDraws) break;

            Object objRaw = plan.objs[oi];
            Object[] infos = (Object[]) Hook.B.OBJ_INFO.invokeExact(objRaw);
            Object renderInfo = infos != null ? infos[0] : null;
            if (renderInfo == null || Hook.B.INFO_LAYER.invokeExact(renderInfo) != targetLayer) break;
            if ((boolean) Hook.B.INFO_OUTLINE.invokeExact(renderInfo)) break;
            TileReplay.Entry entry = plan.objBufEntry[oi];
            if (!(objRaw instanceof IsoObject obj) || !(renderInfo instanceof ObjectRenderInfo info)
                    || !TileReplay.validForSplice(entry, obj.square, info)
                    || !TileReplay.stateMatches(entry, carried, gl)) break;

            totalDraws += c;
            countObjs++;
        }

        if (countObjs == 0 || totalDraws == 0) return 0;
        if (TileReplay.consumeVerifyTick(countObjs)) return 0;

        int spliced = ModDrawLists.spliceRange(state, plan.drawBuf, bufStart, totalDraws);
        if (spliced <= 0) return 0;

        for (int i = 0; i < countObjs; i++) {
            int oi = startIdx + i;
            plan.objBufCount[oi] = 0;
            plan.objBufEntry[oi].lastUsedFrame = TileReplay.frameNumber;
            plan.objBufEntry[oi] = null;
            IsoObject obj = (IsoObject) plan.objs[oi];
            TileReplay.updateRenderAnchor(obj, obj.getRenderInfo(0));
            TileReplay.hits++;
        }

        splicedRuns++;
        splicedObjects += countObjs;
        splicedDraws += spliced;
        return countObjs;
    }

    public static void resetStats() {
        workerChunksRecorded = 0;
        workerObjectsRecorded = 0;
        splicedRuns = 0;
        splicedObjects = 0;
        splicedDraws = 0;
        spliceSkippedModDraw = 0;
    }

    static void clearSlots(Plan plan) {
        plan.hasWorkerDraws = false;
        if (plan.objBufCount != null) {
            Arrays.fill(plan.objBufCount, 0);
            Arrays.fill(plan.objBufEntry, null);
        }
        if (plan.drawBuf != null) {
            plan.drawBuf.resetForFrame();
        }
    }
}
