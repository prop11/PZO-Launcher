package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelInstanceRenderDataList;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.opengl.ShaderProgram;
import zombie.core.skinnedmodel.shader.Shader;

/** Frame-local uploads for the original ordered character draws. Render thread only. */
public final class ZombieFramePalette {
    private static final boolean MEASURE = Boolean.getBoolean("pzo.zombieLod.measure");
    private static final int MAX_PAGES = 8;
    private static final int MAX_TEXELS_PER_PAGE = 262_144;
    private static final int MAX_BONES = 60;
    private static final int MAX_RUN = 128;
    private static final int BYTES_PER_TEXEL = 16;
    private static final String BLOCK = "PzoZombiePaletteRows";
    private static final String SAMPLER = "pzoZombiePalette";
    private static final String BASE = "pzoZombiePaletteBase";
    private static final String BLEND = "pzoZombiePaletteBlend";
    private static final int TBO_BINDING = 0x8C2C; // GL_TEXTURE_BINDING_BUFFER

    private record Palette(int page, int base, int floats) {}
    private record ShaderLayout(int program, int generation, int base, int blend) {}

    private static final class Page {
        int buffer, texture, used;
        boolean fresh = true;
        // Set for a page that stays mapped: bones are copied straight in, with no GL call per zombie
        FloatBuffer mapped;
        long mappedAddress;
    }

    private static final class MappedPages {
        final Page[] pages = new Page[MAX_PAGES];
        long fence;
    }

    // The GPU can be a few frames behind, so each pass writes into the next set and only once its fence has passed
    private static final int MAPPED_SETS = 4;
    private static final MappedPages[] mappedSets = new MappedPages[MAPPED_SETS];
    private static final Page[] streamedPages = new Page[MAX_PAGES];
    private static Page[] pages = streamedPages;
    private static int mappedIndex;
    private static boolean mappable;
    private static volatile long mappedBusy;
    private static final IdentityHashMap<Object, Palette> palettes = new IdentityHashMap<>();
    private static final IdentityHashMap<ZombieBakedPose.Clip, Page> bakedPages = new IdentityHashMap<>();
    private static final IdentityHashMap<Shader, ShaderLayout> layouts = new IdentityHashMap<>();
    private static final Set<ShaderProgram> palettePrograms = Collections.synchronizedSet(
        Collections.newSetFromMap(new WeakHashMap<>()));
    private static final String MODEL_PACK = "PZOEModelPack";
    private static final String[] LAYER_PROPERTIES = {
        "PZOSnowModel", "PZOWetModel", "PZOSnowClip", "PZOEModelWaterline",
        "PZOModelPos", "PZOModelLook"
    };
    private static Object lastSlot;
    private static GLCapabilities context;
    private static boolean active, savedBinding, storage;
    private static volatile boolean failed;
    private static int textureUnit, originalTexture, storageBinding, originalBuffer, originalBinding, capacity, pageIndex;
    private static long originalOffset, originalSize;
    private static Shader activeShader;
    private static int activeBase;
    // Page bound for the current Ahri batch, and where its last palette or baked clip starts
    private static Page ahriPage;
    static int ahriBase, ahriSecond;
    static float ahriFraction;
    private static int pendingInstances;
    private static boolean drewInstances;
    private static volatile long uploads, hits, fallback, bytes, bakedDraws, runs, mergedDraws, uploadNs;
    private static final int[] queryStarts = new int[8], queryEnds = new int[8];
    private static final boolean[] queryPending = new boolean[8];
    private static int queryIndex;
    private static boolean queryIssued;
    private static volatile long gpuNs, gpuPasses;

    private ZombieFramePalette() {}

    static boolean storageAvailable() {
        return GL.getCapabilities().OpenGL43 && !Boolean.getBoolean("pzo.zombieLod.forceTextureBuffer")
            && GL11.glGetInteger(GL43.GL_MAX_VERTEX_SHADER_STORAGE_BLOCKS) > 0;
    }

