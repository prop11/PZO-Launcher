package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.jar.JarFile;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryUtil;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.CharacterModelCamera;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.opengl.ShaderProgram;
import zombie.core.skinnedmodel.ModelCameraRenderData;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.*;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.core.textures.TextureID;

/**
 * Real character slots through the game's patched render(), replayed like the sprite ring does. A batch held over
 * several zombies has to give the same pixels, depth and GL state as one batch per zombie.
 */
final class HeldProbe {
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final int SIZE = 64;
    private static final sun.misc.Unsafe UNSAFE = unsafe();

    private record Result(byte[] color, byte[] depth, List<String> state, long batches, long slots) {}

    static void check(String install) throws Exception {
        ring(install);
        slotWithPalette(install);
        prime();
        var enabled = enabledOptions();
        boolean hadPalette = enabled.contains(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        Field installed = ZombieFramePalettePatch.class.getDeclaredField("installed");
        installed.setAccessible(true);
        boolean wasInstalled = installed.getBoolean(null);
        int errors = GL11C.glGetError();
        OpaqueProbe.require(errors == 0, "OpenGL error before the held batch check " + errors);
        for (boolean palette : new boolean[] {false, true}) {
            if (palette) enabled.add(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
            else enabled.remove(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
            installed.setBoolean(null, palette);
            scene(palette);
        }
        installed.setBoolean(null, wasInstalled);
        if (!hadPalette) enabled.remove(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        else enabled.add(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        System.out.println("PASS: a batch held over several zombies matches one batch per zombie in color, depth and the GL "
            + "state left behind, with and without frame palettes, and ends before any other draw");
    }

    // The hook has to verify on the stock ring and on top of the other ring patches, and refuse a changed one
    private static void ring(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install); var in = jar.getInputStream(jar.getJarEntry(RING + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = HeldProbe.class.getClassLoader();
        byte[] backend = SpriteOpenGLBackendPatch.transform(stock, loader);
        for (byte[] current : new byte[][] {null, backend}) {
            byte[] held = AhriHeldBatchPatch.transform(stock, current, loader);
            OpaqueProbe.require(held != null, "ring hook refused the supported ring");
            WorldStatsProbe.verifies(held);
            WorldStatsProbe.verifies(AhriWorldStatsPatch.transform(stock, held, loader));
            var node = new ClassNode();
            new ClassReader(held).accept(node, 0);
            int before = 0, end = 0;
            for (var insn : AsmSupport.findMethod(node, "render", "()V").instructions) {
                if (!(insn instanceof MethodInsnNode call)) continue;
                if (call.name.equals("beforeRun")) before++;
                if (call.name.equals("endRuns")) end++;
            }
            OpaqueProbe.require(before == 1 && end == 2, "ring hooks missing: " + before + ", " + end);
        }
    }

    // In the game the slot already carries the zombie palette rewrite when this goes on
    private static void slotWithPalette(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install); var in = jar.getInputStream(jar.getJarEntry(AhriOpaqueModelPatch.OWNER + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = HeldProbe.class.getClassLoader();
        byte[] ordered = AsmSupport.transform(stock, loader, "ordered slot", ZombieFramePalettePatch::patchOrderedSlot);
        OpaqueProbe.require(ordered != null, "palette rewrite refused the stock slot");
        byte[] both = AhriOpaqueModelPatch.transform(stock, ordered, loader);
        OpaqueProbe.require(both != null, "character hook refused the palette rewrite");
        WorldStatsProbe.verifies(AhriOpaqueModelPatch.OWNER, both);
        var node = new ClassNode();
        new ClassReader(both).accept(node, 0);
        var calls = new ArrayList<String>();
        for (String method : new String[] {"render", "performRenderCharacter"}) {
            for (var insn : AsmSupport.findMethod(node, method, "()V").instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals("com/pzoptimizer/AhriOpaqueModelPass")) calls.add(call.name);
            }
        }
        OpaqueProbe.require(calls.equals(List.of("enterSlot", "renderWhole", "pushClient", "render", "popClient")), "slot hooks: " + calls);
    }

    // Values a world frame leaves in the game's own state cache
    private static void prime() {
        GLStateRenderThread.AlphaFunc.set(GL11.GL_GREATER, 0f);
        GLStateRenderThread.AlphaTest.set(true);
        GLStateRenderThread.Blend.set(true);
        GLStateRenderThread.BlendFuncSeparate.set(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GLStateRenderThread.ColorMask.set(true, true, true, true);
        GLStateRenderThread.DepthFunc.set(GL11.GL_LEQUAL);
        GLStateRenderThread.DepthMask.set(true);
        GLStateRenderThread.DepthTest.set(true);
        GLStateRenderThread.ScissorTest.set(false);
        GLStateRenderThread.StencilFunc.set(GL11.GL_ALWAYS, 0, 255);
        GLStateRenderThread.StencilMask.set(255);
        GLStateRenderThread.StencilOp.set(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
        GLStateRenderThread.StencilTest.set(false);
        GLStateRenderThread.restore();
        var core = Core.getInstance();
        for (int i = 0; i < 3; i++) core.floatParamMap.put(i, 0f);
        var cam = SpriteRenderer.instance.getRenderingState().playerCamera[0];
        cam.offscreenWidth = cam.offscreenHeight = 480;
    }

    private static void scene(boolean framePalette) throws Exception {
        String which = framePalette ? "frame palettes, " : "uploaded bones, ";
        var rigid = mesh(true);
        var skinned = mesh(false);
        int stillProgram = PzoeSkinProbe.link("basicEffect_static.vert", false, new ArrayList<>(), false);
        int skinProgram = PzoeSkinProbe.link("basicEffect.vert", true, new ArrayList<>(), false);
        var still = effect(true, stillProgram);
        var moving = effect(false, skinProgram);
        var textures = new Texture[] {texture(0xff3060c0), texture(0xff40c050), texture(0xffc05030)};
        var slots = new ArrayList<ModelSlotRenderData>();
        var palettes = new ArrayList<FloatBuffer>();
        for (int i = 0; i < 7; i++) {
            var palette = MemoryUtil.memAllocFloat(32);
            new Matrix4f().translation(.1f * i, 0, 0).transpose().get(0, palette);
            new Matrix4f().translation(.1f * i, .2f, 0).transpose().get(16, palette);
            palettes.add(palette);
            slots.add(slot(i, i == 3 ? .5f : 1f, rigid, skinned, still, moving, textures, palette));
        }
        try {
            int client = GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH), attributes = GL11C.glGetInteger(GL11.GL_ATTRIB_STACK_DEPTH);
            Result stock = frame(slots, -1, true, framePalette, true);
            Result each = frame(slots, -1, true, framePalette, false);
            Result held = frame(slots, -1, false, framePalette, false);
            OpaqueProbe.require(each.slots == 0 && held.slots == slots.size() && held.batches == 1,
                which + "expected one batch over " + slots.size() + " zombies: " + held.batches + " over " + held.slots);
            same(which + "mixed slot vs stock", stock, each);
            same(which + "whole horde", each, held);
            int lit = 0;
            for (int i = 0; i < held.color.length; i += 4) if ((held.color[i] | held.color[i + 1] | held.color[i + 2]) != 0) lit++;
            OpaqueProbe.require(lit > 60, which + "horde hardly drew: " + lit + " pixels");

            // Another draw after the fourth zombie splits the batch, and finds the state a character leaves
            each = frame(slots, 4, true, framePalette, false);
            held = frame(slots, 4, false, framePalette, false);
            OpaqueProbe.require(held.batches == 2, which + "batch not split by another draw: " + held.batches);
            same(which + "split horde", each, held);

            // A slot with an outline draws more than its meshes, so it never joins
            set(slots.get(2), "characterOutline", true);
            AhriOpaqueModelPass.beforeRun(run(slots.get(1)));
            AhriOpaqueModelPass.enterSlot(slots.get(2));
            OpaqueProbe.require(!AhriOpaqueModelPass.renderWhole(slots.get(2)), which + "outlined zombie joined a batch");
            set(slots.get(2), "characterOutline", false);

            // One mesh Ahri can't draw gives the whole slot back, with nothing drawn and nothing left open
            slots.get(5).modelData.get(1).hue = .25f;
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            CharacterModelCamera.instance.useWorldIso = true;
            zombie.core.skinnedmodel.ModelCamera.instance = CharacterModelCamera.instance;
            AhriOpaqueModelPass.beforeRun(run(slots.get(5)));
            AhriOpaqueModelPass.enterSlot(slots.get(5));
            OpaqueProbe.require(!AhriOpaqueModelPass.renderWhole(slots.get(5)), which + "unsupported mesh claimed");
            OpaqueProbe.require(Core.getInstance().modelViewMatrixStack.isEmpty() && Core.getInstance().projectionMatrixStack.isEmpty(),
                which + "camera left pushed");
            var blank = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            for (int i = 0; i < blank.length; i += 4) {
                OpaqueProbe.require((blank[i] | blank[i + 1] | blank[i + 2]) == 0, which + "refused zombie left pixels");
            }
            AhriOpaqueModelPass.endRuns();

            // Called outside the ring, nothing follows that could end a batch
            OpaqueProbe.require(!AhriOpaqueModelPass.renderWhole(slots.get(0)), which + "slot held outside the ring");
            OpaqueProbe.require(client == GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH)
                && attributes == GL11C.glGetInteger(GL11.GL_ATTRIB_STACK_DEPTH), which + "attribute stacks not balanced");
            int error = GL11C.glGetError();
            OpaqueProbe.require(error == 0, which + "OpenGL error " + Integer.toHexString(error));
        } finally {
            ZombieFramePalette.finish();
            for (var p : palettes) MemoryUtil.memFree(p);
            GL20C.glDeleteProgram(stillProgram);
            GL20C.glDeleteProgram(skinProgram);
        }
    }

    private static Result frame(List<ModelSlotRenderData> slots, int split, boolean perSlot, boolean framePalette, boolean stock) throws Exception {
        long batches = counter("batchCount"), joined = counter("slotCount");
        GLStateRenderThread.restore();
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        AhriBenchSwitches.stockModels = stock;
        AhriBenchSwitches.slotBatches = perSlot;
        if (framePalette) {
            ZombieFramePalette.begin();
            OpaqueProbe.require(ZombieFramePalette.activeNow(), "frame palette did not start");
        }
        var state = new ArrayList<String>();
        try {
            for (int i = 0; i < slots.size(); i++) {
                if (i == split) {
                    AhriOpaqueModelPass.beforeRun(run(new TextureDraw.GenericDrawer() { @Override public void render() {} }));
                    snapshot(state);
                }
                var slot = slots.get(i);
                var view = new ModelCameraRenderData().init(CharacterModelCamera.instance, i * .3f, true, slot.x, slot.y, 0f, false);
                for (var drawer : new TextureDraw.GenericDrawer[] {view, slot}) {
                    AhriOpaqueModelPass.beforeRun(run(drawer));
                    drawer.render();
                }
            }
            AhriOpaqueModelPass.endRuns();
            snapshot(state);
        } finally {
            AhriBenchSwitches.stockModels = false;
            AhriBenchSwitches.slotBatches = false;
            if (framePalette) ZombieFramePalette.finish();
        }
        return new Result(read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE), read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT), state,
            counter("batchCount") - batches, counter("slotCount") - joined);
    }

    private static void same(String what, Result a, Result b) {
        OpaqueProbe.require(a.state.equals(b.state), what + ": GL state differs\n  " + a.state + "\n  " + b.state);
        OpaqueProbe.require(Arrays.equals(a.depth, b.depth), what + ": depth differs");
        OpaqueProbe.require(Arrays.equals(a.color, b.color), what + ": color differs");
    }

    private static void snapshot(List<String> into) {
        for (int cap : new int[] {GL11.GL_BLEND, GL11.GL_DEPTH_TEST, GL11.GL_ALPHA_TEST, GL11.GL_CULL_FACE, GL11.GL_SCISSOR_TEST,
                GL11.GL_STENCIL_TEST, GL11.GL_TEXTURE_2D}) into.add(Integer.toHexString(cap) + "=" + GL11.glIsEnabled(cap));
        for (int name : new int[] {GL11.GL_DEPTH_FUNC, GL11.GL_DEPTH_WRITEMASK, GL11.GL_ALPHA_TEST_FUNC, GL14.GL_BLEND_SRC_RGB,
                GL14.GL_BLEND_DST_RGB, GL14.GL_BLEND_SRC_ALPHA, GL14.GL_BLEND_DST_ALPHA, GL11.GL_CULL_FACE_MODE,
                GL20.GL_CURRENT_PROGRAM, GL13.GL_ACTIVE_TEXTURE, GL30.GL_VERTEX_ARRAY_BINDING,
                GL11.GL_ATTRIB_STACK_DEPTH, GL11.GL_CLIENT_ATTRIB_STACK_DEPTH}) {
            into.add(Integer.toHexString(name) + "=" + GL11.glGetInteger(name));
        }
        into.add("alphaRef=" + GL11.glGetFloat(GL11.GL_ALPHA_TEST_REF));
        float[] range = new float[2];
        GL11.glGetFloatv(GL11.GL_DEPTH_RANGE, range);
        into.add("depthRange=" + Arrays.toString(range));
        into.add("lastTexture=" + Texture.lastTextureID);
        into.add("stacks=" + Core.getInstance().modelViewMatrixStack.isEmpty() + Core.getInstance().projectionMatrixStack.isEmpty());
    }

    private static ArrayList<TextureDraw> run(TextureDraw.GenericDrawer drawer) {
        var draw = new TextureDraw();
        draw.type = TextureDraw.Type.DrawModel;
        draw.drawer = drawer;
        return new ArrayList<>(List.of(draw));
    }

    private static ModelSlotRenderData slot(int i, float alpha, ModelMesh rigid, ModelMesh skinned, Shader still, Shader moving,
                                            Texture[] textures, FloatBuffer palette) throws Exception {
        var slot = new ModelSlotRenderData();
        slot.character = make(IsoZombie.class);
        slot.object = slot.character;
        slot.animPlayer = make(AnimationPlayer.class);
        slot.animPlayerAngle = Float.NaN;
        slot.alpha = alpha;
        slot.finalScale = 1f;
        slot.squareDepth = .3f + i * .05f;
        slot.x = (i % 3 - 1) * .9f;
        slot.y = (i / 3 - 1) * .9f;
        slot.ambientR = slot.ambientG = slot.ambientB = 1.2f;
        var light = slot.effectLights[0];
        light.x = 1f;
        light.z = .5f;
        light.radius = 10;
        light.r = .2f * (i % 4);
        light.g = .3f;
        slot.modelSlot = make(ModelManager.ModelSlot.class);
        slot.modelSlot.model = make(ModelInstance.class);
        slot.modelData.add(item(slot, skinned, moving, textures[i % 3], palette));
        slot.modelData.add(item(slot, rigid, still, textures[(i + 1) % 3], null));
        slot.modelData.add(item(slot, skinned, moving, textures[(i + 2) % 3], palette));
        return slot;
    }

    private static ModelInstanceRenderData item(ModelSlotRenderData slot, ModelMesh mesh, Shader effect, Texture texture,
                                                FloatBuffer palette) throws Exception {
        var item = new ModelInstanceRenderData();
        var model = make(Model.class);
        set(model, "isStatic", palette == null);
        set(model, "mesh", mesh);
        model.effect = effect;
        model.tag = new Object();
        item.model = model;
        item.modelInstance = make(ModelInstance.class);
        item.modelInstance.model = model;
        item.modelInstance.animPlayer = slot.animPlayer;
        item.modelInstance.tex = texture;
        item.modelInstance.tintR = item.modelInstance.tintG = item.modelInstance.tintB = 1f;
        item.xfrm.translation(0f, palette == null ? .6f : 0f, 0f).transpose();
        item.matrixPalette = palette;
        return item;
    }

    private static ModelMesh mesh(boolean rigid) throws Exception {
        float[] data = rigid ? new float[] {-.2f, 0, 0, 0, 0, 1, 0, 0, .2f, 0, 0, 0, 0, 1, 1, 0, 0, .4f, 0, 0, 0, 1, .5f, 1}
            : new float[] {
                -.3f, 0, 0, 0, 0, 1, .25f, .75f, 0, 0, 0, 1, 0, 0, 0, 0,
                 .3f, 0, 0, 0, 0, 1, .25f, .75f, 0, 0, 0, 1, 0, 0, 1, 0,
                0, .9f, 0, 0, 0, 1, .25f, .75f, 0, 0, 0, 1, 0, 0, .5f, 1};
        var format = new VertexBufferObject.VertexFormat(rigid ? 3 : 5);
        format.setElement(0, VertexBufferObject.VertexType.VertexArray, 12);
        format.setElement(1, VertexBufferObject.VertexType.NormalArray, 12);
        if (rigid) {
            format.setElement(2, VertexBufferObject.VertexType.TextureCoordArray, 8);
        } else {
            format.setElement(2, VertexBufferObject.VertexType.BlendWeightArray, 16);
            format.setElement(3, VertexBufferObject.VertexType.BlendIndexArray, 16);
            format.setElement(4, VertexBufferObject.VertexType.TextureCoordArray, 8);
        }
        format.calculate();
        var handle = new VertexBufferObject.Vbo();
        handle.vboId = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(handle.vboId, data, GL15C.GL_STATIC_DRAW);
        handle.eboId = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(handle.eboId, new int[] {0, 1, 2, 0, 2, 1}, GL15C.GL_STATIC_DRAW);
        handle.numElements = 6;
        handle.vertexStride = format.getStride();
        var vb = make(VertexBufferObject.class);
        set(vb, "handle", handle);
        set(vb, "vertexFormat", format);
        set(vb, "isStatic", rigid);
        var mesh = make(ModelMesh.class);
        mesh.vb = vb;
        if (!rigid) {
            var bones = make(SkinningData.class);
            set(bones, "skeletonHierarchy", new ArrayList<>(List.of(-1, 0)));
            mesh.skinningData = bones;
        }
        return mesh;
    }

    private static Shader effect(boolean rigid, int program) throws Exception {
        // Without the constructors: those compile from the game's own folders
        var shader = make(Shader.class);
        var linked = make(ShaderProgram.class);
        set(shader, "name", "basicEffect");
        set(shader, "isStatic", rigid);
        set(shader, "shaderProgram", linked);
        set(shader, "floatBuffer2", org.lwjgl.BufferUtils.createFloatBuffer(16));
        set(linked, "name", "basicEffect");
        set(linked, "isStatic", rigid);
        set(linked, "onCompiledListeners", new ArrayList<>());
        set(linked, "uniformsByName", new java.util.HashMap<>());
        set(linked, "uvScaleUniforms", new int[10]);
        set(linked, "modelView", new Matrix4f());
        set(linked, "projection", new Matrix4f());
        set(linked, "shaderId", program);
        var onSuccess = ShaderProgram.class.getDeclaredMethod("onCompileSuccess");
        onSuccess.setAccessible(true);
        onSuccess.invoke(linked);
        var shaderSuccess = Shader.class.getDeclaredMethod("onProgramCompiled", ShaderProgram.class);
        shaderSuccess.setAccessible(true);
        shaderSuccess.invoke(shader, linked);
        OpaqueProbe.require(linked.isCompiled() && linked.getShaderID() == program, "probe program not in place");
        return shader;
    }

    private static Texture texture(int abgr) throws Exception {
        int id = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
        GL45C.glTextureStorage2D(id, 1, GL11C.GL_RGBA8, 1, 1);
        GL45C.glTextureSubImage2D(id, 0, 0, 0, 1, 1, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0, abgr));
        var data = make(TextureID.class);
        set(data, "id", id);
        set(data, "width", 1);
        set(data, "height", 1);
        set(data, "widthHw", 1);
        set(data, "heightHw", 1);
        var texture = make(Texture.class);
        set(texture, "dataid", data);
        Field state = zombie.asset.Asset.class.getDeclaredField("priv");
        for (Object asset : new Object[] {texture, data}) {
            Object loaded = make(state.getType());
            set(loaded, "currentState", zombie.asset.Asset.State.READY);
            set(asset, "priv", loaded);
        }
        OpaqueProbe.require(texture.isReady() && !texture.isDestroyed() && texture.getTextureId().getID() == id, "probe texture not ready");
        return texture;
    }

    private static long counter(String name) throws Exception {
        Field field = AhriOpaqueModelPass.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(null);
    }

    private static byte[] read(int format, int type) {
        var buffer = ByteBuffer.allocateDirect(SIZE * SIZE * 4);
        GL11C.glReadPixels(0, 0, SIZE, SIZE, format, type, buffer);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    @SuppressWarnings("unchecked")
    private static <T> T make(Class<T> type) throws InstantiationException {
        return (T) UNSAFE.allocateInstance(type);
    }

    @SuppressWarnings("deprecation")
    private static void set(Object target, String name, Object value) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!f.getName().equals(name)) continue;
                long at = UNSAFE.objectFieldOffset(f);
                if (value instanceof Boolean b) UNSAFE.putBoolean(target, at, b);
                else if (value instanceof Integer i) UNSAFE.putInt(target, at, i);
                else UNSAFE.putObject(target, at, value);
                return;
            }
        }
        throw new NoSuchFieldException(target.getClass() + "." + name);
    }

    @SuppressWarnings("unchecked")
    private static EnumSet<LaunchOptimization> enabledOptions() throws Exception {
        Field set = Class.forName("com.pzoptimizer.LaunchOptimization$Active").getDeclaredField("ENABLED");
        set.setAccessible(true);
        return (EnumSet<LaunchOptimization>) set.get(null);
    }

    private static sun.misc.Unsafe unsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
