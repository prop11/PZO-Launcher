package com.pzoptimizer.drawplan;

import com.pzoptimizer.AhriGame;
import com.pzoptimizer.ModDrawLists;
import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.ViewpointStanddownGovernor;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import zombie.characters.IsoPlayer;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.Style;
import zombie.core.math.PZMath;
import zombie.core.opengl.RenderSettings;
import zombie.core.opengl.GLState;
import zombie.core.opengl.IOpenGLState;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.textures.ColorInfo;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.debug.DebugOptions;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoObjectPicker;
import zombie.iso.PlayerCamera;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.fboRenderChunk.FBORenderCutaways;
import zombie.iso.fboRenderChunk.FBORenderObjectHighlight;
import zombie.iso.fboRenderChunk.FBORenderObjectOutline;
import zombie.iso.fboRenderChunk.ObjectRenderInfo;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;
import zombie.iso.sprite.IsoAnim;
import zombie.iso.sprite.IsoSprite;

/**
 * Ahri Game step 3.3: replay recorded TextureDraw sequences for unchanged static
 * translucent IsoObjects instead of walking IsoObject/IsoSprite rendering each frame.
 *
 * Concurrency contract with TileParallel (step 3.5):
 * The committed cache table is immutable between beginFrame() and commitPending().
 * Workers on FrameWorkers read the committed table without locking; game-thread misses
 * queue new entries into pendingWrites and commit them only after Hook.join().
 */
public final class TileReplay {
    private static final boolean PROP_ON = !"false".equalsIgnoreCase(System.getProperty("pzo.ahriTileReplay", "true"));
    private static final int TABLE_BITS = 12;
    private static final int TABLE_SIZE = 1 << TABLE_BITS;
    private static final int TABLE_MASK = TABLE_SIZE - 1;
    private static final int MAX_DRAWS = 16;
    private static final int MAX_PENDING = 512;
    private static final int VERIFY_EVERY = 256;
    private static final int STALE_FRAMES = 240;

    public static volatile boolean enabled = PROP_ON;
    static volatile boolean failed;

    // Committed table: mutated ONLY on the game thread outside the worker window
    private static final Entry[] table = new Entry[TABLE_SIZE];

    // Game-thread pending registrations buffered while workers may be reading table
    private static final Entry[] pending = new Entry[MAX_PENDING];
    private static int pendingCount;

    // Frame state captured once at beginFrame() on the game thread, read-only for workers
    static volatile boolean frameActive;
    static long frameEpoch;
    static long frameNumber;
    private static long lastFrameStamp;
    private static IsoGridSquare lastCamSquare;
    static float frameOffX;
    static float frameOffY;
    static float frameShiftX;
    static float frameShiftY;
    static FBORenderCell frameCell;
    static Object framePpd;

    // Scratch draw comparison buffer for periodic parity self-check (game thread only)
    private static final TextureDraw[] verifyDraws = new TextureDraw[MAX_DRAWS];
    private static final Style[] verifyStyles = new Style[MAX_DRAWS];
    private static int hitsUntilVerify = VERIFY_EVERY;

    // Telemetry counters
    public static long hits;
    public static long misses;
    public static long recorded;
    public static long ineligible;
    public static long verified;
    public static long mismatches;

    private static volatile int handlesState;
    private static MethodHandle mhCutawayFlags;
    private static MethodHandle mhObscuring;
    private static MethodHandle mhCellPpd;

    private TileReplay() {}

    static final class Entry {
        final IsoObject object;
        final long epoch;
        long lastUsedFrame;

        // Object & square invalidation stamp
        final IsoGridSquare square;
        final IsoSprite sprite;
        final Texture texture;
        final ObjectRenderLayer layer;
        final int alphaBits;
        final int targetAlphaBits;
        final int lightR;
        final int lightG;
        final int lightB;
        final int lightA;
        final byte cutawayFlag;
        final int customColorHash;
        final int tintHash;
        final int offsetHash;
        final boolean useSnow;
        final float recordedShiftX;
        final float recordedShiftY;
        final float objSx;
        final float objSy;
        final long carriedState;
        final int[] glState;

        // Recorded pure draw sequence
        final int count;
        final TextureDraw[] draws;
        final Style[] styles;

        Entry(
                IsoObject object,
                long epoch,
                long frameNum,
                IsoGridSquare square,
                IsoSprite sprite,
                Texture texture,
                ObjectRenderLayer layer,
                int alphaBits,
                int targetAlphaBits,
                int lightR,
                int lightG,
                int lightB,
                int lightA,
                byte cutawayFlag,
                int customColorHash,
                int tintHash,
                int offsetHash,
                boolean useSnow,
                float shiftX,
                float shiftY,
                float objSx,
                float objSy,
                long carriedState,
                int[] glState,
                int count,
                TextureDraw[] draws,
                Style[] styles) {
            this.object = object;
            this.epoch = epoch;
            this.lastUsedFrame = frameNum;
            this.square = square;
            this.sprite = sprite;
            this.texture = texture;
            this.layer = layer;
            this.alphaBits = alphaBits;
            this.targetAlphaBits = targetAlphaBits;
            this.lightR = lightR;
            this.lightG = lightG;
            this.lightB = lightB;
            this.lightA = lightA;
            this.cutawayFlag = cutawayFlag;
            this.customColorHash = customColorHash;
            this.tintHash = tintHash;
            this.offsetHash = offsetHash;
            this.useSnow = useSnow;
            this.recordedShiftX = shiftX;
            this.recordedShiftY = shiftY;
            this.objSx = objSx;
            this.objSy = objSy;
            this.carriedState = carriedState;
            this.glState = glState;
            this.count = count;
            this.draws = draws;
            this.styles = styles;
        }
    }

