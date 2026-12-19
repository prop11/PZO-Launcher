package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL43;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.rendering.RenderList;
import zombie.core.rendering.ShaderParameter;
import zombie.core.rendering.ShaderPropertyBlock;
import zombie.core.skinnedmodel.ModelCameraRenderData;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelInstanceTextureCreator;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.skinnedmodel.shader.ShaderManager;
import zombie.core.textures.SmartTexture;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;

/** Feeds compatible fully visible zombies to B42's instanced model queue during the moving-object pass. */
public final class ZombieModelBatch {
    private static final String SELF = "com/pzoptimizer/ZombieModelBatch";
    private static final String MODEL = "zombie/core/skinnedmodel/model/Model";
    private static final String SHADER = "Lzombie/core/skinnedmodel/shader/Shader;";
    private static final String DRAW = "(Lzombie/core/skinnedmodel/model/ModelSlotRenderData;"
        + "Lzombie/core/skinnedmodel/model/ModelInstanceRenderData;)V";
    private static final String RENDER_LIST = "zombie/core/rendering/RenderList";
    private static final String BASIC = "basicEffect";
    private static final int MIN_PREVIOUS = 10;
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static final Matrix4f mvp = new Matrix4f();
    private static final IdentityHashMap<Model, Shader> queued = new IdentityHashMap<>();
    private static IdentityHashMap<Model, Integer> previous = new IdentityHashMap<>(), current = new IdentityHashMap<>();
    private static Shader instanced;
    private static boolean inPass, started, failed, logged;
    static volatile boolean queueHooked, flushHooked, orderedModelHooked;
    private static boolean orderedRun;
    private static int orderedPage = -1;
    private static long crossSlotRuns, crossSlotDraws;
    private static int queuedOrdered;
    private static ModelInstanceRenderData boundaryFirst, boundarySecond;

    private static final class PassMarker extends TextureDraw.GenericDrawer {
        static final PassMarker BEGIN = new PassMarker();
        @Override public void render() { begin(); }
    }

    private static final class SlotFields {
        static final VarHandle OUTLINE = outline();
        static final VarHandle CREATOR = creator();
        static final VarHandle OPAQUE = opaque();

