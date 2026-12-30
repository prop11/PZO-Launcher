package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import zombie.core.math.PZMath;
import zombie.iso.IsoCamera;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoPuddles;
import zombie.iso.IsoPuddlesGeometry;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.PlayerCamera;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;

/**
 * Caches puddle squares per chunk, for medium and high puddle quality (JVM_PuddleFrameCache).
 *
 * Every frame FBORenderCell.renderPuddles walks the puddle squares of every on-screen chunk level, tests each one
 * (cut-away, on screen, floor, floor layer, puddle shape, twice), reads its four corner lights, works out the depth of
 * its four corners and packs 32 floats per square for the puddle shader. In rain at a wide zoom that's tens of
 * thousands of squares a frame.
 *
 * My walk keeps, per chunk level:
 * - the squares that pass the tests that only change with a bake or a cut-away change (level, cut-away), rebuilt when
 *   the level is baked again, its cut-away flags change or the puddle setting changes
 * - each square's floor object, checked against the live square before packing
 * - each square's 32 packed floats, minus the camera jiggle. The puddle shape (pdne/pdnw/pda/pnon, x, y) is only
 *   written by IsoPuddlesGeometry.init when its recalc flag is set, or by shouldRender's first pass on the lowest
 *   puddle setting, so a square is packed again when its geometry object or recalc flag says so, after calling
 *   shouldRender, and when the cached light or depth was refreshed. A frame then copies each shown square's block and
 *   adds the jiggle to its 8 position floats, the same sums the stock walk does
 * - the corner lights, read live each frame because a bake may have consumed the lighting dirty flag already
 * - the corner depths, redone when the player's square or the camera's model jiggle correction changes (so in practice,
 *   kept while the camera stands still)
 *
 * On screen, the floor's layer and the puddle shape are still tested every frame in stock order, and the shape is
 * read fresh. A floor added or removed is picked up before packing. The translucent-floor
 * and chunk-texture puddle passes are left to the game.
 *
 * With enough puddles on screen the frame workers do the live reads (on screen, floor, corner lights), the corner
 * depths, the per-frame tests and the copying (JVM_PuddleWorkers). The game thread waits for them, so nothing changes
 * underneath. Anything that changes game state (new geometry, a shape recalc) stays on the game thread. The squares come
 * out in the same order either way.
 */
public final class PuddleFrameCache {

    public static volatile boolean active = true;
    public static volatile boolean useWorkers = true;
    public static final AtomicLong workerFrames = new AtomicLong();
    public static final AtomicLong squaresDrawn = new AtomicLong();
    public static final AtomicLong levelsRebuilt = new AtomicLong();
    public static final AtomicLong lightRefreshes = new AtomicLong();
    public static final AtomicLong depthRefreshes = new AtomicLong();

    // Corner order of IsoPuddlesGeometry.updateLighting
    private static final int[] LIGHT_CORNER = {0, 3, 2, 1};

    static final class Level {
        int bakeStamp = -1, epoch, srcSize, n;
        final byte[] flags = new byte[64];
        IsoGridSquare[] source = new IsoGridSquare[0];
        IsoGridSquare[] squares = new IsoGridSquare[16];
        IsoObject[] floors = new IsoObject[16];
        float[] light = new float[64];
        float[] depth = new float[64];
        IsoPuddlesGeometry[] pgs = new IsoPuddlesGeometry[16];
        boolean[] shown = new boolean[16];
        boolean[] onScreen = new boolean[16];
        float[] packed = new float[16 * 32];
        boolean lightValid, depthValid, packedValid;
        int depthCamX, depthCamY, depthJigX, depthJigY;
        // This frame's result: which squares to draw, and where they go in the render data
        int[] visible = new int[16];
        int visibleCount, first, z;
        boolean stale;
    }

    private static final class Levels {
        int bakeStamp;
        final Level[] byZ = new Level[64];
    }

    // Main thread only, bakes and the puddle pass both run on it
    private static final WeakHashMap<FBORenderLevels, Levels> states = new WeakHashMap<>();
    private static volatile boolean broken;
    private static VarHandle renderDataField, numSquaresField, capacityField, dataField, perLevelField;

