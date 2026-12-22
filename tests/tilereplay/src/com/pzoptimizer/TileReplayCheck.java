package com.pzoptimizer;

import com.pzoptimizer.drawplan.Hook;
import com.pzoptimizer.drawplan.TileParallel;
import com.pzoptimizer.drawplan.TileReplay;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.AdditiveStyle;
import zombie.core.Styles.Style;
import zombie.core.Styles.TransparentStyle;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.ColorInfo;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoCamera;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoObjectPicker;
import zombie.iso.IsoWorld;
import zombie.iso.PlayerCamera;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.fboRenderChunk.FBORenderCutaways;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.iso.fboRenderChunk.FBORenderTrees;
import zombie.iso.fboRenderChunk.ObjectRenderInfo;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;
import zombie.iso.objects.IsoDoor;
import zombie.iso.objects.IsoTree;
import zombie.iso.sprite.IsoAnim;
import zombie.iso.sprite.IsoDirectionFrame;
import zombie.iso.sprite.IsoSprite;

/**
 * Offline parity test for Ahri Game step 3.3 (TileReplay) and step 3.5 (TileParallel + ModDrawLists splicing).
 */
public final class TileReplayCheck {
    static sun.misc.Unsafe unsafe;
    static FBORenderCell cell;
    static Method stockLevel;
    static final SpriteRenderer R = SpriteRenderer.instance;
    static int failures;
    static volatile boolean injectDrift;
    static boolean trackedStateTest;
    static IsoGridSquare workerLightChange;
    static volatile int liveCalls;
    static final Set<IsoGridSquare> blackedOutSquares = Collections.newSetFromMap(new IdentityHashMap<>());

    static final class ModCustomObject extends IsoObject {
    }

    static final class DrawSnapshot {
        final int count;
        final TextureDraw[] draws;
        final Style[] styles;

        DrawSnapshot(GenericSpriteRenderState s) {
            this.count = s.numSprites;
            this.draws = new TextureDraw[count];
            this.styles = new Style[count];
            for (int i = 0; i < count; i++) {
                this.draws[i] = cloneDraw(s.sprite[i]);
                this.styles[i] = s.style[i];
            }
        }
    }

    static final class World {
        final List<IsoChunk> chunks = new ArrayList<>();
        final List<IsoGridSquare> squares = new ArrayList<>();
        final List<IsoObject> staticObjs = new ArrayList<>();
        final List<IsoObject> ineligibleObjs = new ArrayList<>();
    }

