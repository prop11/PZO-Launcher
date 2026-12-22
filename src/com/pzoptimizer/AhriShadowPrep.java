package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import zombie.core.SpriteRenderer;
import zombie.core.math.PZMath;
import zombie.core.textures.Texture;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.Vector2;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.iso.fboRenderChunk.FBORenderShadows;
import zombie.popman.ObjectPool;

/**
 * Ahri Game Step 3.4: game-thread shadow preparation for FBORenderShadows.
 *
 * Replaces the O(N^2) ArrayList.remove(i--) loop in renderMain(int z) with O(N) in-place compaction,
 * defers slope and 4-corner depth math from addShadow() to renderMain(int z), eliminates ThreadLocal
 * IsoDepthHelper lookups and duplicate getGridSquare() queries, and runs the batch across FrameWorkers
 * when a level has enough shadows.
 */
public final class AhriShadowPrep {
    private static final int WORKER_THRESHOLD = 24;
    private static final float SLOPE_Z_SCALE = 2.44949f;
    private static final float CHUNK_DEPTH = 0.023093667f;
    private static final float LEVEL_DEPTH = 0.0028867084f;
    private static final float DEPTH_SCALE = 0.46187335f;
    private static volatile boolean failed;
    private static volatile boolean parallelFailed;
    private static boolean announced;
    private static IsoGridSquare[] batchSquares = new IsoGridSquare[256];
    static volatile long shadowsPrepared, parallelBatches;

    private AhriShadowPrep() {}

    /**
     * Replaces FBORenderShadows.addShadow(ox, oy, oz, x0..y3, r, g, b, a, texture, vehicle).
     * Returns false to run the stock method.
     */
    @SuppressWarnings("unchecked")
    public static boolean addShadow(FBORenderShadows self,
                                    float ox, float oy, float oz,
                                    float x0, float y0, float x1, float y1,
                                    float x2, float y2, float x3, float y3,
                                    float r, float g, float b, float a,
                                    Texture texture, boolean vehicle) {
        if (failed || !Access.READY || !AhriGame.on()) return false;
        if (a <= 0f) return true;
        ObjectPool<Object> pool = null;
        Object s = null;
        try {
            pool = (ObjectPool<Object>) Access.SHADOW_POOL.get(self);
            ArrayList<Object> list = (ArrayList<Object>) Access.SHADOWS.get(self);
            s = pool.alloc();
            Access.OX.set(s, ox);
            Access.OY.set(s, oy);
            Access.OZ.set(s, oz);
            Access.X0.set(s, x0);
            Access.Y0.set(s, y0);
            Access.X1.set(s, x1);
            Access.Y1.set(s, y1);
            Access.X2.set(s, x2);
            Access.Y2.set(s, y2);
            Access.X3.set(s, x3);
            Access.Y3.set(s, y3);
            Access.R.set(s, r);
            Access.G.set(s, g);
            Access.B.set(s, b);
            Access.A.set(s, a);
            Access.TEXTURE.set(s, texture);
            Access.VEHICLE.set(s, vehicle);
            list.add(s);
            return true;
        } catch (Throwable t) {
            fail(t);
            if (s != null) pool.release(s);
            restoreStockShadows(self);
            return false;
        }
    }

