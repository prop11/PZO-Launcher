package com.pzoptimizer;

import com.pzoptimizer.ShaderPatchHost.AhriModelMaterial;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.WeakHashMap;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import zombie.ZomboidFileSystem;
import zombie.characterTextures.CharacterSmartTexture;
import zombie.characterTextures.ItemSmartTexture;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.CharacterModelCamera;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.opengl.ShaderProgram;
import zombie.core.skinnedmodel.ModelCamera;
import zombie.core.skinnedmodel.ModelCameraRenderData;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelInstanceRenderDataList;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.model.VertexBufferObject.VertexType;
import zombie.core.textures.SmartTexture;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.debug.DebugOptions;
import zombie.iso.Vector2;
import zombie.network.GameServer;
import zombie.vehicles.BaseVehicle;

public final class AhriOpaqueModelPass {
    static final boolean diagnostics = Boolean.getBoolean("pzo.ahriModelDiagnostics");
    private static final ArrayList<AhriOpaqueMeshRenderer.Draw> pending = new ArrayList<>();
    private static final ArrayList<AhriOpaqueMeshRenderer.Draw> pool = new ArrayList<>();
    private static final WeakHashMap<ShaderProgram, Source> stockPrograms = new WeakHashMap<>();
    private static final Matrix4f camera = new Matrix4f();
    private static final Vector2 uv = new Vector2();
    private static final float[] lighting = new float[AhriModelLighting.LIGHT_LIMIT * AhriModelLighting.FLOATS_PER_LIGHT];
    private static AhriOpaqueMeshRenderer renderer;
    private static Source compatibilitySource;
    private static AhriPzoeModelProgram compatibilityProgram;
    // Static and skinned meshes alternate within a slot, so each linked copy is kept. A null value marks a failed link.
    private static final java.util.LinkedHashMap<Source, AhriPzoeModelProgram> compatibilityPrograms =
        new java.util.LinkedHashMap<>(8, .75f, true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<Source, AhriPzoeModelProgram> eldest) {
                if (size() <= 4) return false;
                evicted = true;
                if (eldest.getValue() != null) eldest.getValue().close();
                return true;
            }
        };
    private static boolean running, failed, announced, compatibilityAnnounced, skinnedAnnounced;
    private static long slots, slotRejected, compatibilityRejected, attempted, submitted, submittedPzoe, submittedAlpha;
    private static long submittedFades, submittedSkinned, submittedZombie;
    private static int handedOut;
    private static boolean batchOpen;
    // A batch kept open from one plain zombie to the next. The ring names each run before it replays.
    private static final boolean holding = !"false".equals(System.getProperty("pzo.ahriHeldBatch"));
    private static boolean held, characterRun, evicted, heldAnnounced;
    private static long batchCount, slotCount;
    private static AhriPzoeModelProgram pendingProgram;
    // Copies made for PZOE materials carry its per-model hook; stock copies don't. Never mix them in the cache.
    private static boolean copiesWithAdapter;

    private record Source(int id, boolean supported) {}

    private AhriOpaqueModelPass() {}

    static String diagnosticJson() {
        return "{\"slots\":" + slots + ",\"slot_rejected\":" + slotRejected
            + ",\"compatibility_rejected\":" + compatibilityRejected + ",\"draws_considered\":" + attempted
            + ",\"draws_submitted\":" + submitted + ",\"pzoe_draws\":" + submittedPzoe
            + ",\"alpha_texture_draws\":" + submittedAlpha + ",\"faded_slot_draws\":" + submittedFades
            + ",\"skinned_draws\":" + submittedSkinned + ",\"zombie_draws\":" + submittedZombie
            + ",\"held_batches\":" + batchCount + ",\"held_slots\":" + slotCount
            + ",\"rejects\":" + rejectJson() + "}";
    }

    private static String rejectJson() {
        var json = new StringBuilder("{");
        for (var e : rejects.entrySet()) {
            if (json.length() > 1) json.append(',');
            json.append('"').append(e.getKey()).append("\":").append(e.getValue()[0]);
        }
        return json.append('}').toString();
    }

    private static boolean clientWaiting, clientPushed;
    private static int clientMask;

    /** In place of the slot's glPushClientAttrib: saved only once something other than Ahri is about to draw. */
    public static void pushClient(int mask) {
        clientMask = mask;
        clientPushed = false;
        clientWaiting = true;
        if (failed || Core.debug) stockNext();
    }

    /** In place of the slot's glPopClientAttrib. */
    public static void popClient() {
        if (clientPushed) GL11.glPopClientAttrib();
        clientWaiting = clientPushed = false;
    }

    private static void stockNext() {
        if (!clientWaiting) return;
        clientWaiting = false;
        GL11.glPushClientAttrib(clientMask);
        clientPushed = true;
    }

    /** The ring is about to replay these commands. Anything but the next character ends a held batch. */
    public static void beforeRun(ArrayList<TextureDraw> commands) {
        characterRun = false;
        if (commands.size() == 1) {
            TextureDraw command = commands.get(0);
            if (command.type == TextureDraw.Type.DrawModel) {
                // Only hands the camera its position
                if (command.drawer instanceof ModelCameraRenderData) return;
                if (command.drawer instanceof ModelSlotRenderData) {
                    characterRun = holding && !AhriBenchSwitches.slotBatches;
                    if (characterRun) return;
                }
            }
        }
        if (held) release();
    }

    public static void endRuns() {
        characterRun = false;
        if (held) release();
    }

    /** Start of the slot's render(), once its data is ready: textures still to bake and outlines draw before the meshes. */
    public static void enterSlot(ModelSlotRenderData slot) {
        if (characterRun && !plain(slot)) characterRun = false;
        if (held && !characterRun) release();
    }

    private static boolean plain(ModelSlotRenderData slot) {
        if (!(slot.character instanceof IsoZombie) || ZombieModelBatch.outlined(slot)
                || (slot.textureCreator != null && !slot.textureCreator.isRendered())) return false;
        for (int i = 0; i < slot.modelData.size(); i++) {
            var instance = slot.modelData.get(i).modelInstance;
            if (instance == null) return false;
            var textures = instance.getTextureInitializer();
            if (textures != null && !textures.isRendered()) return false;
        }
        return true;
    }

    /** All of performRenderCharacter for a plain zombie. False leaves the slot to the game's method, with nothing drawn. */
    public static boolean renderWhole(ModelSlotRenderData slot) {
        boolean ours = characterRun;
        characterRun = false;
        boolean drawn = false;
        try {
            drawn = ours && drawWhole(slot);
        } finally {
            if (held && (!drawn || failed)) release();
        }
        return drawn;
    }

    private static boolean drawWhole(ModelSlotRenderData slot) {
        ModelInstanceRenderDataList models = slot.modelData;
        if (slot.getModelData() != models || !usable(slot, models) || slot.modelSlot == null || slot.modelSlot.model == null
                || !(ModelCamera.instance instanceof CharacterModelCamera view) || !view.useWorldIso || !ready()) return false;
        Core core = Core.getInstance();
        boolean posed = false;
        running = true;
        handedOut = 0;
        try {
            if (!held) hold();
            view.Begin();
            posed = true;
            float depth = VertexBufferObject.getDepthValueAt(0f, 0f, 0f);
            slot.modelSlot.model.targetDepth = slot.squareDepth - (depth + 1f) / 2f + .5f - 1.0e-4f;
            int lightCount;
            try {
                lightCount = plan(slot, models);
            } catch (RuntimeException | LinkageError error) {
                fail(error);
                return false;
            }
            if (lightCount == AhriModelLighting.UNSUPPORTED) return false;

            for (int i = 0, n = models.size(); i < n; i++) {
                var draw = pool.get(i);
                if (draw.program != pendingProgram) {
                    flush(core, lightCount, slot.alpha, pendingProgram);
                    pendingProgram = draw.program;
                }
                pending.add(draw);
                Model.modelDrawCounts.adjustOrPutValue(models.get(i).model, 1, 1);
            }
            flush(core, lightCount, slot.alpha, pendingProgram);
            slotCount++;
            if (diagnostics) {
                slots++;
                attempted += models.size();
            }
            return true;
        } finally {
            if (posed) {
                // The camera's End() without its depth state, which the batch still needs
                core.projectionMatrixStack.pop();
                core.modelViewMatrixStack.pop();
            }
            pending.clear();
            pendingProgram = null;
            for (int i = 0; i < handedOut; i++) pool.get(i).clear();
            running = false;
        }
    }

    // Fills one draw per mesh and returns the light count, or UNSUPPORTED when any mesh needs the game's own drawing
    private static int plan(ModelSlotRenderData slot, ModelInstanceRenderDataList models) {
        boolean useAdapter = usableMaterial == AhriModelMaterial.PZOE;
        boolean framePalette = ZombieFramePalette.activeNow();
        boolean allowSkinned = ShaderPatchHost.ahriSkinnedMaterial() == usableMaterial;
        matchCopies(useAdapter);
        pendingProgram = null;
        evicted = false;
        for (int i = 0, n = models.size(); i < n; i++) {
            ModelInstanceRenderData data = models.get(i);
            if (data.modelInstance == null) return AhriModelLighting.UNSUPPORTED;
            data.modelInstance.targetDepth = slot.modelSlot.model.targetDepth;
            var draw = eligibleDraw(slot, data, allowSkinned, pooled());
            if (draw == null) return AhriModelLighting.UNSUPPORTED;
            boolean skinned = draw.skin() != null;
            Source source = stockProgram(data.model.effect.getShaderProgram(), !skinned);
            if (source == null || ShaderPatchHost.ahriModelMaterial() != usableMaterial
                    || (skinned && ShaderPatchHost.ahriSkinnedMaterial() != usableMaterial)) return AhriModelLighting.UNSUPPORTED;
            if (useAdapter || (framePalette && skinned)) {
                if (source != compatibilitySource) prepareCompatibility(source, useAdapter ? usableAdapter : null);
                if (compatibilityProgram == null || compatibilityProgram.skinned() != skinned
                        || (framePalette && skinned && !compatibilityProgram.framePalette)) return AhriModelLighting.UNSUPPORTED;
                draw.program = compatibilityProgram;
            } else {
                draw.program = null;
            }
            if (skinned && !skinnedAnnounced) {
                skinnedAnnounced = true;
                PZOLogger.info("[Ahri] Drawing skinned character meshes");
            }
        }
        // A new link can push out a copy picked earlier in this slot
        return evicted ? AhriModelLighting.UNSUPPORTED : AhriModelLighting.collect(slot, lighting);
    }

    private static void hold() {
        held = true;
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        batchCount++;
        if (!heldAnnounced) {
            heldAnnounced = true;
            PZOLogger.info("[Ahri] Drawing zombies in batches that span characters");
        }
    }

    // What performRenderCharacter leaves behind after its last mesh
    private static void release() {
        held = false;
        batchOpen = false;
        if (renderer != null) renderer.close();
        GL11.glPopAttrib();
        Texture.lastTextureID = -1;
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        if (SpriteRenderer.ringBuffer != null) SpriteRenderer.ringBuffer.restoreVbos = true;
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glEnable(GL11.GL_ALPHA_TEST);
        GL11.glAlphaFunc(GL11.GL_GREATER, 0f);
        GLStateRenderThread.restore();
    }

    public static boolean render(ModelSlotRenderData slot, ModelInstanceRenderDataList models, boolean ordered) {
        boolean drawn = false;
        try {
            drawn = renderSlot(slot, models, ordered);
        } finally {
            if (!drawn) stockNext();
        }
        return drawn;
    }

    // Filled by usable() for the slot being drawn
    private static AhriModelMaterial usableMaterial;
    private static Extension usableAdapter;

    private static boolean usable(ModelSlotRenderData slot, ModelInstanceRenderDataList models) {
        float opacity = slot.alpha;
        if (running || failed || AhriBenchSwitches.stockModels || Core.debug || !(opacity >= .01f && opacity <= 1f)
                || slot.inVehicle || slot.renderToTexture || GameServer.server || slot.object instanceof BaseVehicle
                || slot.IsRenderingToCard() || slot.animPlayer == null || models != slot.modelData
                || Access.HANDLE == null || Access.FORMAT == null || !GL.getCapabilities().OpenGL45) {
            if (diagnostics) slotRejected++;
            return false;
        }
        Core core = Core.getInstance();
        try {
            usableMaterial = ShaderPatchHost.ahriModelMaterial();
            usableAdapter = Extensions.ahriModelMaterials();
            if (ViewpointStanddownGovernor.ownViewNow() || JavaModLoader.hasUnverifiedStandaloneEntrypoint()
                    || ZombieBuddyCompat.hasActiveExternalPatches() || usableMaterial == AhriModelMaterial.UNSUPPORTED
                    || (usableAdapter == null && (usableMaterial == AhriModelMaterial.PZOE
                        || "loaded".equals(Extensions.pzoeStatus())))) {
                if (diagnostics) compatibilityRejected++;
                return false;
            }
            if (renderer != null && !renderer.ownsContext()) {
                if (diagnostics) slotRejected++;
                return false;
            }
        } catch (RuntimeException | LinkageError error) {
            fail(error);
            return false;
        }
        return true;
    }

    private static void matchCopies(boolean useAdapter) {
        if (copiesWithAdapter == useAdapter) return;
        closeCompatibility();
        copiesWithAdapter = useAdapter;
    }

    private static boolean renderSlot(ModelSlotRenderData slot, ModelInstanceRenderDataList models, boolean ordered) {
        if (diagnostics) slots++;
        if (failed && !running) releaseAfterFailure();
        if (!usable(slot, models)) return false;
        float opacity = slot.alpha;
        Core core = Core.getInstance();
        if (core.projectionMatrixStack.isEmpty() || core.modelViewMatrixStack.isEmpty()) {
            if (diagnostics) slotRejected++;
            return false;
        }
        AhriModelMaterial material = usableMaterial;
        Extension adapter = usableAdapter;

        running = true;
        handedOut = 0;
        try {
            boolean useAdapter = material == AhriModelMaterial.PZOE;
            boolean zombie = slot.character instanceof IsoZombie;
            // With frame palettes running, zombie bones stay on the GPU only through a copy of the game's program
            boolean framePalette = zombie && ZombieFramePalette.activeNow();
            boolean allowSkinned = ShaderPatchHost.ahriSkinnedMaterial() == material;
            matchCopies(useAdapter);
            pendingProgram = null;
            int lightCount = 0;
            boolean lightingReady = false;
            for (int i = 0; i < models.size(); i++) {
                if (diagnostics) attempted++;
                ModelInstanceRenderData data = models.get(i);
                if (data.modelInstance != null) data.modelInstance.targetDepth = slot.modelSlot.model.targetDepth;
                AhriOpaqueMeshRenderer.Draw draw = null;
                Source source = null;
                boolean viaCopy = false;
                // Errors in Ahri's own code turn the pass off; errors from the stock draw below are the game's.
                if (!failed) {
                    try {
                        draw = eligibleDraw(slot, data, allowSkinned, pooled());
                        source = draw == null ? null : stockProgram(data.model.effect.getShaderProgram(), draw.skin() == null);
                        if (source != null && (ShaderPatchHost.ahriModelMaterial() != material
                                || (draw.skin() != null && ShaderPatchHost.ahriSkinnedMaterial() != material))) source = null;
                        if (source != null && !lightingReady) {
                            lightCount = AhriModelLighting.collect(slot, lighting);
                            lightingReady = true;
                        }
                        viaCopy = source != null && (useAdapter || (framePalette && draw.skin() != null));
                        if (viaCopy && lightCount != AhriModelLighting.UNSUPPORTED && source != compatibilitySource) {
                            // A new link can evict a cached copy, so nothing queued may still point at one
                            flush(core, lightCount, opacity, pendingProgram);
                            prepareCompatibility(source, useAdapter ? adapter : null);
                        }
                    } catch (RuntimeException | LinkageError error) {
                        fail(error);
                        source = null;
                    }
                }
                if (failed || source == null || lightCount == AhriModelLighting.UNSUPPORTED || !ready()
                        || (viaCopy && (compatibilityProgram == null
                            || compatibilityProgram.skinned() != (draw.skin() != null)))
                        || (framePalette && draw.skin() != null && !compatibilityProgram.framePalette)) {
                    if (diagnostics) countReject(fallbackReason(draw, source, lightCount, viaCopy, framePalette));
                    flush(core, lightCount, opacity, pendingProgram);
                    endBatch();
                    stockNext();
                    if (ordered) {
                        i = ZombieFramePalette.renderConsecutive(data, slot, models, i);
                    } else {
                        data.RenderCharacter(slot);
                    }
                } else {
                    AhriPzoeModelProgram target = viaCopy ? compatibilityProgram : null;
                    if (target != pendingProgram) {
                        flush(core, lightCount, opacity, pendingProgram);
                        pendingProgram = target;
                    }
                    pending.add(draw);
                    Model.modelDrawCounts.adjustOrPutValue(data.model, 1, 1);
                    if (draw.skin() != null && !skinnedAnnounced) {
                        skinnedAnnounced = true;
                        PZOLogger.info("[Ahri] Drawing skinned character meshes");
                    }
                }
            }
            flush(core, lightCount, opacity, pendingProgram);
        } finally {
            endBatch();
            pending.clear();
            pendingProgram = null;
            for (int i = 0; i < handedOut; i++) pool.get(i).clear();
            running = false;
        }
        return true;
    }

    private static String fallbackReason(AhriOpaqueMeshRenderer.Draw draw, Source source, int lightCount,
                                         boolean viaCopy, boolean framePalette) {
        if (failed) return "pass_failed";
        if (draw == null) return rejectReason != null ? rejectReason : "unknown";
        if (source == null) return "program_not_stock_or_material";
        if (lightCount == AhriModelLighting.UNSUPPORTED) return "lighting";
        if (!ready()) return "renderer_not_ready";
        if (viaCopy && compatibilityProgram == null) return "copy_link_failed";
        if (viaCopy && compatibilityProgram.skinned() != (draw.skin() != null)) return "copy_skinned_mismatch";
        if (framePalette && draw.skin() != null && !compatibilityProgram.framePalette) return "copy_no_frame_palette";
        return "unknown";
    }

    // One entry per model in the slot, never reused within it: a draw can still be queued after a mid-slot flush.
    private static AhriOpaqueMeshRenderer.Draw pooled() {
        if (handedOut == pool.size()) pool.add(new AhriOpaqueMeshRenderer.Draw());
        return pool.get(handedOut++);
    }

    // Draws already queued still flush with their program; it is closed on the next slot.
    private static void fail(Throwable error) {
        if (failed) return;
        failed = true;
        PZOLogger.error("[Ahri] Character model pass disabled for this session, using stock drawing", error);
    }

    private static void releaseAfterFailure() {
        if (compatibilityPrograms.isEmpty() && compatibilityProgram == null) return;
        try {
            closeCompatibility();
        } catch (RuntimeException | LinkageError ignored) {
            compatibilityPrograms.clear();
            compatibilityProgram = null;
            compatibilitySource = null;
        }
    }

    /** For PZOApi: whether character models are drawn by Ahri right now. */
    static String state() {
        if (failed) return "failed";
        return ViewpointStanddownGovernor.ownViewNow() || ZombieBuddyCompat.hasActiveExternalPatches() ? "waiting" : "active";
    }

    private static boolean ready() {
        if (failed) return false;
        if (renderer != null) return true;
        try {
            renderer = new AhriOpaqueMeshRenderer();
            return true;
        } catch (RuntimeException | LinkageError failure) {
            failed = true;
            PZOLogger.warn("[Ahri] Opaque model shader unavailable: " + failure);
            return false;
        }
    }

    /**
     * Render thread, on the loading screen: links the copies play is about to need. The first time on a PC the driver
     * takes over half a second for each one, which used to land on the first frames in the world.
     */
    static void prepareAhead(zombie.core.skinnedmodel.shader.Shader rigid, zombie.core.skinnedmodel.shader.Shader skinned) {
        if (failed || running || Access.HANDLE == null || Access.FORMAT == null || !GL.getCapabilities().OpenGL45) return;
        try {
            AhriModelMaterial material = ShaderPatchHost.ahriModelMaterial();
            Extension adapter = Extensions.ahriModelMaterials();
            boolean useAdapter = material == AhriModelMaterial.PZOE;
            if (material == AhriModelMaterial.UNSUPPORTED || (useAdapter && adapter == null) || !ready()) return;
            long start = System.nanoTime();
            matchCopies(useAdapter);
            int copies = 0;
            if (useAdapter && prepareAhead(rigid, true, adapter)) copies++;
            if ((useAdapter || ZombieFramePalette.activeNow()) && ShaderPatchHost.ahriSkinnedMaterial() == material
                    && prepareAhead(skinned, false, useAdapter ? adapter : null)) copies++;
            if (copies > 0) {
                PZOLogger.info(String.format("[Ahri] %d character shader(s) ready before play in %.0f ms", copies,
                    (System.nanoTime() - start) / 1e6));
            }
        } catch (RuntimeException | LinkageError error) {
            fail(error);
        }
    }

    /** The finished copy for static or skinned meshes, 0 when there is none. Render thread. */
    static int copyFor(boolean staticMesh) {
        for (var copy : compatibilityPrograms.values()) {
            if (copy != null && copy.skinned() != staticMesh) return copy.id();
        }
        return 0;
    }

    // True when a copy was made just now
    private static boolean prepareAhead(zombie.core.skinnedmodel.shader.Shader shader, boolean staticMesh, Extension adapter) {
        ShaderProgram program = shader == null ? null : shader.getShaderProgram();
        Source source = program == null ? null : stockProgram(program, staticMesh);
        if (source == null || compatibilityPrograms.containsKey(source)) return false;
        prepareCompatibility(source, adapter);
        return compatibilityProgram != null;
    }

    private static void prepareCompatibility(Source source, Extension adapter) {
        compatibilitySource = source;
        if (compatibilityPrograms.containsKey(source)) {
            compatibilityProgram = compatibilityPrograms.get(source);
            return;
        }
        AhriPzoeModelProgram linked = null;
        try {
            linked = new AhriPzoeModelProgram(source.id, adapter);
        } catch (RuntimeException | LinkageError failure) {
            PZOLogger.warn("[Ahri] PZO Enhancements model shader unavailable: " + failure);
        }
        compatibilityPrograms.put(source, linked);
        compatibilityProgram = linked;
    }

    private static void closeCompatibility() {
        try {
            for (var program : compatibilityPrograms.values()) {
                if (program != null) program.close();
            }
        } finally {
            compatibilityPrograms.clear();
            compatibilityProgram = null;
            compatibilitySource = null;
        }
    }

    // Back to the state a stock character draw leaves: before any stock draw and at the end of the slot
    private static void endBatch() {
        if (!batchOpen) return;
        batchOpen = false;
        renderer.close();
        GLStateRenderThread.restore();
    }

    private static void flush(Core core, int lightCount, float opacity, AhriPzoeModelProgram program) {
        if (pending.isEmpty()) return;
        batchOpen = true;
        try {
            core.projectionMatrixStack.peek().mul(core.modelViewMatrixStack.peek(), camera);
            renderer.draw(pending, camera, lighting, lightCount, opacity, program);
            if (diagnostics) {
                submitted += pending.size();
                if (program != null && program.pzoe()) submittedPzoe += pending.size();
                if (opacity < 1f) submittedFades += pending.size();
                for (var draw : pending) {
                    if (draw.texture().getUseAlphaChannel()) submittedAlpha++;
                    if (draw.skin() != null) submittedSkinned++;
                if (draw.zombie) submittedZombie++;
                }
            }
        } catch (RuntimeException | LinkageError error) {
            // The queued meshes are lost for this frame; later models and frames draw through stock.
            fail(error);
            endBatch();
        } finally {
            pending.clear();
        }
        if (failed) return;
        if (!announced) {
            announced = true;
            PZOLogger.info("[Ahri] Drawing character meshes through the model queue");
        }
        if (program != null && program.pzoe() && !compatibilityAnnounced) {
            compatibilityAnnounced = true;
            PZOLogger.info("[Ahri] Drawing character meshes with PZO Enhancements materials");
        }
    }

    private static AhriOpaqueMeshRenderer.Draw eligibleDraw(ModelSlotRenderData slot, ModelInstanceRenderData data,
                                                            boolean allowSkinned, AhriOpaqueMeshRenderer.Draw into) {
        Model model = data.model;
        rejectReason = null;
        if (model == null || data.modelInstance == null) return reject("no_model");
        rejectSkinned = !model.isStatic;
        if (!model.isStatic && !allowSkinned) return reject("skinned_material");
        if (data.softwareMesh != null) return reject("software_mesh");
        if (model.effect == null || model.effect.getClass() != zombie.core.skinnedmodel.shader.Shader.class) return reject("effect_class");
        if (model.isStatic != model.effect.isStatic()) return reject("effect_static_mismatch");
        if (model.effect.isInstanced()) return reject("effect_instanced");
        if (!"basicEffect".equalsIgnoreCase(model.effect.getName())) return reject("effect_name");
        if (data.hue != 0f) return reject("hue");
        if (model.mesh == null || model.mesh.vb == null) return reject("no_mesh");
        if (DebugOptions.instance.debugDrawSkipVboDraw.getValue()
                || DebugOptions.instance.debugDrawSkipDrawNonSkinnedModel.getValue()
                || DebugOptions.instance.character.debug.render.skipCharacters.getValue()) return reject("debug_option");
        VertexBufferObject mesh = model.mesh.vb;
        var handle = (VertexBufferObject.Vbo) Access.HANDLE.get(mesh);
        var format = (VertexBufferObject.VertexFormat) Access.FORMAT.get(mesh);
        if (mesh.isStatic != model.isStatic) return reject("mesh_static_mismatch");
        if (handle == null || format == null || handle.faceDataOnly
                || handle.vboId <= 0 || handle.eboId <= 0 || handle.numElements <= 0 || handle.numElements % 3 != 0) return reject("mesh_buffers");
        if (!stockLayout(format, model.isStatic)) return reject("vertex_format");
        int position = format.getElement(0).byteOffset;
        int normal = format.getElement(1).byteOffset;
        int texCoord = format.getElement(uvSlot(model.isStatic)).byteOffset;
        if (handle.vertexStride <= 0 || position < 0 || normal < 0 || texCoord < 0
                || position > handle.vertexStride - 12 || normal > handle.vertexStride - 12
                || texCoord > handle.vertexStride - 8 || handle.vertexStride > 2048) return reject("vertex_offsets");

        var skin = model.isStatic ? null : skinning(data, format, handle.vertexStride, into.skinStorage());
        if (!model.isStatic && skin == null) return null;

        var instance = data.modelInstance;
        Texture materialTexture = instance.tex != null ? instance.tex : model.tex;
        Texture tex = resolvedTexture(materialTexture);
        if (tex == null) return reject(materialTexture == null ? "no_texture" : "texture_unresolved:" + materialTexture.getClass().getSimpleName());
        if (tex.getClass() != Texture.class) return reject("texture_class:" + tex.getClass().getSimpleName());
        if (!tex.isReady() || tex.isDestroyed() || tex.getTextureId() == null || tex.getTextureId().getID() <= 0) return reject("texture_not_ready");
        var script = instance.modelScript;
        int cull = script == null || script.cullFace == -1 ? GL11C.GL_FRONT : script.cullFace;
        if (cull != 0 && cull != GL11C.GL_FRONT && cull != GL11C.GL_BACK && cull != GL11C.GL_FRONT_AND_BACK) return reject("cull_face");
        boolean fullLight = data.ignoreLighting || slot.debugChunkState || DebugOptions.instance.fboRenderChunk.nolighting.getValue();
        float red = fullLight ? 1f : slot.ambientR * .45f;
        float green = fullLight ? 1f : slot.ambientG * .45f;
        float blue = fullLight ? 1f : slot.ambientB * .45f;
        float depth = instance.parent == null ? instance.targetDepth : instance.parent.targetDepth;
        materialTexture.getUVScale(uv);
        into.set(handle.vboId, handle.eboId, handle.numElements, handle.vertexStride,
            position, normal, texCoord, tex, data.xfrm, slot.finalScale, depth, cull, uv.x, uv.y, red, green, blue,
            instance.tintR, instance.tintG, instance.tintB, data);
        into.skin(skin);
        return into.owner(slot, slot.character instanceof IsoZombie);
    }

    // Diagnostics only: which check sent a draw back to stock drawing
    private static String rejectReason;
    private static boolean rejectSkinned;
    private static final java.util.TreeMap<String, long[]> rejects = new java.util.TreeMap<>();

    private static AhriOpaqueMeshRenderer.Draw reject(String reason) {
        if (diagnostics) rejectReason = reason;
        return null;
    }

    private static AhriOpaqueMeshRenderer.Skin rejectSkin(String reason) {
        if (diagnostics) rejectReason = reason;
        return null;
    }

    private static void countReject(String reason) {
        rejects.computeIfAbsent((rejectSkinned ? "skinned." : "static.") + reason, k -> new long[1])[0]++;
    }

    // The game binds vertex element i to attribute i (VertexBufferObject.BeginDraw), so a mesh only draws the same here
    // when its elements sit where the stock shader reads them: static 0 position, 1 normal, 2 uv; skinned 0 position,
    // 1 normal, 2 weights, 3 bone indices, 4 uv. Skinned meshes come from the model importer in that order; the old
    // .txt order (tangent, uv, weights, bones) would draw differently in stock, so it stays stock.
    static boolean stockLayout(VertexBufferObject.VertexFormat format, boolean isStatic) {
        if (format.getNumElements() < (isStatic ? 3 : 5)) return false;
        if (!element(format, 0, VertexType.VertexArray, 12) || !element(format, 1, VertexType.NormalArray, 12)) return false;
        if (isStatic) return element(format, 2, VertexType.TextureCoordArray, 8);
        return element(format, 2, VertexType.BlendWeightArray, 16) && element(format, 3, VertexType.BlendIndexArray, 16)
            && element(format, 4, VertexType.TextureCoordArray, 8);
    }

    static int uvSlot(boolean isStatic) {
        return isStatic ? 2 : 4;
    }

    private static boolean element(VertexBufferObject.VertexFormat format, int index, VertexType type, int size) {
        var element = format.getElement(index);
        return element != null && element.type == type && element.byteSize == size;
    }

    private static Texture resolvedTexture(Texture texture) {
        if (!(texture instanceof SmartTexture composite)) return texture;
        Class<?> type = composite.getClass();
        if (type != CharacterSmartTexture.class && type != ItemSmartTexture.class && type != SmartTexture.class) return null;
        synchronized (composite) {
            // A dirty smart texture can bake a new image while binding. The stock draw owns that preparation.
            return Access.TEXTURE_DIRTY == null || (boolean) Access.TEXTURE_DIRTY.get(composite) ? null : composite.result;
        }
    }

    private static AhriOpaqueMeshRenderer.Skin skinning(ModelInstanceRenderData data,
                                                        VertexBufferObject.VertexFormat format, int stride,
                                                        AhriOpaqueMeshRenderer.Skin into) {
        var palette = data.matrixPalette;
        var skeleton = data.model.mesh.skinningData;
        if (skeleton == null || skeleton.numBones() <= 0) return rejectSkin("no_skeleton");
        // A baked zombie pose replaces the CPU palette, which is then stale for this frame
        var pose = ZombieBakedPose.enabled() ? ZombieBakedPose.fastPose(data) : null;
        if (pose != null) {
            if (pose.clip().bones < skeleton.numBones() || pose.clip().bones > 60) return rejectSkin("baked_bone_count");
        } else if (palette == null) {
            return rejectSkin("no_palette");
        } else if (!palette.isDirect()) {
            return rejectSkin("palette_not_direct");
        } else if (palette.remaining() < skeleton.numBones() * 16 || palette.remaining() > 60 * 16
                || palette.remaining() % 16 != 0) {
            return rejectSkin("palette_size");
        }
        var weights = format.getElement(2);
        var bones = format.getElement(3);
        if (weights.byteOffset < 0 || weights.byteOffset > stride - 16
                || bones.byteOffset < 0 || bones.byteOffset > stride - 16) return rejectSkin("skin_format");
        return into.set(weights.byteOffset, bones.byteOffset, palette).pose(pose);
    }

    private static Source stockProgram(ShaderProgram program, boolean staticMesh) {
        if (!program.isCompiled()) return null;
        int id = program.getShaderID();
        if (id == 0) return null;
        Source compatible = stockPrograms.get(program);
        if (compatible != null && compatible.id == id) return compatible.supported ? compatible : null;
        if (!stockPrograms.containsKey(program)) program.addCompileListener(relinked -> stockPrograms.put(relinked, null));
        boolean stock = (staticMesh
                ? stockSource("basicEffect_static.vert", "18bf18fb879ad7357de3c67fe5d099fd9e34c5eb205bed4da7171f77eb0a2f82")
                : stockSource("basicEffect.vert", "ae7ee698956c4e935d99569ebfa7ad06ef523c87b95b8dd6139cc386b27d8a35"))
            && stockSource("basicEffect.frag", "b67f13d92d38fd25566dce684cb59ae9b434dd692796d0ad2166f03a3bc70ef6")
            && stockSource("util/math.glsl", "bf7bedd50f0d1fc93a0435a7db08afaea741ccb74aa436b0907284ad2b6dfd25")
            && stockSource("util/hueShift.glsl", "96f0894fa0cdf2dcd55a98e96661ece80d11ca59e2a41bdf39438cf3f5f6d6c8");
        Source source = new Source(id, stock);
        stockPrograms.put(program, source);
        return stock ? source : null;
    }

    private static boolean stockSource(String name, String expected) {
        try {
            Path file = Path.of(ZomboidFileSystem.instance.getString("media/shaders/" + name));
            String source = Files.readString(file).replace("\r\n", "\n");
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            return expected.equals(HexFormat.of().formatHex(digest));
        } catch (IOException | RuntimeException | NoSuchAlgorithmException failure) {
            return false;
        }
    }

    private static final class Access {
        static final VarHandle HANDLE = field(VertexBufferObject.class, "handle", VertexBufferObject.Vbo.class);
        static final VarHandle FORMAT = field(VertexBufferObject.class, "vertexFormat", VertexBufferObject.VertexFormat.class);
        static final VarHandle TEXTURE_DIRTY = field(SmartTexture.class, "dirty", boolean.class);

        private static VarHandle field(Class<?> owner, String name, Class<?> type) {
            try {
                var lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
                return lookup.findVarHandle(owner, name, type);
            } catch (ReflectiveOperationException failure) {
                PZOLogger.info("[Ahri] Model field unavailable: " + owner.getSimpleName() + "." + name);
                return null;
            }
        }
    }
}