    private static void check(boolean ok, String label) {
        System.out.println((ok ? "ok   " : "FAIL ") + label);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Throwable {
        try {
            runAll();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void runAll() throws Throwable {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        unsafe = (sun.misc.Unsafe) f.get(null);

        cell = FBORenderCell.instance;
        check(TileReplayAgent.drawPlanPatched, "DrawPlanPatch installed on FBORenderCell");
        check(TileReplayAgent.modDrawPatched, "ModDrawListsPatch installed on SpriteRenderer");

        set(IsoWorld.instance.metaGrid, "maxX", 80);
        IsoCamera.frameState.offscreenWidth = 3200;
        IsoCamera.frameState.offscreenHeight = 2300;
        IsoCamera.frameState.offX = -6000.0F;
        IsoCamera.frameState.offY = 7100.0F;
        IsoCamera.frameState.zoom = 1.0F;
        IsoCamera.frameState.camCharacterX = 120.0F;
        IsoCamera.frameState.camCharacterY = 200.0F;
        IsoCamera.frameState.camCharacterZ = 0.0F;
        if (IsoCamera.cameras[0] == null) IsoCamera.cameras[0] = make(PlayerCamera.class);
        IsoCamera.cameras[0].fixJigglyModelsX = 0.0F;
        IsoCamera.cameras[0].fixJigglyModelsY = 0.0F;
        if (IsoObjectPicker.Instance != null) IsoObjectPicker.Instance.wasDirty = false;

        stockLevel = FBORenderCell.class.getDeclaredMethod("renderOneLevel_Translucent", int.class, IsoChunk.class, int.class);
        stockLevel.setAccessible(true);

        // Prime Hook seenLo/seenHi
        World w = buildWorld(new Random(42), 8, 2);
        IsoCamera.frameState.camCharacterSquare = w.squares.get(0);
        primeSpriteStates();

        // Warm Hook level range
        runPlanned(w, false, false, false);

        // 1. Step 3.3 stationary 0-ULP parity
        TileReplay.reset();
        TileParallel.resetStats();
        TileParallel.enabled = false;
        TileReplay.enabled = true;
        ModDrawLists.active = false;

        DrawSnapshot stock1 = runStock(w, false);
        liveCalls = 0;
        DrawSnapshot planRec = runPlanned(w, false, false, false); // records entries
        int callsOnRecord = liveCalls;
        check(snapshotsEqual(stock1, planRec, 0.0F), "step 3.3 record frame matches stock bit-for-bit (" + stock1.count + " draws)");
        long recordedOnFrame1 = TileReplay.recorded;
        check(recordedOnFrame1 > 20, "step 3.3 recorded " + recordedOnFrame1 + " static objects");

        liveCalls = 0;
        DrawSnapshot planHit = runPlanned(w, false, false, false); // replays from cache
        int callsOnReplay = liveCalls;
        check(snapshotsEqual(stock1, planHit, 0.0F), "step 3.3 stationary replay matches stock 0-ULP bit-for-bit (" + planHit.count + " draws)");
        check(TileReplay.hits == recordedOnFrame1, "step 3.3 replayed " + TileReplay.hits + "/" + recordedOnFrame1 + " static objects");
        check(callsOnReplay < callsOnRecord && callsOnReplay >= w.ineligibleObjs.size(),
                "step 3.3 skipped live calls for static objects (" + callsOnRecord + " -> " + callsOnReplay + ", ineligible=" + w.ineligibleObjs.size() + ")");

        // 2. Step 3.3 camera panning (sub-pixel float shift within same camCharacterSquare)
        IsoCamera.frameState.offX += 17.5F;
        IsoCamera.frameState.offY -= 9.25F;
        DrawSnapshot stockPan = runStock(w, false);
        long hitsBeforePan = TileReplay.hits;
        DrawSnapshot planPan = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockPan, planPan, 1e-4F), "step 3.3 camera pan replay matches stock within 1e-4 px");
        check(TileReplay.hits > hitsBeforePan, "step 3.3 hit cache across smooth camera pan");
        // Verify renderX/renderY anchors stayed exact
        IsoObject sampleStatic = w.staticObjs.get(0);
        ObjectRenderInfo sInfo = sampleStatic.getRenderInfo(0);
        check(Math.abs(sInfo.renderX - (sampleStatic.sx - IsoCamera.frameState.offX)) < 1e-5F
                && Math.abs(sInfo.renderY - (sampleStatic.sy - IsoCamera.frameState.offY)) < 1e-5F,
                "step 3.3 keeps renderInfo.renderX/renderY exact on replay");

        // 3. Exact invalidation checks: lighting, cutaway, alpha fade, texture, ObjectPicker, blackedOut, camSquare
        ColorInfo li = sampleStatic.square.getLightInfo(0);
        li.r = 0.25F;
        DrawSnapshot stockLit = runStock(w, false);
        long missesBeforeLit = TileReplay.misses;
        DrawSnapshot planLit = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockLit, planLit, 1e-4F) && TileReplay.misses > missesBeforeLit,
                "invalidation: lightInfo change triggers miss and matches stock");

