package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import zombie.core.DefaultShader;
import zombie.core.SceneShaderStore;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.Style;
import zombie.core.Styles.TransparentStyle;
import zombie.core.opengl.ShaderProgram;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.debug.DebugOptions;

/** Batches consecutive stock world sprite draws using the live vertex and index bindings. */
public final class AhriSpriteShader {
    static final int MAX_SLOTS = 8;
    private static final int MIN_RUNS = 6;
    private static final boolean BUILD_RANGES = Boolean.getBoolean("pzo.ahriSpriteBuildRanges");

    private static final FloatBuffer mvp = BufferUtils.createFloatBuffer(16);
    private static final int[] textureIds = new int[MAX_SLOTS];
    private static final TextureID[] textureOwners = new TextureID[MAX_SLOTS];
    private static final Texture[] textures = new Texture[AhriSpriteIndirect.MAX_RUNS];
    private static final float[] z = new float[AhriSpriteIndirect.MAX_RUNS];
    private static final float[] chunkDepth = new float[AhriSpriteIndirect.MAX_RUNS];
    private static boolean replayingState;
    private static int preparedDraws;
    private static volatile boolean failed;
    private static ShaderProgram observedDefault;
    private static GLCapabilities checkedContext;
    private static int checkedProgram, diffuseLoc, useTextureLoc, zLoc, mvpLoc;
    private static boolean checkedStock;
    private static boolean announced;
    static volatile long runsMerged, drawCallsEmitted, drawCallsSaved, builtRunsMerged;

    private AhriSpriteShader() {}

    /** Returns the last submitted run index, or -1 before any stock state has been applied. */
    public static int tryMergeUploaded(SpriteRenderer.RingBuffer ring, int index) {
        if (failed || !Access.READY || !DefaultShader.isActive || SpriteOpenGLBackend.skipDraws
                || AhriBenchSwitches.stockWorld || ViewpointStanddownGovernor.ownViewNow()) return -1;
        var state = SpriteRenderer.instance.getRenderingState();
        if (state == null || state.stateUi.active) return -1;
        int totalRuns = (int) Access.NUM_RUNS.get(ring);
        int maxRuns = Math.min(totalRuns - index, AhriSpriteIndirect.MAX_RUNS);
        if (maxRuns < MIN_RUNS || ShaderPatchHost.defaultSpritePatched()
                || DebugOptions.instance.checks.boundTextures.getValue()) return -1;
        Object[] runs = (Object[]) Access.STATE_RUNS.get(ring);
        boolean built = BUILD_RANGES && BuiltRanges.covers(ring, totalRuns);
        if (!eligibleRun(runs[index], index, built)
                || !eligibleRun(runs[index + MIN_RUNS - 1], index + MIN_RUNS - 1, built)
                || !AhriSpriteIndirect.available()) return -1;
        var previousStyle = Access.LAST_STYLE.get(ring);
        if (previousStyle != null && previousStyle != TransparentStyle.instance) return -1;
        var shader = SceneShaderStore.defaultShader;
        if (shader == null) return -1;

        int slotCount = 0;
        int merged = 0;
        boolean applying = false;
        try {
            byte attrib = built ? BuiltRanges.attributes[index] : (byte) Access.RUN_ATTRIB.get(runs[index]);
            int initiallyBound = Texture.lastTextureID;
            float initialZ = (float) Access.CACHED_Z.get(shader);
            float liveZ = initialZ;
            AhriSpriteIndirect.begin();
            for (; merged < maxRuns; merged++) {
                int ordinal = index + merged;
                Object run = runs[ordinal];
                if (!eligibleRun(run, ordinal, built)) break;
                byte flags = built ? BuiltRanges.attributes[ordinal] : (byte) Access.RUN_ATTRIB.get(run);
                if (flags != attrib) break;
                Texture texture = (Texture) Access.RUN_TEX0.get(run);
                if (texture == null || texture.getClass() != Texture.class || texture.isDestroyed()
                        || !texture.isReady() || !texture.isValid()) break;
                int id = texture.getID();
                int start = built ? BuiltRanges.starts[ordinal] : (int) Access.RUN_START_INDEX.get(run);
                int count = (int) Access.RUN_END_INDEX.get(run) - start;
                float runZ = built ? BuiltRanges.depths[ordinal] : (float) Access.RUN_Z.get(run);
                float runChunkDepth = built ? BuiltRanges.chunkDepths[ordinal] : (float) Access.RUN_CHUNK_DEPTH.get(run);
                if (liveZ != runZ) liveZ = runZ;
                float depth = runChunkDepth + liveZ;
                if (id <= 0 || start < 0 || count <= 0 || !Float.isFinite(depth)) break;
                TextureID owner = texture.getTextureId();
                int slot = 0;
                while (slot < slotCount && textureIds[slot] != id) slot++;
                if (slot == slotCount) {
                    if (slotCount == MAX_SLOTS) break;
                    textureOwners[slot] = owner;
                    textureIds[slotCount++] = id;
                } else if (textureOwners[slot] != owner) {
                    break;
                }
                // Rebinding this texture can change the filters of an earlier draw that skipped its bind.
                if (slot == 0 && id == initiallyBound && merged > 0
                        && (slotCount > 1 || texture != textures[merged - 1])) break;
                textures[merged] = texture;
                z[merged] = runZ;
                chunkDepth[merged] = runChunkDepth;
                AhriSpriteIndirect.add(start, count, depth, slot);
            }
            if (merged < MIN_RUNS) return -1;
            int program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
            if (program != SceneShaderStore.defaultShaderId || !matchesStockProgram(program)
                    || GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE) != GL13C.GL_TEXTURE0
                    || (initiallyBound >= 0 && initiallyBound != GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D))
                    || GL20C.glGetUniformi(program, diffuseLoc) != 0
                    || GL20C.glGetUniformi(program, useTextureLoc) != 1
                    || Float.floatToRawIntBits(GL20C.glGetUniformf(program, zLoc)) != Float.floatToRawIntBits(initialZ)
                    || !AhriSpriteIndirect.prepare()) return -1;

