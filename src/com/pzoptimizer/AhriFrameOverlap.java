package com.pzoptimizer;

import java.util.Arrays;
import java.util.Set;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.opengl.RenderSettings;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.iso.PlayerCamera;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.vehicles.BaseVehicle;

/**
 * Ahri Game Step 5: single-player frame overlap / pipelining coordinator and immutable render-input snapshot.
 *
 * Opt-in via -Dpzo.ahriOverlap=true with frame generation or composition enabled.
 * Captures a double-buffered, zero-reference-retaining SoA snapshot of frame N's camera, lighting, and
 * moving-object transforms at the logic() -> renderInternal() boundary, then computes read-only screen
 * projections, frustum visibility, and distance-squared LOD tiers on FrameWorkers in parallel with
 * post-logic game-thread work, joining before AhriFrame captures the world for composition.
 */
public final class AhriFrameOverlap {
    static final int FLAG_PLAYER = 1;
    static final int FLAG_ZOMBIE = 2;
    static final int FLAG_VEHICLE = 4;

    private static final int MIN_OBJECTS = 16;

    public static volatile boolean enabled = Boolean.getBoolean("pzo.ahriOverlap");
    private static volatile boolean failed;
    private static boolean announced;

    // Double-buffered immutable snapshots and corresponding worker outputs
    private static final FrameSnapshot[] snapshots = new FrameSnapshot[] { new FrameSnapshot(), new FrameSnapshot() };
    private static final PrepResult[] results = new PrepResult[] { new PrepResult(), new PrepResult() };
    private static int activeSlot;
    private static long frameSeq;

    // In-flight overlap job (game thread owns lifecycle; worker reads snapshots[inflightSlot] and writes results[inflightSlot])
    private static FrameWorkers.Job inflightJob;
    private static int inflightSlot = -1;
    private static long inflightDispatchNs;
    private static volatile PrepResult readyResult;

    // Latency & overlap telemetry
    public static long overlapFrames;
    public static long standdowns;
    public static long totalCaptureNs;
    public static long totalWorkerNs;
    public static long totalJoinWaitNs;
    public static long maxJoinWaitNs;
    public static long consumedProjections;

    private AhriFrameOverlap() {}

    /** Double-buffered immutable render-input snapshot (primitive SoA only; retains zero game references). */
    public static final class FrameSnapshot {
        public long frameId;
        public int gameFrame;
        public long captureNs;
        public float offX, offY, zoom;
        public float camX, camY, camZ;
        public float fixJigglyX, fixJigglyY;
        public int offscreenWidth, offscreenHeight;
        public float ambient;

        public int count;
        public int[] identity = new int[256];
        public float[] posX = new float[256];
        public float[] posY = new float[256];
        public float[] posZ = new float[256];
        public float[] alpha = new float[256];
        public byte[] flags = new byte[256];

        void ensureCapacity(int n) {
            if (identity.length < n) {
                int cap = Math.max(n, identity.length * 2);
                identity = new int[cap];
                posX = new float[cap];
                posY = new float[cap];
                posZ = new float[cap];
                alpha = new float[cap];
                flags = new byte[cap];
            }
        }
    }

    /** Worker-produced render-prep output computed solely from a FrameSnapshot. */
    public static final class PrepResult {
        public long frameId;
        public int count;
        public int visibleCount;
        public float[] screenX = new float[256];
        public float[] screenY = new float[256];
        public float[] worldX = new float[256];
        public float[] worldY = new float[256];
        public float[] distSq = new float[256];
        public byte[] visible = new byte[256];
        public long workerNs;
        FrameSnapshot source;

        void ensureCapacity(int n) {
            if (screenX.length < n) {
                int cap = Math.max(n, screenX.length * 2);
                screenX = new float[cap];
                screenY = new float[cap];
                worldX = new float[cap];
                worldY = new float[cap];
                distSq = new float[cap];
                visible = new byte[cap];
            }
        }
    }