    /**
     * Replaces FBORenderShadows.renderMain(int z). Compacts shadows in O(N) and computes slope/depth
     * across FrameWorkers for large shadow counts. Returns false to run stock.
     */
    @SuppressWarnings("unchecked")
    public static boolean renderMain(FBORenderShadows self, int z) {
        if (failed || !Access.READY || !AhriGame.on()) return false;
        ObjectPool<Object> drawerPool = null;
        Object drawer = null;
        boolean queued = false;
        try {
            drawerPool = (ObjectPool<Object>) Access.DRAWER_POOL.get(self);
            ArrayList<Object> all = (ArrayList<Object>) Access.SHADOWS.get(self);
            drawer = drawerPool.alloc();
            ArrayList<Object> out = (ArrayList<Object>) Access.DRAWER_SHADOWS.get(drawer);
            out.clear();

            int size = all.size();
            for (int i = 0; i < size; i++) {
                Object s = all.get(i);
                if (PZMath.fastfloor((float) Access.OZ.get(s)) == z) {
                    out.add(s);
                }
            }

            int count = out.size();
            if (count == 0) {
                drawerPool.release(drawer);
                return true;
            }

            float playerX = IsoCamera.frameState.camCharacterX;
            float playerY = IsoCamera.frameState.camCharacterY;
            int centreWX = PZMath.fastfloor(PZMath.fastfloor(playerX) / 8.0f);
            int centreWY = PZMath.fastfloor(PZMath.fastfloor(playerY) / 8.0f);
            IsoWorld world = IsoWorld.instance;
            IsoCell cell = world == null ? null : world.currentCell;

            int workers = FrameWorkers.workerCount();
            if (!parallelFailed && count >= WORKER_THRESHOLD && workers > 0) {
                if (batchSquares.length < count) batchSquares = new IsoGridSquare[Math.max(count, batchSquares.length * 2)];
                IsoGridSquare[] squares = batchSquares;
                int chunks = Math.min(workers + 1, (count + 15) / 16);
                int stride = (count + chunks - 1) / chunks;
                Throwable problem;
                try {
                    // Warm lazy PropertyContainer.initSurface() on the game thread before parallel reads.
                    for (int i = 0; i < count; i++) {
                        Object s = out.get(i);
                        IsoGridSquare sq = cell == null ? null
                            : cell.getGridSquare((float) Access.OX.get(s), (float) Access.OY.get(s), (float) Access.OZ.get(s));
                        if (sq != null) sq.getSlopedSurfaceDirection();
                        squares[i] = sq;
                    }
                    problem = FrameWorkers.run(chunks, chunk -> {
                        int start = chunk * stride;
                        int end = Math.min(count, start + stride);
                        if (start < end) prepareRange(out, squares, start, end, null, playerX, playerY, centreWX, centreWY);
                    });
                    if (problem != null) {
                        // Deferred shadows on other floors still need preparation after a worker failure.
                        disableParallel(problem);
                        prepareRange(out, squares, 0, count, null, playerX, playerY, centreWX, centreWY);
                    } else {
                        parallelBatches++;
                    }
                } finally {
                    java.util.Arrays.fill(squares, 0, count, null);
                }
            } else {
                prepareRange(out, null, 0, count, cell, playerX, playerY, centreWX, centreWY);
            }

            int write = 0;
            for (int i = 0; i < size; i++) {
                Object s = all.get(i);
                if (PZMath.fastfloor((float) Access.OZ.get(s)) != z) {
                    if (write != i) all.set(write, s);
                    write++;
                }
            }
            all.subList(write, size).clear();
            queued = true;
            shadowsPrepared += count;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Preparing ground shadows on frame workers with O(N) level compaction");
            }
            SpriteRenderer.instance.drawGeneric((zombie.core.textures.TextureDraw.GenericDrawer) drawer);
            return true;
        } catch (Throwable t) {
            fail(t);
            if (!queued && drawer != null) {
                ((ArrayList<?>) Access.DRAWER_SHADOWS.get(drawer)).clear();
                drawerPool.release(drawer);
            }
            restoreStockShadows(self);
            if (queued) throw t;
            return false;
        }
    }

    // A permanent stand-down must convert every pending shadow before stock renderMain can read it.
    @SuppressWarnings("unchecked")
    private static void restoreStockShadows(FBORenderShadows self) {
        ArrayList<Object> all = (ArrayList<Object>) Access.SHADOWS.get(self);
        ObjectPool<Object> pool = (ObjectPool<Object>) Access.SHADOW_POOL.get(self);
        ArrayList<Object> pending = new ArrayList<>(all);
        all.clear();
        for (Object s : pending) {
            self.addShadow((float) Access.OX.get(s), (float) Access.OY.get(s), (float) Access.OZ.get(s),
                (float) Access.X0.get(s), (float) Access.Y0.get(s), (float) Access.X1.get(s), (float) Access.Y1.get(s),
                (float) Access.X2.get(s), (float) Access.Y2.get(s), (float) Access.X3.get(s), (float) Access.Y3.get(s),
                (float) Access.R.get(s), (float) Access.G.get(s), (float) Access.B.get(s), (float) Access.A.get(s),
                (Texture) Access.TEXTURE.get(s), (boolean) Access.VEHICLE.get(s));
            pool.release(s);
        }
    }

    static void prepareRange(ArrayList<Object> list, IsoGridSquare[] squares, int from, int to, IsoCell cell,
                             float playerX, float playerY, int centreWX, int centreWY) {
        float playerSum = playerX + playerY;
        for (int i = from; i < to; i++) {
            Object s = list.get(i);
            float ox = (float) Access.OX.get(s);
            float oy = (float) Access.OY.get(s);
            float oz = (float) Access.OZ.get(s);
            float x0 = (float) Access.X0.get(s), y0 = (float) Access.Y0.get(s);
            float x1 = (float) Access.X1.get(s), y1 = (float) Access.Y1.get(s);
            float x2 = (float) Access.X2.get(s), y2 = (float) Access.Y2.get(s);
            float x3 = (float) Access.X3.get(s), y3 = (float) Access.Y3.get(s);

            float slopeAngleX = 0f;
            float slopeAngleY = 0f;
            IsoDirections dir = null;
            float slopeMin = 0f;
            float slopeMax = 0f;
            int sqX = 0, sqY = 0;

            IsoGridSquare sq = squares != null ? squares[i] : (cell == null ? null : cell.getGridSquare(ox, oy, oz));
            if (sq != null) {
                dir = sq.getSlopedSurfaceDirection();
                if (dir != null) {
                    slopeMin = sq.getSlopedSurfaceHeightMin();
                    slopeMax = sq.getSlopedSurfaceHeightMax();
                    sqX = sq.x;
                    sqY = sq.y;
                    switch (dir) {
                        case N -> slopeAngleX = Vector2.getDirection(1.0f, (slopeMax - slopeMin) * SLOPE_Z_SCALE);
                        case S -> slopeAngleX = Vector2.getDirection(1.0f, (slopeMin - slopeMax) * SLOPE_Z_SCALE);
                        case W -> slopeAngleY = Vector2.getDirection(1.0f, (slopeMin - slopeMax) * SLOPE_Z_SCALE);
                        case E -> slopeAngleY = Vector2.getDirection(1.0f, (slopeMax - slopeMin) * SLOPE_Z_SCALE);
                        default -> {}
                    }
                }
            }

            Access.SLOPE_X.set(s, slopeAngleX);
            Access.SLOPE_Y.set(s, slopeAngleY);

            boolean sloped = slopeAngleX != 0f || slopeAngleY != 0f;
            float depthAdjust = ox + oy < playerSum ? -1.4e-4f : -1.4999999e-4f;
            float z0 = sloped ? apparentZ(dir, sqX, sqY, slopeMin, slopeMax, x0, y0, oz) : oz;
            float z1 = sloped ? apparentZ(dir, sqX, sqY, slopeMin, slopeMax, x1, y1, oz) : oz;
            float z2 = sloped ? apparentZ(dir, sqX, sqY, slopeMin, slopeMax, x2, y2, oz) : oz;
            float z3 = sloped ? apparentZ(dir, sqX, sqY, slopeMin, slopeMax, x3, y3, oz) : oz;

            Access.D0.set(s, squareDepth(centreWX, centreWY, x0, y0, z0) + depthAdjust);
            Access.D1.set(s, squareDepth(centreWX, centreWY, x1, y1, z1) + depthAdjust);
            Access.D2.set(s, squareDepth(centreWX, centreWY, x2, y2, z2) + depthAdjust);
            Access.D3.set(s, squareDepth(centreWX, centreWY, x3, y3, z3) + depthAdjust);
        }
    }

    // Exact match to FBORenderShadows.calculateApparentZ without repeated getGridSquare lookups
    static float apparentZ(IsoDirections dir, int sqX, int sqY, float slopeHeightMin, float slopeHeightMax,
                           float x, float y, float z) {
        if (dir == null) return z;
        float slopeDelta = slopeHeightMax - slopeHeightMin;
        float dx = (x - (sqX - 5)) % 10.0f;
        float dy = (y - (sqY - 5)) % 10.0f;
        float z2 = switch (dir) {
            case N -> PZMath.lerp(slopeHeightMin - 4.0f * slopeDelta, slopeHeightMax + 5.0f * slopeDelta, 1.0f - dy / 10.0f);
            case S -> PZMath.lerp(slopeHeightMin - 5.0f * slopeDelta, slopeHeightMax + 4.0f * slopeDelta, dy / 10.0f);
            case W -> PZMath.lerp(slopeHeightMin - 4.0f * slopeDelta, slopeHeightMax + 5.0f * slopeDelta, 1.0f - dx / 10.0f);
            case E -> PZMath.lerp(slopeHeightMin - 5.0f * slopeDelta, slopeHeightMax + 4.0f * slopeDelta, dx / 10.0f);
            default -> -1.0f;
        };
        return z2 == -1.0f ? z : PZMath.fastfloor(z) + z2;
    }

    // Exact match to IsoDepthHelper.getSquareDepthData(centreX, centreY, x, y, z).depthStart without ThreadLocal access
    static float squareDepth(int centreWX, int centreWY, float x, float y, float z) {
        int wx = PZMath.fastfloor(x / 8.0f);
        int wy = PZMath.fastfloor(y / 8.0f);
        int level = PZMath.fastfloor(z);
        int indexX = (10 + centreWX - wx) * 8;
        int indexY = (10 + centreWY - wy) * 8;
        int minLevel = FBORenderLevels.calculateMinLevel(level);
        float depthStart = (indexX + indexY) / 8.0f / 40.0f;
        depthStart *= DEPTH_SCALE;
        depthStart -= minLevel * LEVEL_DEPTH;
        float xMod = 8.0f - PZMath.coordmodulof(x, 8);
        float yMod = 8.0f - PZMath.coordmodulof(y, 8);
        float zOffset = (2.0f - (z - minLevel)) * LEVEL_DEPTH;
        return depthStart + ((xMod + yMod) / 16.0f * CHUNK_DEPTH + zOffset);
    }

    private static void fail(Throwable t) {
        if (failed) return;
        failed = true;
        PZOLogger.warn("[Ahri] Shadow preparation off for this session: " + t);
    }

    private static void disableParallel(Throwable t) {
        parallelFailed = true;
        PZOLogger.warn("[Ahri] Parallel shadow preparation off for this session; using game-thread preparation: " + t);
    }

    static String diagnosticJson() {
        return "{\"prepared\": " + shadowsPrepared + ", \"parallel_batches\": " + parallelBatches
             + ", \"parallel_failed\": " + parallelFailed + ", \"failed\": " + failed + "}";
    }

    private static final class Access {
        static final VarHandle DRAWER_POOL, SHADOW_POOL, SHADOWS, DRAWER_SHADOWS;
        static final VarHandle OX, OY, OZ, X0, Y0, X1, Y1, X2, Y2, X3, Y3;
        static final VarHandle SLOPE_X, SLOPE_Y, D0, D1, D2, D3, R, G, B, A, TEXTURE, VEHICLE;
        static final boolean READY;

        static {
            VarHandle dp = null, sp = null, sh = null, ds = null;
            VarHandle ox = null, oy = null, oz = null, x0 = null, y0 = null, x1 = null, y1 = null;
            VarHandle x2 = null, y2 = null, x3 = null, y3 = null, sx = null, sy = null;
            VarHandle d0 = null, d1 = null, d2 = null, d3 = null, r = null, g = null, b = null, a = null;
            VarHandle tex = null, veh = null;
            boolean ok = false;
            try {
                var mainLookup = MethodHandles.privateLookupIn(FBORenderShadows.class, MethodHandles.lookup());
                dp = mainLookup.findVarHandle(FBORenderShadows.class, "drawerPool", ObjectPool.class);
                sp = mainLookup.findVarHandle(FBORenderShadows.class, "shadowPool", ObjectPool.class);
                sh = mainLookup.findVarHandle(FBORenderShadows.class, "shadows", ArrayList.class);

                Class<?> drawerClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Drawer");
                var drawerLookup = MethodHandles.privateLookupIn(drawerClass, MethodHandles.lookup());
                ds = drawerLookup.findVarHandle(drawerClass, "shadows", ArrayList.class);

                Class<?> shadowClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Shadow");
                var lookup = MethodHandles.privateLookupIn(shadowClass, MethodHandles.lookup());
                ox = lookup.findVarHandle(shadowClass, "ox", float.class);
                oy = lookup.findVarHandle(shadowClass, "oy", float.class);
                oz = lookup.findVarHandle(shadowClass, "oz", float.class);
                x0 = lookup.findVarHandle(shadowClass, "x0", float.class);
                y0 = lookup.findVarHandle(shadowClass, "y0", float.class);
                x1 = lookup.findVarHandle(shadowClass, "x1", float.class);
                y1 = lookup.findVarHandle(shadowClass, "y1", float.class);
                x2 = lookup.findVarHandle(shadowClass, "x2", float.class);
                y2 = lookup.findVarHandle(shadowClass, "y2", float.class);
                x3 = lookup.findVarHandle(shadowClass, "x3", float.class);
                y3 = lookup.findVarHandle(shadowClass, "y3", float.class);
                sx = lookup.findVarHandle(shadowClass, "slopeAngleX", float.class);
                sy = lookup.findVarHandle(shadowClass, "slopeAngleY", float.class);
                d0 = lookup.findVarHandle(shadowClass, "depth0", float.class);
                d1 = lookup.findVarHandle(shadowClass, "depth1", float.class);
                d2 = lookup.findVarHandle(shadowClass, "depth2", float.class);
                d3 = lookup.findVarHandle(shadowClass, "depth3", float.class);
                r = lookup.findVarHandle(shadowClass, "r", float.class);
                g = lookup.findVarHandle(shadowClass, "g", float.class);
                b = lookup.findVarHandle(shadowClass, "b", float.class);
                a = lookup.findVarHandle(shadowClass, "a", float.class);
                tex = lookup.findVarHandle(shadowClass, "texture", Texture.class);
                veh = lookup.findVarHandle(shadowClass, "vehicle", boolean.class);
                ok = true;
            } catch (Throwable t) {
                PZOLogger.info("[Ahri] Shadow preparation field lookup unavailable: " + t);
            }
            DRAWER_POOL = dp; SHADOW_POOL = sp; SHADOWS = sh; DRAWER_SHADOWS = ds;
            OX = ox; OY = oy; OZ = oz; X0 = x0; Y0 = y0; X1 = x1; Y1 = y1; X2 = x2; Y2 = y2; X3 = x3; Y3 = y3;
            SLOPE_X = sx; SLOPE_Y = sy; D0 = d0; D1 = d1; D2 = d2; D3 = d3; R = r; G = g; B = b; A = a;
            TEXTURE = tex; VEHICLE = veh;
            READY = ok;
        }
    }
}