            applying = true;
            // Leave the game's tracked state exactly as each stock draw would. Only skip redundant setup.
            preparedDraws = 0;
            int stateRuns = 0;
            replayingState = true;
            try {
                for (int offset = 0; offset < merged; offset++) {
                    if (offset > 0 && textures[offset] == textures[offset - 1]
                            && Float.floatToRawIntBits(z[offset]) == Float.floatToRawIntBits(z[offset - 1])
                            && Float.floatToRawIntBits(chunkDepth[offset]) == Float.floatToRawIntBits(chunkDepth[offset - 1])) continue;
                    Access.RENDER_RUN.invokeExact(runs[index + offset]);
                    stateRuns++;
                }
            } finally {
                replayingState = false;
            }
            if (preparedDraws != stateRuns || GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) != program) {
                throw new IllegalStateException("Unexpected state during prepared sprite draws");
            }
            GL20C.glGetUniformfv(program, mvpLoc, mvp);
            AhriSpriteIndirect.draw(mvp, textureIds, slotCount, merged, program);
            runsMerged += merged;
            if (built) builtRunsMerged += merged;
            drawCallsEmitted++;
            drawCallsSaved += merged - 1;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Batching world sprites from the game's GPU buffers");
            }
            return index + merged - 1;
        } catch (Throwable failure) {
            failed = true;
            PZOLogger.warn("[Ahri] World sprite shader disabled for this session: " + failure);
            if (!applying) return -1;
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException(failure);
        } finally {
            for (int offset = 0; offset < merged; offset++) textures[offset] = null;
            for (int slot = 0; slot < slotCount; slot++) textureOwners[slot] = null;
        }
    }

    public static void drawUnlessPreparing(int mode, int start, int end, int count, int type, long offset) {
        if (replayingState) preparedDraws++;
        else org.lwjgl.opengl.GL12.glDrawRangeElements(mode, start, end, count, type, offset);
    }

    private static boolean eligibleRun(Object run, int ordinal, boolean built) {
        boolean eligibleHeader = built ? BuiltRanges.identities[ordinal] == run
            : Access.RUN_STYLE.get(run) == TransparentStyle.instance
                && Access.RUN_TEX1.get(run) == null && Access.RUN_TEX2.get(run) == null;
        return eligibleHeader && ((ArrayList<?>) Access.RUN_OPS.get(run)).isEmpty()
            && (int) Access.RUN_LENGTH.get(run) > 0;
    }

    public static void recordBuiltRange(SpriteRenderer.RingBuffer ring, Object run, int count, Style style,
                                        Texture texture1, Texture texture2, byte attrib, int start,
                                        float depth, float chunkDepth) {
        BuiltRanges.record(ring, run, count, style == TransparentStyle.instance && texture1 == null && texture2 == null,
            attrib, start, depth, chunkDepth);
    }

    public static void resetBuiltRanges(SpriteRenderer.RingBuffer ring) {
        if (BuiltRanges.owner == ring) BuiltRanges.count = 0;
    }

    static final class BuiltRanges {
        private static final int CAPACITY = 1024;
        static final Object[] identities = new Object[CAPACITY];
        static final byte[] attributes = new byte[CAPACITY];
        static final int[] starts = new int[CAPACITY];
        static final float[] depths = new float[CAPACITY], chunkDepths = new float[CAPACITY];
        private static SpriteRenderer.RingBuffer owner;
        private static int count;

        static boolean covers(SpriteRenderer.RingBuffer ring, int total) {
            return owner == ring && total > 0 && total <= CAPACITY && count == total;
        }

        static void record(SpriteRenderer.RingBuffer ring, Object run, int total, boolean eligible, byte attrib,
                           int start, float depth, float chunkDepth) {
            // Ring slots are reused. A flush can only consume a complete sequence from this build.
            if (total == 1) {
                if (owner != ring) java.util.Arrays.fill(identities, null);
                owner = ring;
                count = 0;
            }
            if (owner != ring || total != count + 1 || total > CAPACITY) return;
            int index = count++;
            identities[index] = eligible ? run : null;
            if (!eligible) return;
            attributes[index] = attrib;
            starts[index] = start;
            depths[index] = depth;
            chunkDepths[index] = chunkDepth;
        }
    }

    /** Identify the actual linked stages, including replacements made outside the PZO shader patch API. */
    static boolean matchesStockProgram(int id) {
        if (id == 0) return false;
        GLCapabilities caps = GL.getCapabilities();
        if (SceneShaderStore.defaultShader != null) {
            ShaderProgram live = SceneShaderStore.defaultShader.getProgram();
            if (live != observedDefault) {
                observedDefault = live;
                checkedProgram = 0;
                if (live != null) live.addCompileListener(relinked -> checkedProgram = 0);
            }
        }
        if (checkedContext == caps && checkedProgram == id) return checkedStock;
        checkedContext = caps;
        checkedProgram = id;
        checkedStock = false;
        if (GL20C.glGetProgrami(id, GL20C.GL_ATTACHED_SHADERS) != 2) return false;
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            var shaders = stack.mallocInt(2);
            GL20C.glGetAttachedShaders(id, count, shaders);
            boolean vert = false, frag = false;
            for (int i = 0; i < count.get(0); i++) {
                int shader = shaders.get(i);
                StringBuilder normalized = new StringBuilder();
                GL20C.glGetShaderSource(shader).lines().forEach(line -> normalized.append(line.trim()).append('\n'));
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(normalized.toString().getBytes(StandardCharsets.UTF_8)));
                int type = GL20C.glGetShaderi(shader, GL20C.GL_SHADER_TYPE);
                if (type == GL20C.GL_VERTEX_SHADER) vert = hash.equals("e20663df2b6a0caf3b813afeabe254737af7f226d2dbc80d9ec93d6699792d77");
                if (type == GL20C.GL_FRAGMENT_SHADER) frag = hash.equals("dabc5fd4fcd6bc6a5ba1a1b70b7d88ebfe202bd7df5cccf27583f9c47aeef7cc");
            }
            if (vert && frag) {
                diffuseLoc = GL20C.glGetUniformLocation(id, "DIFFUSE");
                useTextureLoc = GL20C.glGetUniformLocation(id, "useTexture");
                zLoc = GL20C.glGetUniformLocation(id, "zDepth");
                mvpLoc = GL20C.glGetUniformLocation(id, "ModelViewProjection");
                checkedStock = diffuseLoc >= 0 && useTextureLoc >= 0 && zLoc >= 0 && mvpLoc >= 0;
            }
        } catch (Exception ignored) {
            checkedStock = false;
        }
        return checkedStock;
    }

    static void releaseWindow(long window) {
        AhriSpriteIndirect.releaseWindow(window);
        if (BUILD_RANGES) {
            BuiltRanges.owner = null;
            BuiltRanges.count = 0;
            java.util.Arrays.fill(BuiltRanges.identities, null);
        }
        checkedContext = null;
        checkedProgram = 0;
    }

    static String diagnosticJson() {
        return "{\"runs_merged\": " + runsMerged + ", \"draws\": " + drawCallsEmitted
            + ", \"draws_saved\": " + drawCallsSaved + ", \"built_runs_merged\": " + builtRunsMerged
            + ", \"failed\": " + failed + "}";
    }

    private static final class Access {
        static VarHandle NUM_RUNS, STATE_RUNS, LAST_STYLE, CACHED_Z;
        static VarHandle RUN_STYLE, RUN_OPS, RUN_TEX0, RUN_TEX1, RUN_TEX2, RUN_ATTRIB;
        static VarHandle RUN_LENGTH, RUN_START_INDEX, RUN_END_INDEX, RUN_Z, RUN_CHUNK_DEPTH;
        static MethodHandle RENDER_RUN;
        static final boolean READY = resolve();

        private static boolean resolve() {
            try {
                Class<?> ring = SpriteRenderer.RingBuffer.class;
                Class<?> run = Class.forName("zombie.core.SpriteRenderer$RingBuffer$StateRun");
                var ringLookup = MethodHandles.privateLookupIn(ring, MethodHandles.lookup());
                NUM_RUNS = ringLookup.findVarHandle(ring, "numRuns", int.class);
                STATE_RUNS = ringLookup.findVarHandle(ring, "stateRun", run.arrayType());
                LAST_STYLE = ringLookup.findVarHandle(ring, "lastRenderedStyle", Style.class);
                CACHED_Z = MethodHandles.privateLookupIn(DefaultShader.class, MethodHandles.lookup())
                    .findVarHandle(DefaultShader.class, "cachedZ", float.class);
                var runLookup = MethodHandles.privateLookupIn(run, MethodHandles.lookup());
                RENDER_RUN = runLookup.findVirtual(run, "render", MethodType.methodType(void.class))
                    .asType(MethodType.methodType(void.class, Object.class));
                RUN_STYLE = runLookup.findVarHandle(run, "style", Style.class);
                RUN_OPS = runLookup.findVarHandle(run, "ops", ArrayList.class);
                RUN_TEX0 = runLookup.findVarHandle(run, "texture0", Texture.class);
                RUN_TEX1 = runLookup.findVarHandle(run, "texture1", Texture.class);
                RUN_TEX2 = runLookup.findVarHandle(run, "texture2", Texture.class);
                RUN_ATTRIB = runLookup.findVarHandle(run, "useAttribArray", byte.class);
                RUN_LENGTH = runLookup.findVarHandle(run, "length", int.class);
                RUN_START_INDEX = runLookup.findVarHandle(run, "startIndex", int.class);
                RUN_END_INDEX = runLookup.findVarHandle(run, "endIndex", int.class);
                RUN_Z = runLookup.findVarHandle(run, "z", float.class);
                RUN_CHUNK_DEPTH = runLookup.findVarHandle(run, "chunkDepth", float.class);
                return true;
            } catch (ReflectiveOperationException failure) {
                PZOLogger.info("[Ahri] World sprite shader field lookup unavailable: " + failure);
                return false;
            }
        }
    }
}