    static String shaderSource(String source, boolean ssbo) {
        return ZombiePaletteShader.rewrite(source, ssbo);
    }

    static void begin() {
        if (active || savedBinding) finish();
        if (!ZombieFramePalettePatch.installed || failed || Core.debug || ViewpointStanddownGovernor.ownViewNow()) return;
        GLCapabilities now = GL.getCapabilities();
        if (!now.OpenGL33) return;
        if (now != context) {
            context = now;
            java.util.Arrays.fill(streamedPages, null);
            java.util.Arrays.fill(mappedSets, null);
            mappedIndex = 0;
            layouts.clear();
            bakedPages.clear();
            java.util.Arrays.fill(queryStarts, 0);
            java.util.Arrays.fill(queryEnds, 0);
            java.util.Arrays.fill(queryPending, false);
            queryIndex = 0;
            storage = storageAvailable();
            mappable = storage && now.OpenGL44 && !PersistentSpriteVbo.intelIntegrated()
                && !Boolean.getBoolean("pzo.zombieLod.streamedPalette");
            if (storage) {
                storageBinding = GL11.glGetInteger(GL43.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS) - 1;
                capacity = Math.min(MAX_TEXELS_PER_PAGE, GL11.glGetInteger(GL43.GL_MAX_SHADER_STORAGE_BLOCK_SIZE) / BYTES_PER_TEXEL);
            } else {
                textureUnit = GL11.glGetInteger(GL20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 1;
                capacity = Math.min(MAX_TEXELS_PER_PAGE, GL11.glGetInteger(GL31.GL_MAX_TEXTURE_BUFFER_SIZE));
            }
        }
        active = capacity >= MAX_BONES * 4;
        pages = active && mappable && !AhriBenchSwitches.streamedPalette ? mappedPages() : streamedPages;
        if (active && MEASURE) beginTiming();
    }

    private static Page[] mappedPages() {
        MappedPages set = mappedSets[mappedIndex];
        if (set == null) set = mappedSets[mappedIndex] = new MappedPages();
        if (set.fence != 0) {
            int state = GL32.glClientWaitSync(set.fence, 0, 0L);
            if (state != GL32.GL_ALREADY_SIGNALED && state != GL32.GL_CONDITION_SATISFIED) {
                mappedBusy++;
                return streamedPages;
            }
            GL32.glDeleteSync(set.fence);
            set.fence = 0;
        }
        return set.pages;
    }

    static void finish() {
        if (pages != streamedPages && pages[0] != null && pages[0].used > 0) {
            mappedSets[mappedIndex].fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            mappedIndex = (mappedIndex + 1) % MAPPED_SETS;
        }
        if (queryIssued) {
            GL33.glQueryCounter(queryEnds[queryIndex], GL33.GL_TIMESTAMP);
            queryPending[queryIndex] = true;
            queryIssued = false;
            queryIndex = (queryIndex + 1) % queryStarts.length;
        }
        try {
            restoreBinding();
        } finally {
            active = false;
            savedBinding = false;
            activeShader = null;
            ahriPage = null;
            pageIndex = 0;
            lastSlot = null;
            palettes.clear();
            for (Page page : pages) {
                if (page == null) break;
                page.used = 0;
                page.fresh = page.mapped == null;
            }
        }
    }

    public static int renderConsecutive(ModelInstanceRenderData first, ModelSlotRenderData slot,
            ModelInstanceRenderDataList draws, int index) {
        if (!active || !ZombieFramePalettePatch.drawInstalled || pendingInstances != 0 || slot.alpha != 1f
                || !(slot.character instanceof IsoZombie) || slot.modelData != draws || slot.inVehicle
                || slot.renderToTexture || slot.IsRenderingToCard() || index + 1 >= draws.size()
                || first.model == null || first.model.isStatic || first.model.mesh == null || first.model.mesh.vb == null
                || first.modelInstance == null || first.modelInstance.animPlayer != slot.animPlayer
                || first.model.effect == null || first.model.effect.isInstanced()
                || !"basicEffect".equals(first.model.effect.getName()) || first.softwareMesh != null
                || !supports(first.model.effect)) {
            first.RenderCharacter(slot);
            return index;
        }
        int end = index + 1;
        int limit = Math.min(index + MAX_RUN, draws.size());
        while (end < limit && compatible(first, draws.get(end))) end++;
        if (end == index + 1) {
            first.RenderCharacter(slot);
            return index;
        }

        pendingInstances = end - index;
        drewInstances = false;
        try {
            first.RenderCharacter(slot);
            if (!drewInstances) return index;
            for (int next = index + 1; next < end; next++) {
                ModelInstanceRenderData item = draws.get(next);
                var model = item.modelInstance;
                model.targetDepth = slot.modelSlot.model.targetDepth;
                item.tintR = model.tintR;
                item.tintG = model.tintG;
                item.tintB = model.tintB;
                item.tex = model.tex;
                item.properties.SetVector3("TintColour", item.tintR, item.tintG, item.tintB);
            }
            return end - 1;
        } finally {
            pendingInstances = 0;
            drewInstances = false;
        }
    }

    private static boolean compatible(ModelInstanceRenderData first, ModelInstanceRenderData next) {
        var a = first.modelInstance;
        var b = next.modelInstance;
        return b != null && first.model == next.model && next.softwareMesh == null
            && a.animPlayer == b.animPlayer && a.modelScript == b.modelScript && a.parent == b.parent
            && a.tex == b.tex && first.ignoreLighting == next.ignoreLighting
            && first.hue == next.hue && first.depthBias == next.depthBias
            && a.tintR == b.tintR && a.tintG == b.tintG && a.tintB == b.tintB
            && samePalette(first, next) && sameLayerProperties(first, next);
    }

    private static boolean samePalette(ModelInstanceRenderData first, ModelInstanceRenderData next) {
        if (ZombieBakedPose.enabled()) {
            var pose = ZombieBakedPose.fastPose(first);
            var other = ZombieBakedPose.fastPose(next);
            if (pose != null || other != null) return pose != null && pose.equals(other);
        }
        return first.matrixPalette != null && first.matrixPalette.equals(next.matrixPalette);
    }

    private static boolean sameLayerProperties(ModelInstanceRenderData first, ModelInstanceRenderData next) {
        if (!sameProperty(first, next, "PZOGoreData") || !sameProperty(first, next, MODEL_PACK)) return false;
        // The pack holds all the named ones, and with Ahri on they aren't written at all
        if (first.properties.GetParameter(MODEL_PACK) != null) return true;
        for (String key : LAYER_PROPERTIES) {
            if (!sameProperty(first, next, key)) return false;
        }
        return true;
    }

    private static boolean sameProperty(ModelInstanceRenderData first, ModelInstanceRenderData next, String key) {
        var a = first.properties.GetParameter(key);
        var b = next.properties.GetParameter(key);
        if (a == b) return true;
        if (a == null || b == null) return false;
        Object x = a.GetValue(), y = b.GetValue();
        return x instanceof float[] f && y instanceof float[] g ? Arrays.equals(f, g) : java.util.Objects.equals(x, y);
    }

    public static void drawMesh(ModelMesh mesh, Shader shader) {
        if (pendingInstances > 1 && activeShader == shader && shader != null) {
            mesh.DrawInstanced(shader, pendingInstances);
            drewInstances = true;
            runs++;
            mergedDraws += pendingInstances - 1;
        } else {
            mesh.Draw(shader);
        }
    }

    public static void upload(Shader shader, FloatBuffer matrix, ModelSlotRenderData slot, ModelInstanceRenderData item) {
        ZombieBakedPose.Pose fastPose = ZombieBakedPose.enabled() ? ZombieBakedPose.fastPose(item) : null;
        if (active && (fastPose != null || (matrix != null && matrix.remaining() > 0 && matrix.remaining() <= 16 * MAX_BONES
                && matrix.remaining() % 16 == 0)) && slot.character instanceof IsoZombie
                && !slot.inVehicle && !slot.renderToTexture && !slot.IsRenderingToCard()
                && slot.getModelData() == slot.modelData && item.softwareMesh == null
                && item.modelInstance.animPlayer == slot.animPlayer && item.model.tag != null
                && supports(shader)) {
            long start = MEASURE ? System.nanoTime() : 0L;
            try {
                if (usePalette(shader, matrix, slot, item, fastPose)) return;
            } catch (RuntimeException ex) {
                active = false;
                failed = true;
                restoreBinding();
                PZOLogger.warn("[ZombieFramePalette] Buffer path disabled: " + ex);
            } finally {
                if (MEASURE) uploadNs += System.nanoTime() - start;
            }
            fallback++;
        }
        shader.setMatrixPalette(fastPose == null ? matrix : ZombieBakedPose.materialize(fastPose));
    }

    static boolean supports(Shader shader) {
        return !failed && shader != null && palettePrograms.contains(shader.getShaderProgram());
    }

    static void invalidateProgram(ShaderProgram program) {
        palettePrograms.remove(program);
    }

    public static void initializeShader(Shader shader) {
        if (!"basicEffect".equals(shader.getName()) || shader.isStatic() || !GL.getCapabilities().OpenGL33) return;
        ShaderProgram owner = shader.getShaderProgram();
        invalidateProgram(owner);
        layouts.remove(shader);
        int program = shader.getID();
        if (GL20.glGetUniformLocation(program, BASE) < 0 || GL20.glGetUniformLocation(program, BLEND) < 0) return;
        if (storageAvailable()) {
            int block = GL43.glGetProgramResourceIndex(program, GL43.GL_SHADER_STORAGE_BLOCK, BLOCK);
            if (block < 0) return;
            int binding = GL11.glGetInteger(GL43.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS) - 1;
            GL43.glShaderStorageBlockBinding(program, block, binding);
        } else {
            int location = GL20.glGetUniformLocation(program, SAMPLER);
            if (location < 0) return;
            GL20.glUniform1i(location, GL11.glGetInteger(GL20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 1);
        }
        palettePrograms.add(owner);
    }

    public static void endShader(Shader shader) {
        if (activeShader == shader) {
            GL20.glUniform1i(activeBase, 0);
            activeShader = null;
            restoreBinding();
        }
    }

    private static boolean usePalette(Shader shader, FloatBuffer matrix, ModelSlotRenderData slot,
            ModelInstanceRenderData item, ZombieBakedPose.Pose fastPose) {
        int program = shader.getID();
        int generation = ShaderPatchHost.buildGeneration;
        ShaderLayout layout = layouts.get(shader);
        if (layout == null || layout.program != program || layout.generation != generation) {
            layout = new ShaderLayout(program, generation, GL20.glGetUniformLocation(program, BASE), GL20.glGetUniformLocation(program, BLEND));
            layouts.put(shader, layout);
        }
        if (layout.base < 0 || layout.blend < 0) return false;
        return usePalette(shader, layout.base, layout.blend, matrix, slot, item, fastPose);
    }

    private static boolean usePalette(Shader shader, int base, int blend, FloatBuffer matrix, ModelSlotRenderData slot,
            ModelInstanceRenderData item, ZombieBakedPose.Pose fastPose) {

        if (ZombieBakedPose.enabled()) {
            ZombieBakedPose.Pose pose = fastPose != null ? fastPose : ZombieBakedPose.pose(slot, item);
            if (pose != null) {
                Page page = bakedPages.get(pose.clip());
                if (page == null) {
                    page = uploadClip(pose.clip());
                    if (page != null) bakedPages.put(pose.clip(), page);
                }
                if (page != null) {
                    select(shader, base, blend, page, pose.firstTexel(), pose.secondTexel() + 1, pose.fraction());
                    pose.clip().gpuReady = true;
                    bakedDraws++;
                    return true;
                }
            }
        }

        if (fastPose != null) return false;
        Object skeleton = item.model.tag;
        if (lastSlot != slot) {
            palettes.clear();
            lastSlot = slot;
        }
        Palette palette = palettes.get(skeleton);
        if (palette == null || palette.floats != matrix.remaining()) {
            palette = append(matrix);
            if (palette == null) return false;
            palettes.put(skeleton, palette);
        } else {
            hits++;
        }

        select(shader, base, blend, pages[palette.page], palette.base, 0, 0f);
        return true;
    }

    private static void select(Shader shader, int baseLocation, int blendLocation, Page page, int base, int second,
                               float fraction) {
        if (shader == null) {
            ahriBase = base + 1;
            ahriSecond = second;
            ahriFraction = fraction;
            if (ahriPage == page) return;
            ahriPage = page;
        }
        if (storage) {
            if (!savedBinding) {
                originalBuffer = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
                originalBinding = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, storageBinding);
                if (originalBinding != 0) {
                    originalOffset = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, storageBinding);
                    originalSize = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, storageBinding);
                } else {
                    originalSize = 0;
                }
                savedBinding = true;
            }
            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, storageBinding, page.buffer);
        } else {
            bindTexture(page.texture);
        }
        // Ahri sends these itself, only when they change
        if (shader == null) return;
        GL20.glUniform2f(blendLocation, second, fraction);
        GL20.glUniform1i(baseLocation, base + 1);
        activeShader = shader;
        activeBase = baseLocation;
    }

    static boolean activeNow() {
        return active && !failed;
    }

    /** Ahri's linked copy of the skinned character program gets the same palette binding as the game's program. */
    static boolean prepareAhriProgram(int program) {
        if (failed || !GL.getCapabilities().OpenGL41 || GL20.glGetUniformLocation(program, BASE) < 0
                || GL20.glGetUniformLocation(program, BLEND) < 0) return false;
        if (storageAvailable()) {
            int block = GL43.glGetProgramResourceIndex(program, GL43.GL_SHADER_STORAGE_BLOCK, BLOCK);
            if (block < 0) return false;
            GL43.glShaderStorageBlockBinding(program, block, GL11.glGetInteger(GL43.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS) - 1);
        } else {
            int location = GL20.glGetUniformLocation(program, SAMPLER);
            if (location < 0) return false;
            org.lwjgl.opengl.GL41.glProgramUniform1i(program, location,
                GL11.glGetInteger(GL20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS) - 1);
        }
        return true;
    }

    static int baseLocation(int program) {
        return GL20.glGetUniformLocation(program, BASE);
    }

    static int blendLocation(int program) {
        return GL20.glGetUniformLocation(program, BLEND);
    }

    /**
     * Bones for one zombie mesh Ahri draws with its bound copy of the skinned program: binds the frame palette or
     * baked clip page and leaves base and blend in ahriBase, ahriSecond and ahriFraction, under the same rules as
     * upload(). False means the caller uploads MatrixPalette with base 0.
     */
    static boolean selectAhri(int base, int blend, FloatBuffer matrix, ModelSlotRenderData slot,
                              ModelInstanceRenderData item, ZombieBakedPose.Pose fastPose) {
        if (!active || failed || base < 0 || blend < 0 || !(slot.character instanceof IsoZombie)
                || (fastPose == null && (matrix == null || matrix.remaining() <= 0 || matrix.remaining() > 16 * MAX_BONES
                    || matrix.remaining() % 16 != 0))
                || slot.inVehicle || slot.renderToTexture || slot.IsRenderingToCard() || slot.getModelData() != slot.modelData
                || item.softwareMesh != null || item.modelInstance.animPlayer != slot.animPlayer || item.model.tag == null) {
            return false;
        }
        long start = MEASURE ? System.nanoTime() : 0L;
        try {
            if (usePalette(null, base, blend, matrix, slot, item, fastPose)) return true;
        } catch (RuntimeException ex) {
            active = false;
            failed = true;
            ahriPage = null;
            restoreBinding();
            PZOLogger.warn("[ZombieFramePalette] Buffer path disabled: " + ex);
        } finally {
            if (MEASURE) uploadNs += System.nanoTime() - start;
        }
        fallback++;
        return false;
    }

    /** After an Ahri batch. The page is bound again for the next one; finish() puts the original binding back. */
    static void endAhri() {
        ahriPage = null;
    }

    private static Page uploadClip(ZombieBakedPose.Clip clip) {
        FloatBuffer matrices = clip.matrices;
        if (matrices.remaining() / 4 > capacity) return null;
        Page page = new Page();
        page.buffer = GL15.glGenBuffers();
        if (!storage) page.texture = GL11.glGenTextures();
        int old = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        boolean ready = false;
        try {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, page.buffer);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, matrices, GL15.GL_STATIC_DRAW);
            if (GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, GL15.GL_BUFFER_SIZE) != matrices.remaining() * Float.BYTES) {
                return null;
            }
            if (!storage) attach(page);
            ready = true;
            return page;
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, old);
            if (!ready) {
                GL15.glDeleteBuffers(page.buffer);
                if (!storage) GL11.glDeleteTextures(page.texture);
            }
        }
    }

    static boolean crossSlotAvailable() {
        return active && storage && GL.getCapabilities().OpenGL44;
    }

    static int crossSlotPalette(FloatBuffer matrix) {
        Palette range = append(matrix);
        if (range == null) return -1;
        // The caller flushes each run at the page boundary.
        return range.page * capacity + range.base;
    }

    static int crossPage(int address) {
        return address / capacity;
    }

    static int crossBase(int address) {
        return address % capacity;
    }

    static boolean crossBlockReady(int program) {
        return GL43.glGetProgramResourceIndex(program, GL43.GL_SHADER_STORAGE_BLOCK, BLOCK) >= 0;
    }

    static void bindCrossPage(int program, int page) {
        int block = GL43.glGetProgramResourceIndex(program, GL43.GL_SHADER_STORAGE_BLOCK, BLOCK);
        if (block < 0) throw new IllegalStateException("Ordered instance palette block unavailable");
        GL43.glShaderStorageBlockBinding(program, block, storageBinding);
        originalBuffer = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        originalBinding = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, storageBinding);
        originalSize = originalBinding != 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, storageBinding) : 0;
        originalOffset = originalSize > 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, storageBinding) : 0;
        savedBinding = true;
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, storageBinding, pages[page].buffer);
    }

    static void endCrossPage() {
        restoreBinding();
    }

    private static Palette append(FloatBuffer matrix) {
        int texels = matrix.remaining() / 4;
        Page page = pages[pageIndex];
        if (page != null && page.used + texels > capacity) {
            if (pageIndex + 1 == pages.length) return null;
            page = pages[++pageIndex];
        }
        if (page == null) {
            page = pages == streamedPages ? new Page() : mappedPage();
            if (page == null && pageIndex > 0) return null;
            if (page == null) {
                // No mapped memory from this driver: keep to the uploads for the rest of the session
                mappable = false;
                pages = streamedPages;
                pageIndex = 0;
                palettes.clear();
                return append(matrix);
            }
            if (page.buffer == 0) page.buffer = GL15.glGenBuffers();
            if (!storage) page.texture = GL11.glGenTextures();
            pages[pageIndex] = page;
        }
        if (page.mapped != null) {
            int floats = matrix.remaining();
            if (page.mappedAddress != 0L && matrix.isDirect() && matrix.order() == ByteOrder.nativeOrder()) {
                org.lwjgl.system.MemoryUtil.memCopy(org.lwjgl.system.MemoryUtil.memAddress(matrix),
                    page.mappedAddress + (long) page.used * BYTES_PER_TEXEL, (long) floats * Float.BYTES);
            } else {
                page.mapped.put(page.used * 4, matrix, matrix.position(), floats);
            }
            return appended(page, texels, matrix.remaining());
        }
        int old = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, page.buffer);
            if (page.fresh) {
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) capacity * BYTES_PER_TEXEL, GL15.GL_STREAM_DRAW);
                if (GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, GL15.GL_BUFFER_SIZE) != capacity * BYTES_PER_TEXEL) {
                    throw new IllegalStateException("Driver did not allocate the zombie palette page");
                }
                if (!storage) attach(page);
                page.fresh = false;
            }
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, (long) page.used * BYTES_PER_TEXEL, matrix);
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, old);
        }
        return appended(page, texels, matrix.remaining());
    }

    private static Page mappedPage() {
        long size = (long) capacity * BYTES_PER_TEXEL;
        int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
        int old = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int buffer = GL15.glGenBuffers();
        ByteBuffer memory = null;
        try {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, buffer);
            GL44.glBufferStorage(GL15.GL_ARRAY_BUFFER, size, flags);
            memory = GL30.glMapBufferRange(GL15.GL_ARRAY_BUFFER, 0L, size, flags, null);
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, old);
            if (memory == null) GL15.glDeleteBuffers(buffer);
        }
        if (memory == null) {
            PZOLogger.info("[ZombieFramePalette] Mapped pages unavailable, uploading each palette instead");
            return null;
        }
        Page page = new Page();
        page.buffer = buffer;
        page.fresh = false;
        page.mapped = memory.order(ByteOrder.nativeOrder()).asFloatBuffer();
        page.mappedAddress = org.lwjgl.system.MemoryUtil.memAddress(memory);
        return page;
    }

    private static Palette appended(Page page, int texels, int floats) {
        Palette palette = new Palette(pageIndex, page.used, floats);
        page.used += texels;
        uploads++;
        bytes += (long) texels * BYTES_PER_TEXEL;
        return palette;
    }

    private static void attach(Page page) {
        bindTexture(page.texture);
        int activeUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + textureUnit);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32F, page.buffer);
        } finally {
            GL13.glActiveTexture(activeUnit);
        }
    }

    private static void bindTexture(int texture) {
        int unit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + textureUnit);
            if (!savedBinding) {
                originalTexture = GL11.glGetInteger(TBO_BINDING);
                savedBinding = true;
            }
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, texture);
        } finally {
            GL13.glActiveTexture(unit);
        }
    }

    private static void restoreBinding() {
        if (!savedBinding) return;
        if (storage) {
            if (originalSize > 0) {
                GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, storageBinding, originalBinding, originalOffset, originalSize);
            } else {
                GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, storageBinding, originalBinding);
            }
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, originalBuffer);
        } else {
            bindTexture(originalTexture);
        }
        savedBinding = false;
    }

    private static void beginTiming() {
        int i = queryIndex;
        if (queryPending[i]) {
            if (GL15.glGetQueryObjecti(queryEnds[i], GL15.GL_QUERY_RESULT_AVAILABLE) == 0) return;
            gpuNs += GL33.glGetQueryObjectui64(queryEnds[i], GL15.GL_QUERY_RESULT)
                - GL33.glGetQueryObjectui64(queryStarts[i], GL15.GL_QUERY_RESULT);
            gpuPasses++;
            queryPending[i] = false;
        }
        if (queryStarts[i] == 0) {
            queryStarts[i] = GL15.glGenQueries();
            queryEnds[i] = GL15.glGenQueries();
        }
        GL33.glQueryCounter(queryStarts[i], GL33.GL_TIMESTAMP);
        queryIssued = true;
    }

    public static String report() {
        return "uploads " + uploads + ", shared " + hits + ", bytes " + bytes + ", baked draws " + bakedDraws
            + ", runs " + runs + ", merged draws " + mergedDraws + ", " + ZombieModelBatch.orderedReport() + ", fallback " + fallback
            + ", mapped " + mappable + " (busy " + mappedBusy + ")"
            + ", palette CPU ns " + uploadNs + ", moving-object GPU ns " + gpuNs + ", GPU passes " + gpuPasses
            + (failed ? ", disabled" : "");
    }
}
