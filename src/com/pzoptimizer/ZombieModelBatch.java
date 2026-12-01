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
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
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
    static volatile boolean queueHooked, flushHooked;

    private static final class PassMarker extends TextureDraw.GenericDrawer {
        static final PassMarker BEGIN = new PassMarker();
        @Override public void render() { begin(); }
    }

    private static final class SlotFields {
        static final VarHandle OUTLINE = outline();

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

    public static void queueBegin() {
        SpriteRenderer.instance.drawGeneric(PassMarker.BEGIN);
    }

    private static void begin() {
        if (!queued.isEmpty()) {
            RenderList.Reset();
            queued.clear();
        }
        inPass = !failed && flushHooked && !Core.debug && GL.getCapabilities().OpenGL44 && SlotFields.OUTLINE != null
            && !ViewpointStanddownGovernor.isOwnViewActive() && !ShaderPatchHost.hasLiveModelPatch() && queueAvailable();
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

    public static boolean offer(Model model, ModelSlotRenderData slot, ModelInstanceRenderData item) {
        if (!inPass || model.isStatic || model.effect == null || model.effect.isInstanced()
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

        current.merge(model, 1, Integer::sum);
        if (previous.getOrDefault(model, 0) < MIN_PREVIOUS) return false;
        if (!prepare(slot, item)) return false;
        queued.put(model, instanced);
        RenderList.DrawQueued(slot, item);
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

        var properties = item.properties;
        properties.SetShader(instanced);
        item.UpdateCharacter(instanced);
        slot.UpdateCharacter(properties, item.ignoreLighting);
        properties.SetVector3("TintColour", item.tintR, item.tintG, item.tintB);
        properties.SetFloat("HueChange", item.hue);
        properties.SetFloat("HighResDepthMultiplier", 0f);
        properties.SetMatrix4("transform", IDENTITY);
        properties.SetMatrix4Array("MatrixPalette", item.matrixPalette.duplicate());
        var core = Core.getInstance();
        core.projectionMatrixStack.peek().mul(core.modelViewMatrixStack.peek(), mvp);
        properties.SetMatrix4("mvp", mvp).transpose();
        return true;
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

    private static void drawQueue() {
        int attr = GL11.glGetInteger(GL11.GL_ATTRIB_STACK_DEPTH);
        int client = GL11.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH);
        int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        try {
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