        private static VarHandle opaque() {
            try {
                return MethodHandles.privateLookupIn(RenderList.class, MethodHandles.lookup())
                    .findStaticVarHandle(RenderList.class, "OpaqueLists", HashMap.class);
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static VarHandle creator() {
            try {
                return MethodHandles.privateLookupIn(ModelSlotRenderData.class, MethodHandles.lookup())
                    .findVarHandle(ModelSlotRenderData.class, "textureCreator", ModelInstanceTextureCreator.class);
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static VarHandle outline() {
            try {
                return MethodHandles.privateLookupIn(ModelSlotRenderData.class, MethodHandles.lookup())
                    .findVarHandle(ModelSlotRenderData.class, "characterOutline", boolean.class);
            } catch (ReflectiveOperationException e) {
                PZOLogger.warn("[ZombieModelBatch] Character outline flag unavailable");
                return null;
            }
        }
    }

    private ZombieModelBatch() {}

    static boolean legacyEnabled() {
        return LaunchOptimization.ZOMBIE_MODEL_BATCH.enabled() && !LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled();
    }

    /** True too when the game's flag can't be read. */
    static boolean outlined(ModelSlotRenderData slot) {
        return SlotFields.OUTLINE == null || (boolean) SlotFields.OUTLINE.get(slot);
    }

    static boolean passHookEnabled() {
        return legacyEnabled() || LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled();
    }

    public static void queueBegin() {
        SpriteRenderer.instance.drawGeneric(PassMarker.BEGIN);
    }

    private static void begin() {
        if (!queued.isEmpty()) {
            RenderList.Reset();
            queued.clear();
        }
        if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled() && flushHooked) ZombieFramePalette.begin();
        inPass = legacyEnabled() && !failed && flushHooked && !Core.debug && GL.getCapabilities().OpenGL44 && SlotFields.OUTLINE != null
            && !ViewpointStanddownGovernor.ownViewNow() && !Extensions.instancingBroken() && queueAvailable();
        started = inPass;
    }

    private static boolean queueAvailable() {
        if (queueHooked) return true;
        try {
            Class.forName("zombie.core.rendering.RenderList$QueuedModelList", false, Model.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            PZOLogger.warn("[ZombieModelBatch] Model render queue unavailable");
        }
        if (!queueHooked) failed = true;
        return queueHooked;
    }

    static boolean ownsCharacterPreparation(IsoZombie zombie, int player) {
        return legacyEnabled() && zombie.getAlpha(player) == 1.0f;
    }

    public static int renderOrderedRun(TextureDraw first, ArrayList<TextureDraw> ops, int index) {
        if (!orderedModelHooked || !ZombieFramePalette.crossSlotAvailable() || failed
                || SlotFields.OUTLINE == null || SlotFields.CREATOR == null || SlotFields.OPAQUE == null
                || !((HashMap<?, ?>) SlotFields.OPAQUE.get()).isEmpty() || !queueAvailable() || Extensions.instancingBroken()) {
            runOne(first, ops, index);
            return index;
        }
        ModelInstanceRenderData layer = orderedLayer(ops, index);
        if (layer == null) {
            if (renderOrderedBoundary(ops, index)) return index + 3;
            runOne(first, ops, index);
            return index;
        }
        Texture material = orderedMaterial(layer);
        int end = index + 2;
        while (end < index + 256) {
            ModelInstanceRenderData next = orderedLayer(ops, end);
            if (next == null || next.model != layer.model || orderedMaterial(next) != material) break;
            end += 2;
        }
        if (end == index + 2) {
            if (renderOrderedBoundary(ops, index)) return index + 3;
            runOne(first, ops, index);
            return index;
        }

        orderedRun = true;
        try {
            for (int i = index; i < end; i++) ops.get(i).run();
        } finally {
            try {
                finishOrdered();
            } finally {
                orderedRun = false;
            }
        }
        return end - 1;
    }

    private static boolean renderOrderedBoundary(ArrayList<TextureDraw> ops, int index) {
        ModelSlotRenderData before = orderedSlot(ops, index);
        ModelSlotRenderData after = orderedSlot(ops, index + 2);
        if (before == null || after == null) return false;
        ModelInstanceRenderData a = validLayer(before.modelData.get(before.modelData.size() - 1));
        ModelInstanceRenderData b = validLayer(after.modelData.get(0));
        if (a == null || b == null || a.model != b.model || orderedMaterial(a) != orderedMaterial(b)) return false;

        orderedRun = true;
        boundaryFirst = a;
        boundarySecond = b;
        try {
            for (int i = index; i < index + 4; i++) ops.get(i).run();
        } finally {
            try {
                finishOrdered();
            } finally {
                boundaryFirst = null;
                boundarySecond = null;
                orderedRun = false;
            }
        }
        return true;
    }

    private static void runOne(TextureDraw first, ArrayList<TextureDraw> ops, int index) {
        if (LaunchOptimization.ATLAS_SPRITE_BATCH.enabled()) AtlasSpriteBatch.render(first, ops, index);
        else first.run();
    }

    private static ModelInstanceRenderData orderedLayer(ArrayList<TextureDraw> ops, int index) {
        ModelSlotRenderData slot = orderedSlot(ops, index);
        return slot != null && slot.modelData.size() == 1 ? validLayer(slot.modelData.get(0)) : null;
    }

    private static ModelSlotRenderData orderedSlot(ArrayList<TextureDraw> ops, int index) {
        if (index + 1 >= ops.size() || ops.get(index).type != TextureDraw.Type.DrawModel
                || ops.get(index + 1).type != TextureDraw.Type.DrawModel
                || !(ops.get(index).drawer instanceof ModelCameraRenderData)
                || !(ops.get(index + 1).drawer instanceof ModelSlotRenderData slot)
                || !(slot.character instanceof IsoZombie) || slot.alpha != 1f || slot.modelData.isEmpty()
                || slot.getModelData() != slot.modelData || slot.inVehicle || slot.renderToTexture || slot.IsRenderingToCard()
                || slot.debugChunkState || slot.finalScale != 1f || (boolean) SlotFields.OUTLINE.get(slot)) return null;
        var creator = (ModelInstanceTextureCreator) SlotFields.CREATOR.get(slot);
        if (creator != null && !creator.isRendered()) return null;
        for (ModelInstanceRenderData item : slot.modelData) {
            var textureInit = item.modelInstance == null ? null : item.modelInstance.getTextureInitializer();
            if (textureInit != null && !textureInit.isRendered()) return null;
        }
        return slot;
    }

    private static ModelInstanceRenderData validLayer(ModelInstanceRenderData item) {
        if (item.model == null || item.model.isStatic || item.model.effect == null || item.model.effect.isInstanced()
                || !ZombieFramePalette.supports(item.model.effect) || item.modelInstance == null
                || item.softwareMesh != null
                || (ZombieBakedPose.enabled() && ZombieBakedPose.fastPose(item) != null)
                || item.matrixPalette == null || item.matrixPalette.remaining() == 0
                || item.matrixPalette.remaining() > 60 * 16) return null;
        var script = item.modelInstance.modelScript;
        if (script != null && script.cullFace != -1 && script.cullFace != GL11.GL_FRONT) return null;
        Texture texture = orderedMaterial(item);
        if (texture == null || texture instanceof SmartTexture || texture.getUseAlphaChannel()
                || !texture.isReady() || texture.isDestroyed() || texture.getWidth() != texture.getWidthHW()
                || texture.getHeight() != texture.getHeightHW()) return null;
        return item;
    }

    private static Texture orderedMaterial(ModelInstanceRenderData item) {
        return item.modelInstance.tex != null ? item.modelInstance.tex : item.model.tex;
    }

    public static boolean offer(Model model, ModelSlotRenderData slot, ModelInstanceRenderData item) {
        if (!orderedRun) return offerInternal(model, slot, item);
        if (boundaryFirst != null && item != boundaryFirst && item != boundarySecond) {
            if (queuedOrdered != 0) finishOrdered();
            return false;
        }
        if (offerInternal(model, slot, item)) {
            if (item == boundarySecond) finishOrdered();
            return true;
        }
        finishOrdered();
        orderedRun = false;
        return false;
    }

    private static boolean offerInternal(Model model, ModelSlotRenderData slot, ModelInstanceRenderData item) {
        if ((!inPass && !orderedRun) || failed || model.isStatic || model.effect == null || model.effect.isInstanced()
            || !BASIC.equals(model.effect.getName()) || (model.tex != null && model.tex.getUseAlphaChannel())
            || slot.alpha != 1f || !(slot.character instanceof IsoZombie)
            || slot.inVehicle || slot.renderToTexture || slot.IsRenderingToCard() || slot.finalScale != 1f
            || (boolean) SlotFields.OUTLINE.get(slot) || slot.debugChunkState || slot.getModelData() != slot.modelData
            || item.matrixPalette == null || item.matrixPalette.remaining() == 0
            || item.matrixPalette.remaining() > 60 * 16 || item.softwareMesh != null
            || item.modelInstance.model != model || model.mesh == null || !model.mesh.isReady()) return false;
        Texture material = item.tex == null ? model.tex : item.tex;
        if (material instanceof SmartTexture smart) material = smart.result;
        if (material == null || !material.isReady() || material.isDestroyed()
                || material.getWidth() != material.getWidthHW() || material.getHeight() != material.getHeightHW()) return false;

        if (!orderedRun) {
            current.merge(model, 1, Integer::sum);
            if (previous.getOrDefault(model, 0) < MIN_PREVIOUS) return false;
        }
        if (!prepare(slot, item)) return false;
        queued.put(model, instanced);
        RenderList.DrawQueued(slot, item);
        if (orderedRun) queuedOrdered++;
        return true;
    }

    private static boolean prepare(ModelSlotRenderData slot, ModelInstanceRenderData item) {
        try {
            return prepareProperties(slot, item);
        } catch (RuntimeException e) {
            inPass = false;
            failed = true;
            PZOLogger.warn("[ZombieModelBatch] Instance preparation failed: " + e);
            return false;
        }
    }

    private static boolean prepareProperties(ModelSlotRenderData slot, ModelInstanceRenderData item) {
        if (instanced == null) {
            instanced = ShaderManager.instance.getOrCreateShader(BASIC, false, true);
            if (instanced == null || !instanced.isInstanced() || instanced.instancedData == null
                    || !instanced.getShaderProgram().isCompiled()) {
                inPass = false;
                failed = true;
                PZOLogger.warn("[ZombieModelBatch] The game's instanced shader is unavailable");
                return false;
            }
        }
        if (!instanced.getShaderProgram().isCompiled()) return false;
        if (!matchesLiveShader() || (orderedRun && (!ShaderPatchHost.instancedReady()
                || !ZombieFramePalette.crossBlockReady(instanced.getID())))) return false;

        var properties = item.properties;
        setShaderKeeping(properties);
        item.UpdateCharacter(instanced);
        slot.UpdateCharacter(properties, item.ignoreLighting);
        properties.SetVector3("TintColour", item.tintR, item.tintG, item.tintB);
        properties.SetFloat("HueChange", item.hue);
        properties.SetFloat("HighResDepthMultiplier", 0f);
        properties.SetMatrix4("transform", IDENTITY);
        if (orderedRun) {
            int address = ZombieFramePalette.crossSlotPalette(item.matrixPalette);
            if (address < 0) return false;
            int page = ZombieFramePalette.crossPage(address);
            if (orderedPage != -1 && orderedPage != page) finishOrdered();
            orderedPage = page;
            properties.SetInt("PzoPaletteBase", ZombieFramePalette.crossBase(address));
        } else {
            properties.SetMatrix4Array("MatrixPalette", item.matrixPalette.duplicate());
        }
        var core = Core.getInstance();
        core.projectionMatrixStack.peek().mul(core.modelViewMatrixStack.peek(), mvp);
        properties.SetMatrix4("mvp", mvp).transpose();
        if (ShaderPatchHost.generateInstanced) Extensions.instanceProperties(item, properties);
        return true;
    }

    // The generated program carries every live basicEffect patch; the game's own instanced copy carries none, so it
    // only stands in when no patch touches basicEffect
    private static boolean matchesLiveShader() {
        if (ShaderPatchHost.instancedReady()) return true;
        if (ShaderPatchHost.generateInstanced) ShaderPatchHost.retryInstanced(instanced.getShaderProgram());
        return !ShaderPatchHost.generateInstanced && !ShaderPatchHost.hasLiveModelPatch();
    }

    private static final class BlockFields {
        static final VarHandle SHADER = shader();

        private static VarHandle shader() {
            try {
                return MethodHandles.privateLookupIn(ShaderPropertyBlock.class, MethodHandles.lookup())
                    .findVarHandle(ShaderPropertyBlock.class, "shader", Shader.class);
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    }

    // SetShader swaps every value named in the instanced struct for a zeroed copy, which would drop what the game
    // thread put there this frame (PZOE's snow, wetness, look). Those come back afterwards; the rest start at their
    // GLSL default, since an SSBO member has none of its own.
    private static final java.util.WeakHashMap<ShaderPropertyBlock, Object> boundBuffer = new java.util.WeakHashMap<>();

    private static void setShaderKeeping(ShaderPropertyBlock properties) {
        // A rebuild of the program makes a new instancedData with its own layout, so the block binds again
        Object buffer = instanced.instancedData;
        if (BlockFields.SHADER != null && BlockFields.SHADER.get(properties) == instanced && boundBuffer.get(properties) == buffer) return;
        var members = ShaderPatchHost.instancedMembers();
        java.util.HashMap<String, ShaderParameter> kept = new java.util.HashMap<>();
        for (var m : members) {
            ShaderParameter p = properties.GetParameter(m.name);
            if (p != null) kept.put(m.name, new ShaderParameter(p));
        }
        // Through null: stock SetShader drops memRealloc's result when it goes straight from one shader to another
        properties.SetShader(null);
        properties.SetShader(instanced);
        boundBuffer.put(properties, buffer);
        for (var m : members) {
            ShaderParameter now = properties.GetParameter(m.name);
            if (now == null) continue;
            ShaderParameter old = kept.get(m.name);
            if (old != null) now.Copy(old, false, true);
            else if (m.initial != null) setInitial(properties, m);
        }
    }

    private static void setInitial(ShaderPropertyBlock properties, InstancedModelShader.Member m) {
        float[] v = InstancedModelShader.parseInitial(m.initial);
        if (v == null || m.length > 0) return;
        switch (m.type) {
            case "float" -> properties.SetFloat(m.name, v[0]);
            case "vec2" -> properties.SetVector2(m.name, v[0], v[v.length > 1 ? 1 : 0]);
            case "vec3" -> properties.SetVector3(m.name, v[0], v[v.length > 2 ? 1 : 0], v[v.length > 2 ? 2 : 0]);
            case "vec4" -> properties.SetVector4(m.name, v[0], v[v.length > 3 ? 1 : 0], v[v.length > 3 ? 2 : 0], v[v.length > 3 ? 3 : 0]);
            default -> { }
        }
    }

    public static Shader queuedEffect(Model model) {
        return queued.getOrDefault(model, model.effect);
    }

    public static void flush() {
        inPass = false;
        try {
            if (queued.isEmpty()) RenderList.RenderOpaque();
            else drawQueue();
        } finally {
            if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) ZombieFramePalette.finish();
            queued.clear();
            if (started) {
                var last = previous;
                previous = current;
                current = last;
                current.clear();
                started = false;
            }
        }
    }

    private static void finishOrdered() {
        if (queuedOrdered == 0) return;
        int count = queuedOrdered;
        try {
            ZombieFramePalette.bindCrossPage(instanced.getID(), orderedPage);
            drawQueue();
            crossSlotRuns++;
            crossSlotDraws += count;
        } finally {
            ZombieFramePalette.endCrossPage();
            RenderList.ResetOpaque();
            queued.clear();
            orderedPage = -1;
            queuedOrdered = 0;
        }
    }

    static String orderedReport() {
        return "cross-slot runs " + crossSlotRuns + ", cross-slot draw items " + crossSlotDraws;
    }

    private static void drawQueue() {
        int attr = GL11.glGetInteger(GL11.GL_ATTRIB_STACK_DEPTH);
        int client = GL11.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH);
        int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        try {
            if (ShaderPatchHost.generateInstanced && instanced != null) {
                int id = instanced.getID();
                GL20.glUseProgram(id);
                Extensions.instancedProgram(id);
                GL20.glUseProgram(program);
            }
            RenderList.RenderOpaque();
            if (!logged) {
                logged = true;
                PZOLogger.info("[ZombieModelBatch] Drawing instanced zombie meshes");
            }
        } catch (RuntimeException e) {
            failed = true;
            while (GL11.glGetInteger(GL11.GL_ATTRIB_STACK_DEPTH) > attr) GL11.glPopAttrib();
            while (GL11.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH) > client) GL11.glPopClientAttrib();
            GL43.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
            GL20.glUseProgram(program);
            WorldRenderScale.notifyRawProgram(program);
            ShaderHelper.forgetCurrentlyBound();
            GLStateRenderThread.restore();
            PZOLogger.warn("[ZombieModelBatch] Instanced drawing failed, stock drawing resumes next pass: " + e);
        } finally {
            Texture.lastTextureID = -1;
            SpriteRenderer.ringBuffer.restoreVbos = true;
            SpriteRenderer.ringBuffer.restoreBoundTextures = true;
        }
    }

    static boolean patchCell(ClassNode node) {
        var method = AsmSupport.findMethod(node, "renderMovingObjects", "()V");
        if (method == null) return false;
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals("zombie/core/SpriteRenderer")
                    && call.name.equals("renderQueued") && call.desc.equals("()V")) {
                method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "queueBegin", "()V", false));
                return true;
            }
        }
        return false;
    }

    static boolean patchModel(ClassNode node) {
        var method = AsmSupport.findMethod(node, "DrawSolid", DRAW);
        if (method == null) return false;
        var stock = new LabelNode();
        var pre = new InsnList();
        for (int i = 0; i < 3; i++) pre.add(new VarInsnNode(Opcodes.ALOAD, i));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "offer", "(L" + MODEL + ";" + DRAW.substring(1, DRAW.length() - 1) + "Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(new InsnNode(Opcodes.RETURN));
        pre.add(stock);
        method.instructions.insert(pre);
        return true;
    }

    static boolean patchQueue(ClassNode node) {
        int count = 0;
        for (var method : node.methods) {
            if (!method.name.equals("GetEffect") && !method.name.equals("GetProperties")
                    && !method.name.equals("DrawCount")) continue;
            for (var insn : method.instructions.toArray()) {
                if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                        && field.owner.equals(MODEL) && field.name.equals("effect") && field.desc.equals(SHADER)) {
                    method.instructions.set(field, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        SELF, "queuedEffect", "(L" + MODEL + ";)" + SHADER, false));
                    count++;
                }
            }
        }
        return count == 5;
    }

    static boolean patchTextureDraw(ClassNode node) {
        var method = AsmSupport.findMethod(node, "run", "()V");
        if (method == null) return false;
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(RENDER_LIST)
                    && call.name.equals("RenderOpaque") && call.desc.equals("()V")) {
                call.owner = SELF;
                call.name = "flush";
                return true;
            }
        }
        return false;
    }
}