    // Constants, since every puddle square reads these each frame. Own class so the lookups wait for the first frame.
    private static final class Geo {
        static final VarHandle PUDDLES, X, Y, NE, NW, ALL, NONE, RECALC;
        static {
            try {
                MethodHandles.Lookup square = MethodHandles.privateLookupIn(IsoGridSquare.class, MethodHandles.lookup());
                MethodHandles.Lookup geo = MethodHandles.privateLookupIn(IsoPuddlesGeometry.class, MethodHandles.lookup());
                PUDDLES = square.findVarHandle(IsoGridSquare.class, "puddles", IsoPuddlesGeometry.class);
                X = geo.findVarHandle(IsoPuddlesGeometry.class, "x", float[].class);
                Y = geo.findVarHandle(IsoPuddlesGeometry.class, "y", float[].class);
                NE = geo.findVarHandle(IsoPuddlesGeometry.class, "pdne", float[].class);
                NW = geo.findVarHandle(IsoPuddlesGeometry.class, "pdnw", float[].class);
                ALL = geo.findVarHandle(IsoPuddlesGeometry.class, "pda", float[].class);
                NONE = geo.findVarHandle(IsoPuddlesGeometry.class, "pnon", float[].class);
                RECALC = geo.findVarHandle(IsoPuddlesGeometry.class, "recalc", boolean.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    private PuddleFrameCache() {}

    static float[] renderVertices(int state, int player) {
        if (!active || broken || dataField == null || player < 0 || player >= 4) return null;
        Object[][] frames = (Object[][]) renderDataField.get(IsoPuddles.getInstance());
        return state >= 0 && state < frames.length ? (float[]) dataField.get(frames[state][player]) : null;
    }

    /** Start of FBORenderLevels.clearCachedSquares(level): the level group is being re-baked. */
    public static void baked(FBORenderLevels renderLevels, int level) {
        Levels s = states.get(renderLevels);
        if (s != null) s.bakeStamp++;
    }

    static void bind() throws ReflectiveOperationException {
        if (dataField != null) return;
        Class<?> rd = Class.forName("zombie.iso.IsoPuddles$RenderData", false, IsoPuddles.class.getClassLoader());
        MethodHandles.Lookup puddles = MethodHandles.privateLookupIn(IsoPuddles.class, MethodHandles.lookup());
        MethodHandles.Lookup data = MethodHandles.privateLookupIn(rd, MethodHandles.lookup());
        renderDataField = puddles.findVarHandle(IsoPuddles.class, "renderData", rd.arrayType().arrayType());
        numSquaresField = data.findVarHandle(rd, "numSquares", int.class);
        capacityField = data.findVarHandle(rd, "capacity", int.class);
        perLevelField = data.findVarHandle(rd, "squaresPerLevel", int[].class);
        java.util.Objects.requireNonNull(Geo.RECALC);
        dataField = data.findVarHandle(rd, "data", float[].class);
    }

    private static int epoch() {
        int e = zombie.core.Core.getInstance().getPerfPuddles();
        e = e * 31 + zombie.core.PerformanceSettings.puddlesQuality;
        return e * 31 + (zombie.debug.DebugOptions.instance.fboRenderChunk.nolighting.getValue() ? 1 : 0);
    }

    /** Start of FBORenderCell.renderPuddles(playerIndex); true skips the stock walk. */
    public static boolean render(zombie.iso.fboRenderChunk.FBORenderCell cell, int playerIndex) {
        if (!active || broken) return false;
        // Paths I don't reproduce stay stock: puddles turned off in debug, chunk-texture packing
        if (!zombie.debug.DebugOptions.instance.weather.waterPuddles.getValue()
                || zombie.iso.fboRenderChunk.FBORenderChunkManager.instance.isCaching()) {
            return false;
        }
        IsoPuddles puddles = IsoPuddles.getInstance();
        if (!puddles.shouldRenderPuddles()) return true;
        if (zombie.iso.fboRenderChunk.FBORenderSnow.getInstance().isSnowAnywhere()) return true;
        ArrayList<IsoChunk> onScreen;
        Object threadData;
        int framePlayer = IsoCamera.frameState.playerIndex;
        try {
            bind();
            onScreen = RenderCellFields.onScreenChunks(RenderCellFields.perPlayer(playerIndex));
            threadData = ((Object[][]) renderDataField.get(puddles))[zombie.core.SpriteRenderer.instance.getMainStateIndex()][framePlayer];
        } catch (Throwable t) {
            broken = true;
            PZOLogger.warn("[PuddleFrameCache] Stood down, puddles drawn by the stock pass: " + t);
            return false;
        }
        try {
            int maxZ = zombie.iso.IsoWorld.instance.currentCell.chunkMap[playerIndex].maxHeight;
            if (zombie.core.Core.getInstance().getPerfPuddles() > 0) maxZ = 0;
            int epoch = epoch();
            int squares = 0;
            for (int z = 0; z <= maxZ; z++) {
                for (int i = 0; i < onScreen.size(); i++) {
                    IsoChunk chunk = onScreen.get(i);
                    if (z < chunk.minLevel || z > chunk.maxLevel) continue;
                    FBORenderLevels renderLevels = chunk.getRenderLevels(playerIndex);
                    if (!renderLevels.isOnScreen(z)) continue;
                    List<IsoGridSquare> src = renderLevels.getCachedSquares_Puddles(z);
                    if (src.isEmpty()) continue;
                    Level lv = refresh(chunk, renderLevels, z, src, playerIndex, epoch);
                    frame.add(lv);
                    squares += lv.n;
                }
            }
            int[] perLevel = (int[]) perLevelField.get(threadData);
            int first = (int) numSquaresField.get(threadData);
            View view = new View(playerIndex, framePlayer,
                zombie.debug.DebugOptions.instance.fboRenderChunk.nolighting.getValue(), FastFloor.COMPATIBLE);
            int num = build(frame, threadData, view,
                useWorkers && squares >= MIN_PARALLEL && mayUseWorkers());
            for (int i = 0; i < frame.size(); ) {
                int z = frame.get(i).z, added = 0;
                for (; i < frame.size() && frame.get(i).z == z; i++) added += frame.get(i).visibleCount;
                if (added == 0) continue;
                zombie.core.SpriteRenderer.instance.drawPuddles(framePlayer, z, first, added);
                perLevel[z + 32] += added;
                first += added;
            }
            squaresDrawn.addAndGet(num);
            return true;
        } catch (Throwable t) {
            broken = true;
            PZOLogger.warn("[PuddleFrameCache] Stood down from the next frame, puddles drawn by the stock pass: " + t);
            if (t instanceof RuntimeException runtime) throw runtime;
            if (t instanceof Error error) throw error;
            throw new IllegalStateException(t);
        } finally {
            // Or it keeps the last chunks of a closed save alive
            frame.clear();
        }
    }

    // Game thread: everything about a level that asks the game for data or may change it
    private static Level refresh(IsoChunk chunk, FBORenderLevels renderLevels, int z, List<IsoGridSquare> src, int playerIndex,
                                 int epoch) {
        Levels s = states.get(renderLevels);
        if (s == null) states.put(renderLevels, s = new Levels());
        Level lv = s.byZ[z + 32];
        if (lv == null) s.byZ[z + 32] = lv = new Level();
        lv.z = z;
        zombie.iso.fboRenderChunk.FBORenderCutaways.ChunkLevelData levelData = chunk.getCutawayDataForLevel(z);
        byte[] flags = levelData.squareFlags[playerIndex];
        if (lv.bakeStamp != s.bakeStamp || lv.epoch != epoch || !sameSquares(lv, src) || !Arrays.equals(lv.flags, flags)) {
            rebuild(lv, s.bakeStamp, epoch, src, flags, levelData, playerIndex, z);
        }
        return lv;
    }

    // Reads the live squares: on screen, floor and corner lights. It only writes to lv, so workers can run it.
    private static void capture(Level lv, View view) {
        boolean lightChanged = !lv.lightValid;
        for (int k = 0; k < lv.n; k++) {
            IsoGridSquare sq = lv.squares[k];
            lv.onScreen[k] = sq.IsOnScreen();
            if (!lv.onScreen[k]) continue;
            IsoObject floor = liveFloor(sq, lv.floors[k], view.checkFirstFloor);
            if (floor != lv.floors[k]) {
                lv.floors[k] = floor;
                lv.packedValid = false;
            }
            if (floor == null) continue;
            for (int c = 0; c < 4; c++) {
                int bits = view.noLighting ? -1 : sq.getVertLight(LIGHT_CORNER[c], view.framePlayer);
                int i = k * 4 + c;
                if (!lv.lightValid || Float.floatToRawIntBits(lv.light[i]) != bits) {
                    float light = Float.intBitsToFloat(bits);
                    lv.light[i] = light;
                    // straight into the packed block too, so a light change doesn't repack the shape
                    lv.packed[k * 32 + c * 8 + 6] = light;
                    lightChanged = true;
                }
            }
        }
        lv.lightValid = true;
        if (lightChanged) lightRefreshes.incrementAndGet();
    }

    private static final class FastFloor {
        private static final boolean COMPATIBLE =
            ZombieBuddyCompat.conflict("zombie/iso/IsoGridSquare", java.util.Set.of("getFloor", "getObjects"), "Puddle floor lookup") == null;
    }

    static IsoObject liveFloor(IsoGridSquare square, IsoObject cached, boolean checkFirst) {
        if (checkFirst && cached != null) {
            var objects = square.getObjects();
            if (!objects.isEmpty() && objects.get(0) == cached && cached.hasProperty(IsoFlagType.solidfloor)) return cached;
        }
        return square.getFloor();
    }

    static final int MIN_PARALLEL = 2048;
    private static final int LEVELS_PER_JOB = 8;
    private static final ArrayList<Level> frame = new ArrayList<>();
    private static boolean workersFailed;
    private static final java.util.Set<String> HOOKABLE_SQUARE = java.util.Set.of("IsOnScreen", "getFloor", "getObjects", "getVertLight");
    private static final java.util.Set<String> HOOKABLE_OBJECT = java.util.Set.of("getRenderInfo", "hasProperty", "getProperties");
    private static final java.util.Set<String> HOOKABLE_LIGHT = java.util.Set.of("lightverts");

    // A mod's hook on these would run off the game thread
    private static boolean mayUseWorkers() {
        return !workersFailed
            && ZombieBuddyCompat.conflict("zombie/iso/IsoGridSquare", HOOKABLE_SQUARE, "Puddle workers") == null
            && ZombieBuddyCompat.conflict("zombie/iso/IsoObject", HOOKABLE_OBJECT, "Puddle workers") == null
            && ZombieBuddyCompat.conflict("zombie/iso/LightingJNI$JNILighting", HOOKABLE_LIGHT, "Puddle workers") == null;
    }

    /** The camera as this frame sees it, read once for all levels. */
    static final class View {
        final int player, framePlayer, camX, camY;
        final boolean noLighting, checkFirstFloor;
        final float squareJigX, squareJigY, jigX, jigY;

        View(int player, int framePlayer, boolean noLighting, boolean checkFirstFloor) {
            PlayerCamera camera = IsoCamera.cameras[framePlayer];
            this.player = player;
            this.framePlayer = framePlayer;
            this.noLighting = noLighting;
            this.checkFirstFloor = checkFirstFloor;
            camX = PZMath.fastfloor(IsoCamera.frameState.camCharacterX);
            camY = PZMath.fastfloor(IsoCamera.frameState.camCharacterY);
            squareJigX = camera.fixJigglyModelsSquareX;
            squareJigY = camera.fixJigglyModelsSquareY;
            jigX = camera.fixJigglyModelsX * camera.zoom;
            jigY = camera.fixJigglyModelsY * camera.zoom;
        }
    }

    // Picks each level's squares, then copies them all; returns how many were added to the render data
    static int build(ArrayList<Level> levels, Object threadData, View view, boolean parallel) {
        int n = levels.size(), jobs = (n + LEVELS_PER_JOB - 1) / LEVELS_PER_JOB;
        if (parallel) {
            parallel = onWorkers(jobs, n, i -> {
                Level lv = levels.get(i);
                capture(lv, view);
                depths(lv, view);
                select(lv, view, false);
            });
        }
        int num = (int) numSquaresField.get(threadData), start = num;
        for (int i = 0; i < n; i++) {
            Level lv = levels.get(i);
            if (!parallel) {
                capture(lv, view);
                depths(lv, view);
            }
            if (!parallel || lv.stale) select(lv, view, true);
            lv.first = num;
            num += lv.visibleCount;
        }
        int cap = (int) capacityField.get(threadData);
        float[] data = (float[]) dataField.get(threadData);
        if (num > cap) cap = num + 128;
        if (data == null) {
            data = new float[cap * 32];
        } else if (data.length < cap * 32) {
            data = Arrays.copyOf(data, cap * 32);
        }
        float[] out = data;
        if (!parallel || !onWorkers(jobs, n, i -> copy(levels.get(i), out, view))) {
            for (int i = 0; i < n; i++) copy(levels.get(i), out, view);
        } else {
            workerFrames.incrementAndGet();
        }
        dataField.set(threadData, data);
        capacityField.set(threadData, cap);
        numSquaresField.set(threadData, num);
        return num - start;
    }

    private static boolean onWorkers(int jobs, int n, FrameWorkers.Task perLevel) {
        Throwable failure = FrameWorkers.run(ThreadingDiagnostics.Phase.PUDDLES, jobs, job -> {
            for (int i = job * LEVELS_PER_JOB, end = Math.min(n, i + LEVELS_PER_JOB); i < end; i++) perLevel.run(i);
        });
        if (failure == null) return true;
        workersFailed = true;
        ThreadingDiagnostics.Phase.PUDDLES.fallback();
        PZOLogger.warn("[PuddleFrameCache] A worker failed, puddles stay on the game thread for this session: " + failure);
        return false;
    }

    private static void depths(Level lv, View view) {
        int jigX = Float.floatToRawIntBits(view.squareJigX), jigY = Float.floatToRawIntBits(view.squareJigY);
        if (lv.depthValid && lv.depthCamX == view.camX && lv.depthCamY == view.camY && lv.depthJigX == jigX && lv.depthJigY == jigY) return;
        for (int k = 0; k < lv.n; k++) {
            IsoGridSquare sq = lv.squares[k];
            for (int c = 0; c < 4; c++) {
                float dx = (c == 2 || c == 3) ? 1.0F : 0.0F;
                float dy = (c == 1 || c == 2) ? 1.0F : 0.0F;
                dx += view.squareJigX;
                dy += view.squareJigY;
                float d = zombie.iso.IsoDepthHelper.getSquareDepthData(view.camX, view.camY, sq.x + dx, sq.y + dy, sq.z).depthStart - 1.0E-4F;
                lv.depth[k * 4 + c] = d;
                lv.packed[k * 32 + c * 8 + 7] = d;
            }
        }
        lv.depthValid = true;
        lv.depthCamX = view.camX;
        lv.depthCamY = view.camY;
        lv.depthJigX = jigX;
        lv.depthJigY = jigY;
        depthRefreshes.incrementAndGet();
    }

    // A worker can't pack a changed square, so it marks the level and the game thread goes over it again
    private static void select(Level lv, View view, boolean gameThread) {
        int drawn = 0;
        lv.stale = false;
        boolean allPacked = lv.packedValid;
        for (int k = 0; k < lv.n; k++) {
            IsoGridSquare sq = lv.squares[k];
            if (!lv.onScreen[k] || lv.floors[k] == null) {
                if (!allPacked) lv.pgs[k] = null;
                continue;
            }
            IsoPuddlesGeometry pg = gameThread ? sq.getPuddles() : (IsoPuddlesGeometry) Geo.PUDDLES.get(sq);
            if (!allPacked || pg != lv.pgs[k] || (pg != null && (boolean) Geo.RECALC.get(pg))) {
                if (!gameThread) {
                    lv.stale = true;
                    return;
                }
                pack(lv, k, pg);
            }
            if (!lv.shown[k]) continue;
            if (lv.floors[k].getRenderInfo(view.player).layer == ObjectRenderLayer.TranslucentFloor) continue;
            lv.visible[drawn++] = k;
        }
        lv.packedValid = true;
        lv.visibleCount = drawn;
    }

    private static void copy(Level lv, float[] data, View view) {
        for (int i = 0; i < lv.visibleCount; i++) {
            int o = (lv.first + i) * 32;
            System.arraycopy(lv.packed, lv.visible[i] * 32, data, o, 32);
            for (int c = 0; c < 4; c++) {
                data[o + c * 8 + 4] += view.jigX;
                data[o + c * 8 + 5] += view.jigY;
            }
        }
    }

    // One square's block as the stock walk would pack it without the jiggle; shouldRender runs first since it can
    // rewrite the shape on its first pass
    private static void pack(Level lv, int k, IsoPuddlesGeometry pg) {
        lv.pgs[k] = pg;
        boolean ok = lv.floors[k] != null && pg != null && pg.shouldRender();
        lv.shown[k] = ok;
        if (!ok) return;
        float[] x = (float[]) Geo.X.get(pg), y = (float[]) Geo.Y.get(pg);
        float[] ne = (float[]) Geo.NE.get(pg), nw = (float[]) Geo.NW.get(pg), all = (float[]) Geo.ALL.get(pg), none = (float[]) Geo.NONE.get(pg);
        float[] out = lv.packed;
        int o = k * 32;
        for (int c = 0; c < 4; c++) {
            out[o++] = ne[c];
            out[o++] = nw[c];
            out[o++] = all[c];
            out[o++] = none[c];
            out[o++] = x[c];
            out[o++] = y[c];
            out[o++] = lv.light[k * 4 + c];
            out[o++] = lv.depth[k * 4 + c];
        }
    }

    static boolean sameSquares(Level level, List<IsoGridSquare> source) {
        if (level.srcSize != source.size()) return false;
        for (int i = 0; i < source.size(); i++) {
            if (level.source[i] != source.get(i)) return false;
        }
        return true;
    }

    // The stock walk's tests that only change with a bake or a cut-away change
    private static void rebuild(Level lv, int bakeStamp, int epoch, List<IsoGridSquare> src, byte[] flags,
                                zombie.iso.fboRenderChunk.FBORenderCutaways.ChunkLevelData levelData, int playerIndex, int z) {
        int n = 0;
        for (int j = 0; j < src.size(); j++) {
            IsoGridSquare sq = src.get(j);
            if (sq.getZ() != z || !levelData.shouldRenderSquare(playerIndex, sq)) continue;
            if (n == lv.squares.length) {
                lv.squares = Arrays.copyOf(lv.squares, n * 2);
                lv.floors = Arrays.copyOf(lv.floors, n * 2);
            }
            lv.floors[n] = sq.getFloor();
            lv.squares[n++] = sq;
        }
        Arrays.fill(lv.squares, n, lv.squares.length, null);
        Arrays.fill(lv.floors, n, lv.floors.length, null);
        if (lv.pgs.length < lv.squares.length) {
            lv.pgs = new IsoPuddlesGeometry[lv.squares.length];
            lv.shown = new boolean[lv.squares.length];
            lv.onScreen = new boolean[lv.squares.length];
            lv.packed = new float[lv.squares.length * 32];
            lv.visible = new int[lv.squares.length];
        } else {
            Arrays.fill(lv.pgs, null);
        }
        lv.packedValid = false;
        if (lv.light.length < n * 4) {
            lv.light = new float[n * 8];
            lv.depth = new float[n * 8];
        }
        lv.n = n;
        lv.bakeStamp = bakeStamp;
        lv.epoch = epoch;
        lv.srcSize = src.size();
        lv.source = src.toArray(IsoGridSquare[]::new);
        System.arraycopy(flags, 0, lv.flags, 0, 64);
        lv.lightValid = false;
        lv.depthValid = false;
        levelsRebuilt.incrementAndGet();
    }

    static boolean patchRenderCell(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "renderPuddles", "(I)V");
        if (m == null) return false;
        LabelNode go = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ILOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/PuddleFrameCache", "render",
            "(Lzombie/iso/fboRenderChunk/FBORenderCell;I)Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, go));
        pre.add(new InsnNode(Opcodes.RETURN));
        pre.add(go);
        m.instructions.insert(pre);
        return true;
    }

    static boolean patchRenderLevels(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "clearCachedSquares", "(I)V");
        if (m == null) return false;
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ILOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/PuddleFrameCache", "baked",
            "(Lzombie/iso/fboRenderChunk/FBORenderLevels;I)V", false));
        m.instructions.insert(pre);
        return true;
    }
}