        byte[] cuts = (byte[]) get(sampleStatic.square, "targetPlayerCutawayFlags");
        cuts[0] = 3;
        DrawSnapshot stockCut = runStock(w, false);
        long missesBeforeCut = TileReplay.misses;
        DrawSnapshot planCut = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockCut, planCut, 1e-4F) && TileReplay.misses > missesBeforeCut,
                "invalidation: cutaway flag change triggers miss and matches stock");

        sampleStatic.alpha[0] = 0.5F; // alpha != targetAlpha -> actively fading
        DrawSnapshot stockFade = runStock(w, false);
        long ineligBeforeFade = TileReplay.ineligible;
        DrawSnapshot planFade = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockFade, planFade, 1e-4F) && TileReplay.ineligible > ineligBeforeFade,
                "invalidation: active alpha fade bypasses cache and matches stock");
        sampleStatic.alpha[0] = 1.0F;

        sampleStatic.sprite.texture = makeTex(999);
        DrawSnapshot stockTex = runStock(w, false);
        long missesBeforeTex = TileReplay.misses;
        DrawSnapshot planTex = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockTex, planTex, 1e-4F) && TileReplay.misses > missesBeforeTex,
                "invalidation: sprite texture change triggers miss and matches stock");

        if (IsoObjectPicker.Instance != null) {
            IsoObjectPicker.Instance.wasDirty = true;
            long hitsBeforePick = TileReplay.hits;
            DrawSnapshot planPick = runPlanned(w, false, false, false);
            check(snapshotsEqual(stockTex, planPick, 1e-4F) && TileReplay.hits == hitsBeforePick,
                    "invalidation: IsoObjectPicker.wasDirty bypasses replay cleanly");
            IsoObjectPicker.Instance.wasDirty = false;
        }

        blackedOutSquares.add(sampleStatic.square);
        long ineligBeforeBlack = TileReplay.ineligible;
        DrawSnapshot stockBlack = runStock(w, false);
        DrawSnapshot planBlack = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockBlack, planBlack, 1e-4F) && TileReplay.ineligible > ineligBeforeBlack,
                "invalidation: blacked-out building square bypasses replay cleanly");
        blackedOutSquares.clear();

        // 4. Step 3.5: Parallel tile draw recording on FrameWorkers + ModDrawLists boundary splicing
        TileReplay.reset();
        TileParallel.resetStats();
        TileParallel.enabled = true;
        TileReplay.enabled = true;
        ModDrawLists.active = true;
        primeModDrawLists();

        // Frame 1 records static objects into TileReplay
        DrawSnapshot stockPar = runStock(w, true);
        DrawSnapshot parRecord = runPlanned(w, true, true, false);
        check(snapshotsEqual(stockPar, parRecord, 0.0F), "step 3.5 warm frame with ModDrawLists matches stock bit-for-bit");

        // Frames 2..40 exercise FrameWorkers parallel TileDrawBuffer recording + in-place splicing + slot reuse
        boolean allEqual = true;
        boolean allUnique = true;
        for (int fIdx = 0; fIdx < 40; fIdx++) {
            boolean openModDuringLevel = (fIdx % 8 == 3);
            DrawSnapshot want = runStock(w, true);
            DrawSnapshot got = runPlanned(w, true, true, openModDuringLevel);
            if (!snapshotsEqual(want, got, 0.0F)) {
                allEqual = false;
                break;
            }
            if (!verifyNoSharedTextureDraws()) {
                allUnique = false;
                break;
            }
        }
        check(allEqual, "step 3.5: 40 parallel worker frames with ModDrawLists match stock draw-for-draw");
        check(allUnique, "step 3.5: zero shared TextureDraw instances across SpriteRenderState and TileDrawBuffers");
        check(TileParallel.workerChunksRecorded > 100 && TileParallel.splicedRuns > 50
                && TileParallel.splicedObjects > 100 && TileParallel.splicedDraws > 200,
                "step 3.5 telemetry: chunks=" + TileParallel.workerChunksRecorded
                        + ", runs=" + TileParallel.splicedRuns
                        + ", objs=" + TileParallel.splicedObjects
                        + ", draws=" + TileParallel.splicedDraws);
        check(TileParallel.spliceSkippedModDraw > 0,
                "step 3.5 respects open ModDrawLists boundaries (skipped=" + TileParallel.spliceSkippedModDraw + ")");
        check(TileReplay.verified > 0, "periodic parity self-check ran (" + TileReplay.verified + " checks)");

        // 5. Parity self-check session disable on injected drift
        injectDrift = true;
        for (int i = 0; i < 40 && TileReplay.mismatches == 0; i++) {
            runPlanned(w, false, false, false);
        }
        injectDrift = false;
        check(TileReplay.mismatches == 1 && !TileReplay.isFrameActive(),
                "parity self-check disables TileReplay for the session on mismatch");
        DrawSnapshot stockAfterDisable = runStock(w, false);
        DrawSnapshot planAfterDisable = runPlanned(w, false, false, false);
        check(snapshotsEqual(stockAfterDisable, planAfterDisable, 0.0F),
                "after session disable, stock fallback matches bit-for-bit");

        // Record with depth writes already enabled, then introduce a mod state transition after worker preparation.
        TileReplay.reset();
        TileParallel.resetStats();
        trackedStateTest = true;
        try {
            runPlanned(w, false, true, false);
            runPlanned(w, false, true, false);
            check(TileReplay.recorded > 20, "tracked-state replay has valid cached entries");
            DrawSnapshot want = runStock(w, true);
            DrawSnapshot got = runPlanned(w, true, true, false);
            check(snapshotsEqual(want, got, 0.0F), "changed GL state between worker preparation and submission matches stock");
            check(TileReplay.mismatches == 0, "GL state change did not require periodic mismatch stand-down");
        } finally {
            trackedStateTest = false;
        }

        // The worker records this tile before the earlier chunk's mod hook changes its lighting.
        TileReplay.reset();
        IsoObject lateTile = w.staticObjs.stream().filter(o -> o.square.chunk == w.chunks.get(5)).findFirst().orElseThrow();
        ColorInfo lateLight = lateTile.square.getLightInfo(0);
        float originalLight = lateLight.r;
        try {
            runPlanned(w, false, true, false);
            runPlanned(w, false, true, false);
            workerLightChange = lateTile.square;
            DrawSnapshot want = runStock(w, true);
            lateLight.r = originalLight;
            DrawSnapshot got = runPlanned(w, true, true, false);
            check(snapshotsEqual(want, got, 0.0F), "late tile lighting change revalidated after worker preparation");
        } finally {
            workerLightChange = null;
            lateLight.r = originalLight;
        }

        System.out.println(failures == 0 ? "PASS" : "FAILED (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void primeSpriteStates() {
        // Ensure SpriteRenderer states can cycle without OpenGL
        R.prePopulating();
        pushNoGl();
        R.prePopulating();
        pushNoGl();
    }

    private static void primeModDrawLists() {
        // Run one pushFrameDown cycle so ModDrawLists.finishSeen is armed
        R.prePopulating();
        pushNoGl();
    }

    private static void pushNoGl() {
        ModDrawLists.finish(R);
        R.states.movePopulatingToReady();
        R.states.moveReadyToRendering();
    }

    static DrawSnapshot runStock(World w, boolean withMods) throws Throwable {
        R.prePopulating();
        if (trackedStateTest) zombie.core.opengl.GLState.startFrame();
        chunkList().clear();
        chunkList().addAll(w.chunks);
        FBORenderTrees.current = FBORenderTrees.alloc();
        FBORenderTrees.current.init();
        for (int z = 0; z <= 1; z++) {
            for (int ci = 0; ci < w.chunks.size(); ci++) {
                if (withMods && ci == 2) {
                    emitModStretch(z * 100 + ci);
                }
                stockLevel.invoke(cell, 0, w.chunks.get(ci), z);
            }
        }
        DrawSnapshot snap = new DrawSnapshot(R.states.getPopulating());
        pushNoGl();
        return snap;
    }

    static DrawSnapshot runPlanned(World w, boolean withMods, boolean withModLists, boolean openModOnChunk4) throws Throwable {
        R.prePopulating();
        if (trackedStateTest) zombie.core.opengl.GLState.startFrame();
        chunkList().clear();
        chunkList().addAll(w.chunks);
        FBORenderTrees.current = FBORenderTrees.alloc();
        FBORenderTrees.current.init();
        Hook.fork(cell, 0);
        settle();
        for (int z = 0; z <= 1; z++) {
            for (int ci = 0; ci < w.chunks.size(); ci++) {
                if (withMods && ci == 2) {
                    if (withModLists) ModDrawLists.begin();
                    emitModStretch(z * 100 + ci);
                    if (withModLists) ModDrawLists.end();
                }
                boolean wrap = withModLists && openModOnChunk4 && ci == 4;
                if (wrap) ModDrawLists.begin();
                Hook.level(cell, 0, w.chunks.get(ci), z);
                if (wrap) ModDrawLists.end();
            }
        }
        Hook.finish();
        ModDrawLists.finish(R);
        DrawSnapshot snap = new DrawSnapshot(R.states.getPopulating());
        R.states.movePopulatingToReady();
        R.states.moveReadyToRendering();
        return snap;
    }

    private static void emitModStretch(int tag) {
        if (trackedStateTest) zombie.IndieGL.glDepthMask(false);
        if (workerLightChange != null) workerLightChange.getLightInfo(0).r = 0.125f;
        GenericSpriteRenderState s = R.states.getPopulatingActiveState();
        s.CheckSpriteSlots();
        TextureDraw d = s.sprite[s.numSprites];
        d.reset();
        d.type = TextureDraw.Type.glDepthFunc;
        d.a = 515 + (tag & 3);
        s.style[s.numSprites] = TransparentStyle.instance;
        s.numSprites++;
    }

    public static boolean isBlackedOut(IsoGridSquare sq) {
        return blackedOutSquares.contains(sq);
    }

    /** Mock FBORenderCell.renderTranslucent(IsoObject) that emits realistic TextureDraws. */
    public static void emitObject(IsoObject obj) {
        liveCalls++;
        GenericSpriteRenderState state = R.states.getPopulatingActiveState();
        if (state == null) return;
        IsoGridSquare sq = obj.square;
        ObjectRenderInfo info = obj.getRenderInfo(0);
        if (info != null) {
            info.renderX = obj.sx - IsoCamera.frameState.offX;
            info.renderY = obj.sy - IsoCamera.frameState.offY;
        }
        if (obj instanceof IsoTree) {
            return; // trees queue to FBORenderTrees, not direct TextureDraw
        }

        if (trackedStateTest) zombie.IndieGL.glDepthMask(true);

        // 1. State command (glBlendFunc)
        state.CheckSpriteSlots();
        TextureDraw b = state.sprite[state.numSprites];
        b.reset();
        b.type = TextureDraw.Type.glBlendFunc;
        b.a = 770;
        b.b = 771;
        state.style[state.numSprites] = TransparentStyle.instance;
        state.numSprites++;

        // 2. Quad draw (glDraw) using camera offX/offY, lightInfo, alpha, cutaway, sprite texture
        state.CheckSpriteSlots();
        TextureDraw d = state.sprite[state.numSprites];
        d.reset();
        d.type = TextureDraw.Type.glDraw;
        float sx = obj.sx - IsoCamera.frameState.offX;
        float sy = obj.sy - IsoCamera.frameState.offY;
        if (injectDrift) sx += 4.0F;
        d.x0 = sx;
        d.x1 = sx + 64.0F;
        d.x2 = sx + 64.0F;
        d.x3 = sx;
        d.y0 = sy;
        d.y1 = sy;
        d.y2 = sy + 128.0F;
        d.y3 = sy + 128.0F;
        d.u0 = 0.0F;
        d.u1 = 1.0F;
        d.u2 = 1.0F;
        d.u3 = 0.0F;
        d.v0 = 0.0F;
        d.v1 = 0.0F;
        d.v2 = 1.0F;
        d.v3 = 1.0F;
        d.z = (sq.x + sq.y) * 0.001F;
        d.chunkDepth = sq.z * 0.05F;
        d.tex = obj.sprite != null ? obj.sprite.texture : null;
        ColorInfo li = sq.getLightInfo(0);
        float r = li != null ? li.r : 1.0F;
        float g = li != null ? li.g : 1.0F;
        float bl = li != null ? li.b : 1.0F;
        float a = obj.alpha != null && obj.alpha.length > 0 ? obj.alpha[0] : 1.0F;
        byte cut = 0;
        try {
            byte[] cf = (byte[]) get(sq, "targetPlayerCutawayFlags");
            if (cf != null && cf.length > 0) cut = cf[0];
        } catch (Exception ignored) {}
        int col = ((int) (a * 255.0F) << 24)
                | ((int) (bl * 255.0F) << 16)
                | ((int) (g * 255.0F) << 8)
                | ((int) (r * 255.0F) ^ (cut & 0xFF));
        d.col0 = d.col1 = d.col2 = d.col3 = col;
        d.singleCol = true;
        state.style[state.numSprites] = (sq.x & 1) == 0 ? TransparentStyle.instance : AdditiveStyle.instance;
        state.numSprites++;
    }

    static boolean verifyNoSharedTextureDraws() throws Exception {
        Set<TextureDraw> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        SpriteRenderState[] allStates = new SpriteRenderState[] {
            R.states.getPopulating(), R.states.getReady(), R.states.getRendering()
        };
        for (SpriteRenderState s : allStates) {
            if (s == null) continue;
            for (TextureDraw d : s.sprite) {
                if (d != null && !seen.add(d)) return false;
            }
        }
        Field pf = Hook.class.getDeclaredField("plans");
        pf.setAccessible(true);
        Object[] plans = (Object[]) pf.get(null);
        if (plans != null) {
            Field df = Class.forName("com.pzoptimizer.drawplan.Plan").getDeclaredField("drawBuf");
            df.setAccessible(true);
            for (Object p : plans) {
                if (p == null) continue;
                GenericSpriteRenderState buf = (GenericSpriteRenderState) df.get(p);
                if (buf == null) continue;
                for (TextureDraw d : buf.sprite) {
                    if (d != null && !seen.add(d)) return false;
                }
            }
        }
        return true;
    }

    static World buildWorld(Random r, int chunkCount, int levels) throws Exception {
        World w = new World();
        Texture[] textures = new Texture[6];
        for (int i = 0; i < textures.length; i++) textures[i] = makeTex(i);

        for (int n = 0; n < chunkCount; n++) {
            IsoChunk c = make(IsoChunk.class);
            c.wx = 10 + n % 4;
            c.wy = 20 + n / 4;
            c.minLevel = 0;
            c.maxLevel = levels - 1;
            c.squares = new IsoGridSquare[levels][64];
            put(c, IsoChunk.class, "cutawayData", new FBORenderCutaways.ChunkLevelsData(c));
            put(c, IsoChunk.class, "renderLevels", new FBORenderLevels[4]);
            FBORenderLevels render = c.getRenderLevels(0);
            for (Object two : (Object[]) get(render, "fbos")) {
                if (two != null) set(two, "onScreen", true);
            }
            for (int z = 0; z < levels; z++) {
                byte[] flags = c.getCutawayDataForLevel(z).squareFlags[0];
                for (int i = 0; i < 64; i++) {
                    flags[i] = 3;
                    IsoGridSquare sq = makeSquare(c, c.wx * 8 + i % 8, c.wy * 8 + i / 8, z, r);
                    c.squares[z][i] = sq;
                    w.squares.add(sq);
                    if (i % 5 == 0) {
                        addObjects(w, sq, r, textures, i);
                        render.getCachedSquares_TranslucentNonFloor(z).add(sq);
                    }
                }
            }
            w.chunks.add(c);
        }
        return w;
    }

    static IsoGridSquare makeSquare(IsoChunk c, int x, int y, int z, Random r) throws Exception {
        IsoGridSquare sq = make(IsoGridSquare.class);
        sq.x = x;
        sq.y = y;
        sq.z = z;
        sq.chunk = c;
        put(sq, IsoGridSquare.class, "objects", new ArrayList<IsoObject>());
        put(sq, IsoGridSquare.class, "worldObjects", new ArrayList<>());
        ColorInfo[] lights = new ColorInfo[4];
        lights[0] = new ColorInfo(0.6F + r.nextFloat() * 0.4F, 0.5F + r.nextFloat() * 0.5F, 0.7F, 1.0F);
        put(sq, IsoGridSquare.class, "lightInfo", lights);
        put(sq, IsoGridSquare.class, "targetPlayerCutawayFlags", new byte[4]);
        set(sq, "cachedScreenValue", 0);
        set(sq, "hasTree", false);
        return sq;
    }

    static void addObjects(World w, IsoGridSquare sq, Random r, Texture[] textures, int idx) throws Exception {
        // 2-3 eligible plain static IsoObjects per square (tests contiguous run splicing)
        int nStatic = 2 + (idx & 1);
        for (int k = 0; k < nStatic; k++) {
            IsoObject obj = makePlainObject(sq, textures[r.nextInt(textures.length)], ObjectRenderLayer.Translucent, false, false, false);
            sq.getObjects().add(obj);
            w.staticObjs.add(obj);
        }
        // Mix in ineligible objects on some squares
        int mod = idx % 20;
        if (mod == 0) {
            IsoTree tree = make(IsoTree.class);
            initCommon(tree, sq, textures[0], ObjectRenderLayer.Translucent);
            sq.getObjects().add(tree);
            w.ineligibleObjs.add(tree);
        } else if (mod == 5) {
            IsoDoor door = make(IsoDoor.class);
            initCommon(door, sq, textures[1], ObjectRenderLayer.Translucent);
            sq.getObjects().add(door);
            w.ineligibleObjs.add(door);
        } else if (mod == 10) {
            ModCustomObject modObj = make(ModCustomObject.class);
            initCommon(modObj, sq, textures[2], ObjectRenderLayer.Translucent);
            sq.getObjects().add(modObj);
            w.ineligibleObjs.add(modObj);
        } else if (mod == 15) {
            IsoObject animObj = makePlainObject(sq, textures[3], ObjectRenderLayer.Translucent, true, false, false);
            sq.getObjects().add(animObj);
            w.ineligibleObjs.add(animObj);
            IsoObject wallObj = makePlainObject(sq, textures[4], ObjectRenderLayer.Translucent, false, true, false);
            sq.getObjects().add(wallObj);
            w.ineligibleObjs.add(wallObj);
            IsoObject fadeObj = makePlainObject(sq, textures[5], ObjectRenderLayer.TranslucentSE, false, false, true);
            sq.getObjects().add(fadeObj);
            w.ineligibleObjs.add(fadeObj);
        }
    }

    static IsoObject makePlainObject(
            IsoGridSquare sq, Texture tex, ObjectRenderLayer layer, boolean animated, boolean wall, boolean fading) throws Exception {
        IsoObject obj = make(IsoObject.class);
        initCommon(obj, sq, tex, layer);
        if (animated) {
            IsoAnim anim = make(IsoAnim.class);
            anim.framesArray = new IsoDirectionFrame[2];
            obj.sprite.currentAnim = anim;
        }
        if (wall) {
            obj.sprite.cutN = true;
        }
        if (fading) {
            obj.alpha[0] = 0.4F;
        }
        return obj;
    }

    static void initCommon(IsoObject obj, IsoGridSquare sq, Texture tex, ObjectRenderLayer layer) throws Exception {
        obj.square = sq;
        obj.sprite = make(IsoSprite.class);
        obj.sprite.texture = tex;
        set(obj.sprite, "properties", new zombie.core.properties.PropertyContainer());
        set(obj.sprite, "tileType", IsoObjectType.MAX);
        obj.alpha = new float[] { 1.0F, 1.0F, 1.0F, 1.0F };
        set(obj, "targetAlpha", new float[] { 1.0F, 1.0F, 1.0F, 1.0F });
        obj.tintr = obj.tintg = obj.tintb = 1.0F;
        obj.sx = sq.x * 32.0F;
        obj.sy = sq.y * 16.0F;
        set(obj, "doRender", true);
        ObjectRenderInfo[] infos = new ObjectRenderInfo[4];
        ObjectRenderInfo info = infos[0] = new ObjectRenderInfo(obj);
        info.layer = layer;
        info.targetAlpha = 1.0F;
        info.cutawayOutline = false;
        put(obj, IsoObject.class, "renderInfo", infos);
    }

    static Texture makeTex(int id) throws Exception {
        Texture t = make(Texture.class);
        set(t, "width", 64);
        set(t, "height", 128);
        set(t, "widthOrig", 64);
        set(t, "heightOrig", 128);
        return t;
    }

    static boolean snapshotsEqual(DrawSnapshot a, DrawSnapshot b, float xyEps) {
        if (a.count != b.count) {
            System.out.println("  count mismatch: " + a.count + " vs " + b.count);
            return false;
        }
        for (int i = 0; i < a.count; i++) {
            if (a.styles[i] != b.styles[i]) {
                System.out.println("  style mismatch at " + i);
                return false;
            }
            if (!drawEquals(a.draws[i], b.draws[i], xyEps)) {
                System.out.println("  draw mismatch at " + i + " (" + a.draws[i].type + " vs " + b.draws[i].type + ")");
                return false;
            }
        }
        return true;
    }

    static boolean drawEquals(TextureDraw a, TextureDraw b, float eps) {
        if (a.type != b.type) return false;
        if (a.type == TextureDraw.Type.glDepthFunc || a.type == TextureDraw.Type.glDepthMask) return a.a == b.a;
        if (a.type == TextureDraw.Type.glBlendFunc) return a.a == b.a && a.b == b.b;
        if (a.flipped != b.flipped || a.singleCol != b.singleCol) return false;
        if (a.col0 != b.col0 || a.col1 != b.col1 || a.col2 != b.col2 || a.col3 != b.col3) return false;
        if (a.tex != b.tex || a.tex1 != b.tex1 || a.tex2 != b.tex2) return false;
        if (Float.floatToRawIntBits(a.z) != Float.floatToRawIntBits(b.z)) return false;
        if (Float.floatToRawIntBits(a.chunkDepth) != Float.floatToRawIntBits(b.chunkDepth)) return false;
        if (eps == 0.0F) {
            return Float.floatToRawIntBits(a.x0) == Float.floatToRawIntBits(b.x0)
                    && Float.floatToRawIntBits(a.x1) == Float.floatToRawIntBits(b.x1)
                    && Float.floatToRawIntBits(a.x2) == Float.floatToRawIntBits(b.x2)
                    && Float.floatToRawIntBits(a.x3) == Float.floatToRawIntBits(b.x3)
                    && Float.floatToRawIntBits(a.y0) == Float.floatToRawIntBits(b.y0)
                    && Float.floatToRawIntBits(a.y1) == Float.floatToRawIntBits(b.y1)
                    && Float.floatToRawIntBits(a.y2) == Float.floatToRawIntBits(b.y2)
                    && Float.floatToRawIntBits(a.y3) == Float.floatToRawIntBits(b.y3);
        }
        return Math.abs(a.x0 - b.x0) <= eps && Math.abs(a.x1 - b.x1) <= eps
                && Math.abs(a.x2 - b.x2) <= eps && Math.abs(a.x3 - b.x3) <= eps
                && Math.abs(a.y0 - b.y0) <= eps && Math.abs(a.y1 - b.y1) <= eps
                && Math.abs(a.y2 - b.y2) <= eps && Math.abs(a.y3 - b.y3) <= eps;
    }

    static TextureDraw cloneDraw(TextureDraw s) {
        TextureDraw d = new TextureDraw();
        d.type = s.type;
        d.flipped = s.flipped;
        d.a = s.a;
        d.b = s.b;
        d.c = s.c;
        d.d = s.d;
        d.f1 = s.f1;
        d.col0 = s.col0;
        d.col1 = s.col1;
        d.col2 = s.col2;
        d.col3 = s.col3;
        d.x0 = s.x0;
        d.x1 = s.x1;
        d.x2 = s.x2;
        d.x3 = s.x3;
        d.y0 = s.y0;
        d.y1 = s.y1;
        d.y2 = s.y2;
        d.y3 = s.y3;
        d.u0 = s.u0;
        d.u1 = s.u1;
        d.u2 = s.u2;
        d.u3 = s.u3;
        d.v0 = s.v0;
        d.v1 = s.v1;
        d.v2 = s.v2;
        d.v3 = s.v3;
        d.z = s.z;
        d.chunkDepth = s.chunkDepth;
        d.tex = s.tex;
        d.tex1 = s.tex1;
        d.tex2 = s.tex2;
        d.singleCol = s.singleCol;
        return d;
    }

    static void settle() throws Exception {
        Field f = Hook.class.getDeclaredField("buildJob");
        f.setAccessible(true);
        FrameWorkers.Job job = (FrameWorkers.Job) f.get(null);
        if (job != null) job.join();
    }

    @SuppressWarnings("unchecked")
    static ArrayList<IsoChunk> chunkList() throws Exception {
        return (ArrayList<IsoChunk>) get(((Object[]) get(cell, "perPlayerData"))[0], "chunksWithTranslucentNonFloor");
    }

    @SuppressWarnings("unchecked")
    static <T> T make(Class<T> type) throws Exception {
        return (T) unsafe.allocateInstance(type);
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        throw new NoSuchFieldException(type + "." + name);
    }

    static Object get(Object o, String name) throws Exception {
        return field(o.getClass(), name).get(o);
    }

    static void set(Object o, String name, Object value) throws Exception {
        field(o.getClass(), name).set(o, value);
    }

    static void put(Object o, Class<?> owner, String name, Object value) throws Exception {
        unsafe.putObject(o, unsafe.objectFieldOffset(field(owner, name)), value);
    }
}