    /** Game thread: called immediately after GameWindow.logic() completes. */
    public static void afterLogic() {
        drainInflight();
        readyResult = null;
        if (!canOverlapNow()) {
            standdowns++;
            return;
        }
        IsoWorld world = IsoWorld.instance;
        IsoCell cell = world != null ? world.currentCell : null;
        if (cell == null) {
            standdowns++;
            return;
        }
        Set<IsoMovingObject> objects = cell.getObjectList();
        if (objects == null || objects.size() < MIN_OBJECTS) {
            standdowns++;
            return;
        }
        int workers = FrameWorkers.workerCount();
        if (workers <= 0) {
            standdowns++;
            return;
        }

        try {
            int slot = activeSlot;
            activeSlot = slot ^ 1;
            FrameSnapshot snap = snapshots[slot];
            PrepResult out = results[slot];

            long t0 = System.nanoTime();
            captureInto(snap, objects);
            totalCaptureNs += (System.nanoTime() - t0);

            if (snap.count < MIN_OBJECTS) {
                standdowns++;
                return;
            }
            out.ensureCapacity(snap.count);
            out.frameId = snap.frameId;
            out.count = snap.count;

            inflightSlot = slot;
            inflightDispatchNs = System.nanoTime();
            inflightJob = FrameWorkers.submit(1, unit -> computePrep(snap, out));
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Game thread: barrier right before GameWindow.renderInternal(). */
    public static void beforeRender() {
        if (inflightJob == null) return;
        try {
            long t0 = System.nanoTime();
            Throwable problem = inflightJob.join();
            long wait = System.nanoTime() - t0;
            inflightJob = null;
            int slot = inflightSlot;
            inflightSlot = -1;

            if (problem != null) {
                fail(problem);
                return;
            }
            totalJoinWaitNs += wait;
            if (wait > maxJoinWaitNs) maxJoinWaitNs = wait;

            PrepResult res = results[slot];
            totalWorkerNs += res.workerNs;
            readyResult = res;
            overlapFrames++;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Single-player frame overlap snapshot pipeline active (-Dpzo.ahriOverlap=true)");
            }
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Game thread: cleanup after Core.DoFrameReady() so no stale result leaks across frames. */
    public static void afterFrameReady() {
        drainInflight();
        readyResult = null;
    }

    public static PrepResult currentResult() {
        return readyResult;
    }

    static PrepResult currentProjection() {
        PrepResult result = readyResult;
        return result != null && canOverlapNow() && result.source.gameFrame == IsoCamera.frameState.frameCount ? result : null;
    }

    // Frame building can reuse the exact world projection even if the camera has moved since capture.
    static boolean matchesProjection(PrepResult result, int index, IsoMovingObject object, float x, float y, float z) {
        if (result == null || index >= result.count) return false;
        FrameSnapshot snap = result.source;
        return snap.identity[index] == System.identityHashCode(object)
                && Float.floatToRawIntBits(snap.posX[index]) == Float.floatToRawIntBits(x)
                && Float.floatToRawIntBits(snap.posY[index]) == Float.floatToRawIntBits(y)
                && Float.floatToRawIntBits(snap.posZ[index]) == Float.floatToRawIntBits(z);
    }

    static boolean canOverlapNow() {
        if (!enabled || failed || !AhriGame.on()) return false;
        if (!AhriCompositionPatch.ON || AhriComposition.failed()) return false;
        if (GameClient.client || GameServer.server) return false;
        if (IsoPlayer.numPlayers != 1 || IsoPlayer.players == null || IsoPlayer.players[0] == null) return false;
        if (IsoCamera.frameState == null || IsoCamera.frameState.paused) return false;
        if (ModDrawLists.isOpen()) return false;
        if (ViewpointStanddownGovernor.ownViewNow()) return false;
        if (GameThreadPatches.recentHeavyHandoff(System.nanoTime())) return false;
        return true;
    }

    /** Pure snapshot capture of read-only render inputs on the game thread. */
    static void captureInto(FrameSnapshot snap, Set<IsoMovingObject> objects) {
        IsoCamera.FrameState fs = IsoCamera.frameState;
        snap.frameId = ++frameSeq;
        snap.gameFrame = fs.frameCount;
        snap.captureNs = System.nanoTime();
        snap.offX = fs.offX;
        snap.offY = fs.offY;
        snap.zoom = fs.zoom;
        snap.camX = fs.camCharacterX;
        snap.camY = fs.camCharacterY;
        snap.camZ = fs.camCharacterZ;
        snap.offscreenWidth = fs.offscreenWidth;
        snap.offscreenHeight = fs.offscreenHeight;

        float jigX = 0.0F;
        float jigY = 0.0F;
        if (IsoCamera.cameras != null && IsoCamera.cameras.length > 0 && IsoCamera.cameras[0] != null) {
            PlayerCamera pc = IsoCamera.cameras[0];
            jigX = pc.fixJigglyModelsX * fs.zoom;
            jigY = pc.fixJigglyModelsY * fs.zoom;
        }
        snap.fixJigglyX = jigX;
        snap.fixJigglyY = jigY;

        float amb = 1.0F;
        try {
            RenderSettings rs = RenderSettings.getInstance();
            if (rs != null) amb = rs.getAmbientForPlayer(0);
        } catch (Throwable ignored) {
            amb = 1.0F;
        }
        snap.ambient = amb;

        int cap = objects.size();
        snap.ensureCapacity(cap);
        int idx = 0;
        for (IsoMovingObject obj : objects) {
            if (obj == null) continue;
            if (idx >= snap.identity.length) snap.ensureCapacity(idx + 1);
            snap.identity[idx] = System.identityHashCode(obj);
            snap.posX[idx] = obj.getX();
            snap.posY[idx] = obj.getY();
            snap.posZ[idx] = obj.getZ();
            float a = (obj.alpha != null && obj.alpha.length > 0) ? obj.alpha[0] : 1.0F;
            snap.alpha[idx] = a;
            byte f = 0;
            if (obj instanceof IsoPlayer) f = FLAG_PLAYER;
            else if (obj instanceof IsoZombie) f = FLAG_ZOMBIE;
            else if (obj instanceof BaseVehicle) f = FLAG_VEHICLE;
            snap.flags[idx] = f;
            idx++;
        }
        snap.count = idx;
    }

    /** Pure worker computation over an immutable FrameSnapshot. */
    static void computePrep(FrameSnapshot snap, PrepResult out) {
        long t0 = System.nanoTime();
        out.source = snap;
        int n = snap.count;
        float offX = snap.offX - snap.fixJigglyX;
        float offY = snap.offY - snap.fixJigglyY;
        float w = snap.offscreenWidth;
        float h = snap.offscreenHeight;
        float cx = snap.camX;
        float cy = snap.camY;
        int vis = 0;

        for (int i = 0; i < n; i++) {
            float x = snap.posX[i];
            float y = snap.posY[i];
            float z = snap.posZ[i];
            float worldX = IsoUtils.XToScreen(x, y, z, 0);
            float worldY = IsoUtils.YToScreen(x, y, z, 0);
            out.worldX[i] = worldX;
            out.worldY[i] = worldY;
            float sx = worldX - offX;
            float sy = worldY - offY;
            out.screenX[i] = sx;
            out.screenY[i] = sy;
            float dx = x - cx;
            float dy = y - cy;
            out.distSq[i] = dx * dx + dy * dy;
            boolean onScreen = (sx + 128.0F > 0.0F) && (sx - 128.0F < w)
                    && (sy + 128.0F > 0.0F) && (sy - 256.0F < h)
                    && snap.alpha[i] > 0.0F;
            out.visible[i] = onScreen ? (byte) 1 : (byte) 0;
            if (onScreen) vis++;
        }
        out.visibleCount = vis;
        out.workerNs = System.nanoTime() - t0;
    }

    private static void drainInflight() {
        FrameWorkers.Job job = inflightJob;
        if (job != null) {
            inflightJob = null;
            inflightSlot = -1;
            try {
                job.join();
            } catch (Throwable ignored) {}
        }
    }

    private static void fail(Throwable t) {
        drainInflight();
        readyResult = null;
        failed = true;
        PZOLogger.warn("[Ahri] Frame overlap disabled for this session: " + t);
    }

    public static void resetForTests() {
        drainInflight();
        readyResult = null;
        failed = false;
        announced = false;
        activeSlot = 0;
        frameSeq = 0;
        overlapFrames = 0;
        standdowns = 0;
        totalCaptureNs = 0;
        totalWorkerNs = 0;
        totalJoinWaitNs = 0;
        maxJoinWaitNs = 0;
        consumedProjections = 0;
    }

    static boolean isFailed() {
        return failed;
    }

    static String diagnosticJson() {
        return "{\"enabled\": " + enabled + ", \"failed\": " + failed
            + ", \"overlap_frames\": " + overlapFrames + ", \"standdowns\": " + standdowns
            + ", \"capture_us\": " + (totalCaptureNs / 1000L)
            + ", \"worker_us\": " + (totalWorkerNs / 1000L)
            + ", \"join_wait_us\": " + (totalJoinWaitNs / 1000L)
            + ", \"max_join_wait_us\": " + (maxJoinWaitNs / 1000L)
            + ", \"consumed_projections\": " + consumedProjections + "}";
    }
}