    /** Exact game-thread GLState values, including dirty flags. Cached draws may only leave this state unchanged. */
    private static final class GameGLState {
        private record Value(Object owner, VarHandle handle, Class<?> type) {
            int read() {
                if (type == boolean.class) return (boolean) handle.get(owner) ? 1 : 0;
                if (type == float.class) return Float.floatToRawIntBits((float) handle.get(owner));
                return (int) handle.get(owner);
            }
        }

        static final Value[] fields = bind();
        static final int[] before = new int[fields.length + 1];
        static final int[] after = new int[fields.length + 1];

        private static Value[] bind() {
            try {
                var lookup = MethodHandles.lookup();
                var base = MethodHandles.privateLookupIn(IOpenGLState.class, lookup);
                VarHandle dirty = base.unreflectVarHandle(IOpenGLState.class.getDeclaredField("dirty"));
                VarHandle current = base.unreflectVarHandle(IOpenGLState.class.getDeclaredField("currentValue"));
                var values = new ArrayList<Value>();
                for (var field : GLState.class.getFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) || !IOpenGLState.class.isAssignableFrom(field.getType())) continue;
                    Object state = field.get(null);
                    values.add(new Value(state, dirty, boolean.class));
                    Object value = current.get(state);
                    var valueLookup = MethodHandles.privateLookupIn(value.getClass(), lookup);
                    for (var member : value.getClass().getDeclaredFields()) {
                        if (Modifier.isStatic(member.getModifiers())) continue;
                        Class<?> type = member.getType();
                        if (type != boolean.class && type != float.class && type != int.class) return new Value[0];
                        values.add(new Value(value, valueLookup.unreflectVarHandle(member), type));
                    }
                }
                return values.toArray(new Value[0]);
            } catch (Throwable t) {
                PZOLogger.warn("[TileReplay] Could not read game GL state; using stock tile draws: " + t);
                return new Value[0];
            }
        }

        static int[] capture(int[] target) {
            if (fields.length == 0) return null;
            for (int i = 0; i < fields.length; i++) target[i] = fields[i].read();
            target[fields.length] = SpriteRenderer.glBlendfuncEnabled ? 1 : 0;
            return target;
        }
    }

    static int[] captureGLState() {
        return GameGLState.capture(GameGLState.before);
    }

    static boolean stateMatches(Entry e, long carried, int[] gl) {
        return gl != null && e.carriedState == carried && Arrays.equals(e.glState, gl);
    }

    private static boolean ensureHandles() {
        int s = handlesState;
        if (s != 0) return s > 0;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            var sqLookup = MethodHandles.privateLookupIn(IsoGridSquare.class, lookup);
            var fCut = IsoGridSquare.class.getDeclaredField("targetPlayerCutawayFlags");
            fCut.setAccessible(true);
            mhCutawayFlags = sqLookup.unreflectGetter(fCut)
                    .asType(MethodType.methodType(byte[].class, IsoGridSquare.class));

            var cellLookup = MethodHandles.privateLookupIn(FBORenderCell.class, lookup);
            var fPpd = FBORenderCell.class.getDeclaredField("perPlayerData");
            fPpd.setAccessible(true);
            mhCellPpd = cellLookup.unreflectGetter(fPpd)
                    .asType(MethodType.methodType(Object[].class, FBORenderCell.class));

            Class<?> ppdClass = Class.forName(
                    "zombie.iso.fboRenderChunk.FBORenderCell$PerPlayerData",
                    false,
                    FBORenderCell.class.getClassLoader());
            var ppdLookup = MethodHandles.privateLookupIn(ppdClass, lookup);
            mhObscuring = ppdLookup.findSpecial(
                    ppdClass,
                    "isSquareObscuringPlayer",
                    MethodType.methodType(boolean.class, IsoGridSquare.class),
                    ppdClass).asType(MethodType.methodType(boolean.class, Object.class, IsoGridSquare.class));

            handlesState = 1;
            return true;
        } catch (Throwable t) {
            handlesState = -1;
            PZOLogger.warn("[TileReplay] Could not bind game fields, staying off: " + t);
            return false;
        }
    }

    public static boolean isFrameActive() {
        return frameActive && !failed && enabled && AhriGame.on();
    }

    /** Game thread only: call at frame start (Hook.fork) before workers are dispatched. */
    public static void beginFrame(Object cellObj, int player, float offX, float offY) {
        commitPending();
        frameActive = false;
        if (!enabled || failed || !AhriGame.on() || player != 0) return;
        if (ViewpointStanddownGovernor.ownViewNow()) return;
        if (!(cellObj instanceof FBORenderCell cell)) return;
        if (!ensureHandles()) return;

        try {
            if (IsoPlayer.numPlayers > 1) return;
            if (SpriteRenderer.instance == null || SpriteRenderer.instance.states == null) return;
            GenericSpriteRenderState activeState = SpriteRenderer.instance.states.getPopulatingActiveState();
            if (activeState == null) return;
            if (ModDrawLists.isOpen()) return;
            if (IsoObjectPicker.Instance != null && IsoObjectPicker.Instance.wasDirty) return;
            if (FBORenderObjectHighlight.getInstance() != null && FBORenderObjectHighlight.getInstance().isRendering()) return;
            if (FBORenderObjectOutline.getInstance() != null && FBORenderObjectOutline.getInstance().isRendering()) return;

            IsoCamera.FrameState fs = IsoCamera.frameState;
            if (fs == null) return;

            int camChunkX = PZMath.fastfloor(fs.camCharacterX / 8.0F);
            int camChunkY = PZMath.fastfloor(fs.camCharacterY / 8.0F);
            int camZ = PZMath.fastfloor(fs.camCharacterZ);
            float zoom = fs.zoom;

            float ambient = 1.0F;
            try {
                RenderSettings rs = RenderSettings.getInstance();
                if (rs != null) ambient = rs.getAmbientForPlayer(0);
            } catch (Throwable ignored) {
                ambient = 1.0F;
            }

            int debugMask = 0;
            try {
                DebugOptions dbg = DebugOptions.instance;
                if (dbg != null) {
                    if (dbg.fboRenderChunk.nolighting.getValue()) debugMask |= 1;
                    if (dbg.fboRenderChunk.depthTestAll.getValue()) debugMask |= 2;
                    if (dbg.terrain.renderTiles.isoGridSquare.objects.getValue()) debugMask |= 4;
                    if (dbg.terrain.renderTiles.isoGridSquare.doorsAndWalls.getValue()) debugMask |= 8;
                }
            } catch (Throwable ignored) {
                debugMask = 4;
            }

            long stamp = (long) camChunkX * 0x9E3779B97F4A7C15L;
            stamp = (stamp ^ camChunkY) * 0xBF58476D1CE4E5B9L;
            stamp = (stamp ^ camZ) * 0x94D049BB133111EBL;
            stamp = (stamp ^ Float.floatToRawIntBits(zoom)) * 0x9E3779B97F4A7C15L;
            stamp = (stamp ^ Float.floatToRawIntBits(ambient)) * 0xBF58476D1CE4E5B9L;
            stamp = (stamp ^ debugMask) * 0x94D049BB133111EBL;

            IsoGridSquare camSquare = fs.camCharacterSquare;
            if (stamp != lastFrameStamp || camSquare != lastCamSquare) {
                lastFrameStamp = stamp;
                lastCamSquare = camSquare;
                frameEpoch++;
            }

            float jigX = 0.0F;
            float jigY = 0.0F;
            if (IsoCamera.cameras != null && IsoCamera.cameras.length > 0 && IsoCamera.cameras[0] != null) {
                PlayerCamera pc = IsoCamera.cameras[0];
                jigX = pc.fixJigglyModelsX * zoom;
                jigY = pc.fixJigglyModelsY * zoom;
            }

            Object[] ppds = (Object[]) mhCellPpd.invokeExact(cell);
            framePpd = (ppds != null && ppds.length > 0) ? ppds[0] : null;
            frameCell = cell;
            frameOffX = offX;
            frameOffY = offY;
            frameShiftX = -offX + jigX;
            frameShiftY = -offY + jigY;
            frameNumber++;

            if ((frameNumber & 255L) == 0L) {
                evictStale();
            }

            frameActive = true;
        } catch (Throwable t) {
            frameActive = false;
        }
    }

    /** Game thread only: commit pending newly recorded entries after workers join. */
    public static void commitPending() {
        int n = pendingCount;
        if (n == 0) return;
        for (int i = 0; i < n; i++) {
            Entry e = pending[i];
            pending[i] = null;
            if (e != null) {
                insertEntry(e);
            }
        }
        pendingCount = 0;
    }

    private static void insertEntry(Entry e) {
        int s0 = slot(e.object);
        int s1 = (s0 + 1) & TABLE_MASK;
        Entry e0 = table[s0];
        if (e0 == null || e0.object == e.object || e0.epoch != frameEpoch) {
            table[s0] = e;
            return;
        }
        Entry e1 = table[s1];
        if (e1 == null || e1.object == e.object || e1.epoch != frameEpoch) {
            table[s1] = e;
            return;
        }
        if (e0.lastUsedFrame <= e1.lastUsedFrame) {
            table[s0] = e;
        } else {
            table[s1] = e;
        }
    }

    private static Entry findEntry(IsoObject obj) {
        int s0 = slot(obj);
        Entry e0 = table[s0];
        if (e0 != null && e0.object == obj) return e0;
        Entry e1 = table[(s0 + 1) & TABLE_MASK];
        if (e1 != null && e1.object == obj) return e1;
        return null;
    }

    /** Game thread only: clear all cached entries and reset epoch (tests / world unload). */
    public static void reset() {
        commitPending();
        Arrays.fill(table, null);
        frameActive = false;
        frameEpoch++;
        frameNumber = 0;
        lastFrameStamp = 0L;
        lastCamSquare = null;
        hitsUntilVerify = VERIFY_EVERY;
        failed = false;
        hits = 0;
        misses = 0;
        recorded = 0;
        ineligible = 0;
        verified = 0;
        mismatches = 0;
    }

    private static void evictStale() {
        long cutoff = frameNumber - STALE_FRAMES;
        for (int i = 0; i < TABLE_SIZE; i++) {
            Entry e = table[i];
            if (e != null && (e.epoch != frameEpoch || e.lastUsedFrame < cutoff)) {
                table[i] = null;
            }
        }
    }

    private static int slot(IsoObject obj) {
        int h = System.identityHashCode(obj);
        h ^= (h >>> 16);
        return h & TABLE_MASK;
    }

    /**
     * Thread-safe read-only check + lookup used by both game thread and FrameWorkers (TileParallel).
     * Returns a valid Entry if and only if every invalidation input matches bit-for-bit.
     */
    static Entry lookupReadOnly(Object objRaw, Object sqRaw, Object renderInfoRaw) {
        if (!isFrameActive()) return null;
        if (objRaw == null || objRaw.getClass() != IsoObject.class) return null;
        IsoObject obj = (IsoObject) objRaw;
        Entry e = findEntry(obj);
        if (e == null || e.epoch != frameEpoch) return null;
        if (!(sqRaw instanceof IsoGridSquare sq) || sq != e.square) return null;
        if (!(renderInfoRaw instanceof ObjectRenderInfo info) || info.layer != e.layer) return null;
        if (!isStaticEligible(obj, sq, info, false)) return null;
        if (!stampMatches(e, obj, sq, info)) return null;
        return e;
    }

    static boolean validForSplice(Entry e, IsoGridSquare sq, ObjectRenderInfo info) {
        return isFrameActive() && e != null && e.object.square == sq && lookupReadOnly(e.object, sq, info) == e
                && isStaticEligible(e.object, sq, info, true);
    }

    private static boolean isStaticEligible(IsoObject obj, IsoGridSquare sq, ObjectRenderInfo info, boolean checkDynamicWorld) {
        if (obj.getClass() != IsoObject.class) return false;
        IsoSprite sp = obj.sprite;
        if (sp == null || sp.getProperties() == null) return false;
        if (!obj.getDoRender() || obj.isSceneCulled() || obj.isSpriteInvisible()) return false;
        if (sp.cutN || sp.cutW || sp.solidfloor) return false;
        if (sp.getRoofProperties() != null) return false;
        if (sp.getProperties().has(IsoFlagType.transparentFloor)) return false;

        IsoObjectType type = sp.getTileType();
        if (type == IsoObjectType.doorFrW || type == IsoObjectType.doorW
                || type == IsoObjectType.doorFrN || type == IsoObjectType.doorN
                || type == IsoObjectType.WestRoofB || type == IsoObjectType.WestRoofM
                || type == IsoObjectType.WestRoofT) {
            return false;
        }

        IsoAnim anim = sp.currentAnim;
        if (anim != null && anim.framesArray != null && anim.framesArray.length > 1) return false;

        if (obj.attachedAnimSprite != null && !obj.attachedAnimSprite.isEmpty()) return false;
        if (obj.overlaySprite != null) return false;
        if (obj.getWindRenderEffects() != null) return false;
        if (obj.getObjectRenderEffectsToApply() != null) return false;
        if (obj.hasAnimatedAttachments()) return false;
        if (obj.isBlink() || obj.isHighlighted(0) || obj.isOutlineHighlight(0)) return false;
        if (info.cutawayOutline) return false;

        if (obj.alpha == null || obj.alpha.length == 0) return false;
        float a = obj.alpha[0];
        float ta = obj.getTargetAlpha(0);
        if (a <= 0.0F || a != ta || ta != info.targetAlpha) return false;

        if (checkDynamicWorld) {
            if (IsoObjectPicker.Instance != null && IsoObjectPicker.Instance.wasDirty) return false;
            if (FBORenderObjectHighlight.getInstance() != null && FBORenderObjectHighlight.getInstance().isRendering()) return false;
            if (FBORenderObjectOutline.getInstance() != null && FBORenderObjectOutline.getInstance().isRendering()) return false;
            FBORenderCell cell = frameCell;
            if (cell != null) {
                if (cell.renderWindowFrameOutline) return false;
                try {
                    if (cell.isBlackedOutBuildingSquare(sq)) return false;
                    // Force-rendered squares may take lighting from the floor below instead of their own square.
                    FBORenderCutaways cutaways = FBORenderCutaways.getInstance();
                    if (cutaways != null && cutaways.isForceRenderSquare(0, sq)) return false;
                } catch (Throwable ignored) {
                    return false;
                }
            }
            Object ppd = framePpd;
            if (ppd != null && isSquareObscuring(sq)) return false;
        }
        return true;
    }

    static boolean isSquareObscuring(IsoGridSquare sq) {
        Object ppd = framePpd;
        if (ppd == null || mhObscuring == null) return false;
        try {
            return (boolean) mhObscuring.invokeExact(ppd, sq);
        } catch (Throwable ignored) {
            return true;
        }
    }

    static boolean consumeVerifyTick(int count) {
        hitsUntilVerify -= count;
        if (hitsUntilVerify <= 0) {
            hitsUntilVerify = 1;
            return true;
        }
        return false;
    }

    private static boolean stampMatches(Entry e, IsoObject obj, IsoGridSquare sq, ObjectRenderInfo info) {
        IsoSprite sp = obj.sprite;
        if (sp != e.sprite || sp.texture != e.texture) return false;
        if (Float.floatToRawIntBits(obj.alpha[0]) != e.alphaBits) return false;
        if (Float.floatToRawIntBits(info.targetAlpha) != e.targetAlphaBits) return false;
        if (obj.isUseSnowSprite() != e.useSnow) return false;

        ColorInfo li = sq.getLightInfo(0);
        int lr = li == null ? 0 : Float.floatToRawIntBits(li.r);
        int lg = li == null ? 0 : Float.floatToRawIntBits(li.g);
        int lb = li == null ? 0 : Float.floatToRawIntBits(li.b);
        int la = li == null ? 0 : Float.floatToRawIntBits(li.a);
        if (lr != e.lightR || lg != e.lightG || lb != e.lightB || la != e.lightA) return false;

        byte cut = cutawayFlag(sq);
        if (cut != e.cutawayFlag) return false;

        if (customColorHash(obj.getCustomColor()) != e.customColorHash) return false;
        if (tintHash(obj) != e.tintHash) return false;
        if (offsetHash(obj) != e.offsetHash) return false;
        if (Float.floatToRawIntBits(obj.sx) != Float.floatToRawIntBits(e.objSx)) return false;
        if (Float.floatToRawIntBits(obj.sy) != Float.floatToRawIntBits(e.objSy)) return false;
        return true;
    }

    private static byte cutawayFlag(IsoGridSquare sq) {
        try {
            byte[] flags = (byte[]) mhCutawayFlags.invokeExact(sq);
            return (flags != null && flags.length > 0) ? flags[0] : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int customColorHash(ColorInfo c) {
        if (c == null) return 0;
        int h = Float.floatToRawIntBits(c.r);
        h = h * 31 + Float.floatToRawIntBits(c.g);
        h = h * 31 + Float.floatToRawIntBits(c.b);
        h = h * 31 + Float.floatToRawIntBits(c.a);
        return h == 0 ? 1 : h;
    }

    private static int tintHash(IsoObject o) {
        int h = Float.floatToRawIntBits(o.tintr);
        h = h * 31 + Float.floatToRawIntBits(o.tintg);
        h = h * 31 + Float.floatToRawIntBits(o.tintb);
        return h;
    }

    private static int offsetHash(IsoObject o) {
        int h = Float.floatToRawIntBits(o.offsetX);
        h = h * 31 + Float.floatToRawIntBits(o.offsetY);
        h = h * 31 + Float.floatToRawIntBits(o.getRenderYOffset());
        return h;
    }

    /**
     * Replay a validated Entry into target (either game-thread SpriteRenderState or worker TileDrawBuffer).
     * Pure value copy; touches zero shared PZ statics.
     */
    static int replayInto(Entry e, GenericSpriteRenderState target, float curShiftX, float curShiftY) {
        float dx = curShiftX - e.recordedShiftX;
        float dy = curShiftY - e.recordedShiftY;
        boolean shift = (dx != 0.0F || dy != 0.0F);
        int n = e.count;
        for (int i = 0; i < n; i++) {
            target.CheckSpriteSlots();
            int idx = target.numSprites;
            TextureDraw dst = target.sprite[idx];
            copyDraw(e.draws[i], dst, shift, dx, dy);
            target.style[idx] = e.styles[i];
            target.numSprites = idx + 1;
        }
        return n;
    }

    /** Game thread only: update ObjectRenderInfo screen anchor after a replay or parallel splice. */
    static void updateRenderAnchor(IsoObject obj, ObjectRenderInfo info) {
        info.renderX = obj.sx - frameOffX;
        info.renderY = obj.sy - frameOffY;
    }

    /**
     * Game thread only: try to replay object's cached draws; on miss, invoke stock CELL_OBJECT and
     * record the emitted pure draws for future frames.
     */
    static void drawOrRecord(Object cellObj, Object objRaw, Object sqRaw, Object renderInfoRaw) throws Throwable {
        if (!isFrameActive() || ModDrawLists.isOpen()
                || objRaw == null || objRaw.getClass() != IsoObject.class
                || !(sqRaw instanceof IsoGridSquare sq)
                || !(renderInfoRaw instanceof ObjectRenderInfo info)) {
            Hook.B.CELL_OBJECT.invokeExact(cellObj, objRaw);
            return;
        }

        IsoObject obj = (IsoObject) objRaw;
        if (!isStaticEligible(obj, sq, info, true)) {
            ineligible++;
            Hook.B.CELL_OBJECT.invokeExact(cellObj, objRaw);
            return;
        }

        GenericSpriteRenderState state = SpriteRenderer.instance.states.getPopulatingActiveState();
        if (state == null) {
            Hook.B.CELL_OBJECT.invokeExact(cellObj, objRaw);
            return;
        }

        int[] glBefore = captureGLState();
        if (glBefore == null) {
            Hook.B.CELL_OBJECT.invokeExact(cellObj, objRaw);
            return;
        }
        long carriedBefore = ModDrawLists.carriedStamp(state);
        Entry e = findEntry(obj);
        if (e != null && e.epoch == frameEpoch && e.square == sq
                && e.layer == info.layer && stampMatches(e, obj, sq, info) && stateMatches(e, carriedBefore, glBefore)) {
            e.lastUsedFrame = frameNumber;
            if (--hitsUntilVerify <= 0) {
                hitsUntilVerify = VERIFY_EVERY;
                if (verifyAgainstStock(cellObj, obj, info, e, state)
                        && stateMatches(e, ModDrawLists.carriedStamp(state), GameGLState.capture(GameGLState.after))) {
                    verified++;
                    hits++;
                    return;
                }
                mismatches++;
                disable("parity mismatch on " + obj.sprite);
                return;
            }
            replayInto(e, state, frameShiftX, frameShiftY);
            updateRenderAnchor(obj, info);
            hits++;
            return;
        }

        misses++;
        int startSprites = state.numSprites;
        int startPost = state.postRender.size();
        int[] recordedGL = glBefore.clone();

        Hook.B.CELL_OBJECT.invokeExact(cellObj, objRaw);

        int count = state.numSprites - startSprites;
        if (count <= 0 || count > MAX_DRAWS) return;
        if (state.postRender.size() != startPost) return;
        if (ModDrawLists.carriedStamp(state) != carriedBefore) return;
        if (!Arrays.equals(recordedGL, GameGLState.capture(GameGLState.after))) return;
        if (ModDrawLists.isOpen()) return;
        if (!isStaticEligible(obj, sq, info, true)) return;

        for (int i = 0; i < count; i++) {
            if (!isCopyableDraw(state.sprite[startSprites + i])) return;
        }

        TextureDraw[] snapDraws = new TextureDraw[count];
        Style[] snapStyles = new Style[count];
        for (int i = 0; i < count; i++) {
            TextureDraw copy = new TextureDraw();
            copyDraw(state.sprite[startSprites + i], copy, false, 0.0F, 0.0F);
            snapDraws[i] = copy;
            snapStyles[i] = state.style[startSprites + i];
        }

        ColorInfo li = sq.getLightInfo(0);
        Entry created = new Entry(
                obj,
                frameEpoch,
                frameNumber,
                sq,
                obj.sprite,
                obj.sprite.texture,
                info.layer,
                Float.floatToRawIntBits(obj.alpha[0]),
                Float.floatToRawIntBits(info.targetAlpha),
                li == null ? 0 : Float.floatToRawIntBits(li.r),
                li == null ? 0 : Float.floatToRawIntBits(li.g),
                li == null ? 0 : Float.floatToRawIntBits(li.b),
                li == null ? 0 : Float.floatToRawIntBits(li.a),
                cutawayFlag(sq),
                customColorHash(obj.getCustomColor()),
                tintHash(obj),
                offsetHash(obj),
                obj.isUseSnowSprite(),
                frameShiftX,
                frameShiftY,
                obj.sx,
                obj.sy,
                carriedBefore,
                recordedGL,
                count,
                snapDraws,
                snapStyles);

        if (pendingCount < MAX_PENDING) {
            pending[pendingCount++] = created;
            recorded++;
        }
    }

    private static boolean verifyAgainstStock(
            Object cellObj, IsoObject obj, ObjectRenderInfo info, Entry e, GenericSpriteRenderState state) throws Throwable {
        float dx = frameShiftX - e.recordedShiftX;
        float dy = frameShiftY - e.recordedShiftY;
        boolean shift = (dx != 0.0F || dy != 0.0F);
        int n = e.count;
        for (int i = 0; i < n; i++) {
            if (verifyDraws[i] == null) verifyDraws[i] = new TextureDraw();
            copyDraw(e.draws[i], verifyDraws[i], shift, dx, dy);
            verifyStyles[i] = e.styles[i];
        }
        int start = state.numSprites;
        Hook.B.CELL_OBJECT.invokeExact(cellObj, (Object) obj);
        int actual = state.numSprites - start;
        if (actual != n) return false;
        float eps = shift ? 1e-3F : 0.0F;
        for (int i = 0; i < n; i++) {
            if (state.style[start + i] != verifyStyles[i]) return false;
            if (!drawsMatch(verifyDraws[i], state.sprite[start + i], eps)) return false;
        }
        return true;
    }

    private static void disable(String reason) {
        failed = true;
        frameActive = false;
        PZOLogger.warn("[TileReplay] Disabled for this session: " + reason);
    }

    static boolean isCopyableDraw(TextureDraw d) {
        if (d == null) return false;
        if (d.drawer != null || d.future != null || d.imDrawData != null || d.probe != null || d.vars != null) {
            return false;
        }
        return switch (d.type) {
            case glDraw,
                 glBlendFunc,
                 glBlendFuncSeparate,
                 glBlendEquation,
                 glAlphaFunc,
                 glDepthMask,
                 glDepthFunc,
                 glEnable,
                 glDisable -> true;
            default -> false;
        };
    }

    static void copyDraw(TextureDraw src, TextureDraw dst, boolean shift, float dx, float dy) {
        dst.type = src.type;
        dst.flipped = src.flipped;
        dst.a = src.a;
        dst.b = src.b;
        dst.c = src.c;
        dst.d = src.d;
        dst.f1 = src.f1;
        dst.vars = null;
        dst.col0 = src.col0;
        dst.col1 = src.col1;
        dst.col2 = src.col2;
        dst.col3 = src.col3;
        if (shift && src.type == TextureDraw.Type.glDraw) {
            dst.x0 = src.x0 + dx;
            dst.x1 = src.x1 + dx;
            dst.x2 = src.x2 + dx;
            dst.x3 = src.x3 + dx;
            dst.y0 = src.y0 + dy;
            dst.y1 = src.y1 + dy;
            dst.y2 = src.y2 + dy;
            dst.y3 = src.y3 + dy;
        } else {
            dst.x0 = src.x0;
            dst.x1 = src.x1;
            dst.x2 = src.x2;
            dst.x3 = src.x3;
            dst.y0 = src.y0;
            dst.y1 = src.y1;
            dst.y2 = src.y2;
            dst.y3 = src.y3;
        }
        dst.u0 = src.u0;
        dst.u1 = src.u1;
        dst.u2 = src.u2;
        dst.u3 = src.u3;
        dst.v0 = src.v0;
        dst.v1 = src.v1;
        dst.v2 = src.v2;
        dst.v3 = src.v3;
        dst.z = src.z;
        dst.chunkDepth = src.chunkDepth;
        dst.tex = src.tex;
        dst.tex1 = src.tex1;
        dst.tex2 = src.tex2;
        dst.useAttribArray = src.useAttribArray;
        dst.tex1U0 = src.tex1U0;
        dst.tex1U1 = src.tex1U1;
        dst.tex1U2 = src.tex1U2;
        dst.tex1U3 = src.tex1U3;
        dst.tex1V0 = src.tex1V0;
        dst.tex1V1 = src.tex1V1;
        dst.tex1V2 = src.tex1V2;
        dst.tex1V3 = src.tex1V3;
        dst.tex1Col0 = src.tex1Col0;
        dst.tex1Col1 = src.tex1Col1;
        dst.tex1Col2 = src.tex1Col2;
        dst.tex1Col3 = src.tex1Col3;
        dst.tex2U0 = src.tex2U0;
        dst.tex2U1 = src.tex2U1;
        dst.tex2U2 = src.tex2U2;
        dst.tex2U3 = src.tex2U3;
        dst.tex2V0 = src.tex2V0;
        dst.tex2V1 = src.tex2V1;
        dst.tex2V2 = src.tex2V2;
        dst.tex2V3 = src.tex2V3;
        dst.singleCol = src.singleCol;
        dst.imDrawData = null;
        dst.probe = null;
        dst.drawer = null;
        dst.future = null;
    }

    static boolean drawsMatch(TextureDraw a, TextureDraw b, float xyEps) {
        if (a.type != b.type) return false;
        return switch (a.type) {
            case glDepthFunc, glDepthMask, glEnable, glDisable, glBlendEquation, StartShader -> a.a == b.a;
            case glBlendFunc -> a.a == b.a && a.b == b.b;
            case glBlendFuncSeparate -> a.a == b.a && a.b == b.b && a.c == b.c && a.d == b.d;
            case glAlphaFunc -> a.a == b.a && Float.floatToRawIntBits(a.f1) == Float.floatToRawIntBits(b.f1);
            case ShaderUpdate -> a.a == b.a && a.b == b.b && a.c == b.c && a.d == b.d
                    && Float.floatToRawIntBits(a.u0) == Float.floatToRawIntBits(b.u0)
                    && Float.floatToRawIntBits(a.u1) == Float.floatToRawIntBits(b.u1)
                    && Float.floatToRawIntBits(a.u2) == Float.floatToRawIntBits(b.u2)
                    && Float.floatToRawIntBits(a.u3) == Float.floatToRawIntBits(b.u3);
            case glDraw -> glDrawMatches(a, b, xyEps);
            default -> false;
        };
    }

    private static boolean glDrawMatches(TextureDraw a, TextureDraw b, float xyEps) {
        if (a.flipped != b.flipped || a.singleCol != b.singleCol) return false;
        if (a.col0 != b.col0 || a.col1 != b.col1 || a.col2 != b.col2 || a.col3 != b.col3) return false;
        if (a.tex != b.tex || a.tex1 != b.tex1 || a.tex2 != b.tex2 || a.useAttribArray != b.useAttribArray) return false;
        if (Float.floatToRawIntBits(a.z) != Float.floatToRawIntBits(b.z)) return false;
        if (Float.floatToRawIntBits(a.chunkDepth) != Float.floatToRawIntBits(b.chunkDepth)) return false;
        if (xyEps == 0.0F) {
            if (Float.floatToRawIntBits(a.x0) != Float.floatToRawIntBits(b.x0)
                    || Float.floatToRawIntBits(a.x1) != Float.floatToRawIntBits(b.x1)
                    || Float.floatToRawIntBits(a.x2) != Float.floatToRawIntBits(b.x2)
                    || Float.floatToRawIntBits(a.x3) != Float.floatToRawIntBits(b.x3)
                    || Float.floatToRawIntBits(a.y0) != Float.floatToRawIntBits(b.y0)
                    || Float.floatToRawIntBits(a.y1) != Float.floatToRawIntBits(b.y1)
                    || Float.floatToRawIntBits(a.y2) != Float.floatToRawIntBits(b.y2)
                    || Float.floatToRawIntBits(a.y3) != Float.floatToRawIntBits(b.y3)) {
                return false;
            }
        } else {
            if (Math.abs(a.x0 - b.x0) > xyEps || Math.abs(a.x1 - b.x1) > xyEps
                    || Math.abs(a.x2 - b.x2) > xyEps || Math.abs(a.x3 - b.x3) > xyEps
                    || Math.abs(a.y0 - b.y0) > xyEps || Math.abs(a.y1 - b.y1) > xyEps
                    || Math.abs(a.y2 - b.y2) > xyEps || Math.abs(a.y3 - b.y3) > xyEps) {
                return false;
            }
        }
        if (Float.floatToRawIntBits(a.u0) != Float.floatToRawIntBits(b.u0)
                || Float.floatToRawIntBits(a.u1) != Float.floatToRawIntBits(b.u1)
                || Float.floatToRawIntBits(a.u2) != Float.floatToRawIntBits(b.u2)
                || Float.floatToRawIntBits(a.u3) != Float.floatToRawIntBits(b.u3)
                || Float.floatToRawIntBits(a.v0) != Float.floatToRawIntBits(b.v0)
                || Float.floatToRawIntBits(a.v1) != Float.floatToRawIntBits(b.v1)
                || Float.floatToRawIntBits(a.v2) != Float.floatToRawIntBits(b.v2)
                || Float.floatToRawIntBits(a.v3) != Float.floatToRawIntBits(b.v3)) {
            return false;
        }
        if (a.tex1 != null) {
            if (Float.floatToRawIntBits(a.tex1U0) != Float.floatToRawIntBits(b.tex1U0)
                    || Float.floatToRawIntBits(a.tex1U1) != Float.floatToRawIntBits(b.tex1U1)
                    || Float.floatToRawIntBits(a.tex1U2) != Float.floatToRawIntBits(b.tex1U2)
                    || Float.floatToRawIntBits(a.tex1U3) != Float.floatToRawIntBits(b.tex1U3)
                    || Float.floatToRawIntBits(a.tex1V0) != Float.floatToRawIntBits(b.tex1V0)
                    || Float.floatToRawIntBits(a.tex1V1) != Float.floatToRawIntBits(b.tex1V1)
                    || Float.floatToRawIntBits(a.tex1V2) != Float.floatToRawIntBits(b.tex1V2)
                    || Float.floatToRawIntBits(a.tex1V3) != Float.floatToRawIntBits(b.tex1V3)
                    || a.tex1Col0 != b.tex1Col0 || a.tex1Col1 != b.tex1Col1
                    || a.tex1Col2 != b.tex1Col2 || a.tex1Col3 != b.tex1Col3) {
                return false;
            }
        }
        if (a.tex2 != null) {
            if (Float.floatToRawIntBits(a.tex2U0) != Float.floatToRawIntBits(b.tex2U0)
                    || Float.floatToRawIntBits(a.tex2U1) != Float.floatToRawIntBits(b.tex2U1)
                    || Float.floatToRawIntBits(a.tex2U2) != Float.floatToRawIntBits(b.tex2U2)
                    || Float.floatToRawIntBits(a.tex2U3) != Float.floatToRawIntBits(b.tex2U3)
                    || Float.floatToRawIntBits(a.tex2V0) != Float.floatToRawIntBits(b.tex2V0)
                    || Float.floatToRawIntBits(a.tex2V1) != Float.floatToRawIntBits(b.tex2V1)
                    || Float.floatToRawIntBits(a.tex2V2) != Float.floatToRawIntBits(b.tex2V2)
                    || Float.floatToRawIntBits(a.tex2V3) != Float.floatToRawIntBits(b.tex2V3)) {
                return false;
            }
        }
        return true;
    }
}
