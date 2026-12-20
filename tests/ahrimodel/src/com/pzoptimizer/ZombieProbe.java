package com.pzoptimizer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryUtil;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;

/**
 * Zombie meshes through Ahri's copy of the palette-rewritten PZOE program. Bones read from a frame palette page and
 * from a baked clip must give the same pixels and depth as the same bones uploaded as MatrixPalette.
 */
final class ZombieProbe {
    private static final sun.misc.Unsafe UNSAFE = unsafe();

    static void check(AhriOpaqueMeshRenderer renderer, Extension extension, OpaqueProbe.Image tex, int indices)
            throws Exception {
        var enabled = enabledOptions();
        boolean hadPalette = enabled.contains(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        boolean hadBaked = enabled.contains(LaunchOptimization.ZOMBIE_BAKED_POSE);
        enabled.add(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        enabled.add(LaunchOptimization.ZOMBIE_BAKED_POSE);
        Field installed = ZombieFramePalettePatch.class.getDeclaredField("installed");
        installed.setAccessible(true);
        boolean wasInstalled = installed.getBoolean(null);
        installed.setBoolean(null, true);
        for (boolean pzoe : new boolean[] {true, false}) {
            run(renderer, pzoe ? extension : null, tex, indices, installed);
        }
        if (Boolean.getBoolean("pzo.ahriStream")) StreamProbe.run(renderer, extension);
        installed.setBoolean(null, wasInstalled);
        if (!hadPalette) enabled.remove(LaunchOptimization.ZOMBIE_FRAME_PALETTE);
        if (!hadBaked) enabled.remove(LaunchOptimization.ZOMBIE_BAKED_POSE);
        OpaqueProbe.require(GL11C.glGetError() == GL11C.GL_NO_ERROR, "zombie palette OpenGL error");
        System.out.println("PASS: zombie meshes read live frame palettes and baked clips through Ahri's copies of the "
            + "PZOE and stock programs, matching MatrixPalette color and depth, and restore the storage binding");
    }

    private static void run(AhriOpaqueMeshRenderer renderer, Extension extension, OpaqueProbe.Image tex, int indices,
                            Field installed) throws Exception {
        String which = extension != null ? "PZOE copy, " : "stock copy, ";
        int source = PzoeSkinProbe.link("basicEffect.vert", true, new java.util.ArrayList<>(), extension != null);
        // The first one is compiled and stored, so everything below draws with a copy made from its binary
        long hits = ShaderCache.rawHits.get();
        new AhriPzoeModelProgram(source, extension).close();
        var copy = new AhriPzoeModelProgram(source, extension);
        OpaqueProbe.require(ShaderCache.isOn() && ShaderCache.rawHits.get() > hits, which + "second copy wasn't made from the stored binary");
        int vertices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(vertices, new float[] {
            -.32f,-.5f,0, 0,0,1, 0,0, .25f,.75f,0,0, 0,1,0,0,
             .32f,-.5f,0, 0,0,1, 1,0, .25f,.75f,0,0, 0,1,0,0,
               0,.55f,0, 0,0,1, .5f,1, .25f,.75f,0,0, 0,1,0,0
        }, GL15C.GL_STATIC_DRAW);
        FloatBuffer palette = MemoryUtil.memAllocFloat(32);
        FloatBuffer clipRows = MemoryUtil.memAllocFloat(2 * 2 * 16);
        try {
            int binding = GL11C.glGetInteger(GL43C.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS) - 1;
            OpaqueProbe.require(copy.skinned() && copy.framePalette, "palette copy not bound to the frame palette");
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, binding, vertices);
            ZombieFramePalette.begin();
            OpaqueProbe.require(ZombieFramePalette.activeNow(), "frame palette did not start");
            new Matrix4f().translation(.25f,0,0).transpose().get(0, palette);
            new Matrix4f().translation(.75f,0,0).transpose().get(16, palette);

            var slot = zombieSlot();
            var item = zombieItem(slot);
            long uploads = counter("uploads"), baked = counter("bakedDraws");

            var liveDraw = draw(vertices, indices, tex, item, slot);
            liveDraw.skin(liveDraw.skinStorage().set(32, 48, palette));
            compare(renderer, copy, liveDraw, which + "live frame palette");
            OpaqueProbe.require(counter("uploads") > uploads, "zombie draw did not use a frame palette page");

            // Two frames of two bones (.25/.75, then .5/1.0); halfway is exact in binary, so CPU and GPU blends agree
            new Matrix4f().translation(.25f, 0, 0).transpose().get(0, clipRows);
            new Matrix4f().translation(.75f, 0, 0).transpose().get(16, clipRows);
            new Matrix4f().translation(.5f, 0, 0).transpose().get(32, clipRows);
            new Matrix4f().translation(1f, 0, 0).transpose().get(48, clipRows);
            var clip = new ZombieBakedPose.Clip(clipRows, 2, 2, 1f);
            var pose = new ZombieBakedPose.Pose(clip, 0, 8, .5f);
            var bakedDraw = draw(vertices, indices, tex, item, slot);
            bakedDraw.skin(bakedDraw.skinStorage().set(32, 48, null).pose(pose));
            compare(renderer, copy, bakedDraw, which + "baked clip");
            OpaqueProbe.require(counter("bakedDraws") > baked, "zombie draw did not use the baked clip page");
            ZombieFramePalette.finish();
            OpaqueProbe.require(GL30C.glGetIntegeri(GL43C.GL_SHADER_STORAGE_BUFFER_BINDING, binding) == vertices,
                which + "storage binding not restored after the pass");
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, binding, 0);

            // Every pass takes the next mapped page set. A palette must never change under a frame still drawing it
            for (int pass = 0; pass < 12; pass++) {
                new Matrix4f().translation(pass % 2 == 0 ? .25f : -.75f, 0, 0).transpose().get(0, palette);
                new Matrix4f().translation(pass % 2 == 0 ? .75f : -.25f, 0, 0).transpose().get(16, palette);
                ZombieFramePalette.begin();
                GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
                OpaqueProbe.draw(renderer, List.of(liveDraw), new Matrix4f(), new float[30], 0, 1f, copy);
                ZombieFramePalette.finish();
                palette.put(0, 99f);
                int right = OpaqueProbe.pixel(50, 32), leftSide = OpaqueProbe.pixel(16, 32);
                OpaqueProbe.require(pass % 2 == 0 ? right != 0 && leftSide == 0 : right == 0 && leftSide != 0,
                    which + "pass " + pass + " drew another pass's bones");
            }
        } finally {
            ZombieFramePalette.finish();
            copy.close();
            GL20C.glDeleteProgram(source);
            GL15C.glDeleteBuffers(vertices);
            MemoryUtil.memFree(palette);
            MemoryUtil.memFree(clipRows);
        }
    }

    /** The zombie draw against the same bones as a plain MatrixPalette upload (the non-zombie path). */
    private static void compare(AhriOpaqueMeshRenderer renderer, AhriPzoeModelProgram copy,
                                AhriOpaqueMeshRenderer.Draw zombie, String what) {
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(zombie), new Matrix4f(), new float[30], 0, 1f, copy);
        byte[] color = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE), depth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);
        OpaqueProbe.require(OpaqueProbe.pixel(16,32) == 0 && OpaqueProbe.pixel(56,32) != 0, what + ": bones did not move the mesh");
        zombie.zombie = false;
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(zombie), new Matrix4f(), new float[30], 0, 1f, copy);
        zombie.zombie = true;
        OpaqueProbe.require(Arrays.equals(color, read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE)), what + ": color differs from MatrixPalette");
        OpaqueProbe.require(Arrays.equals(depth, read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT)), what + ": depth differs from MatrixPalette");
    }

    private static AhriOpaqueMeshRenderer.Draw draw(int vertices, int indices, OpaqueProbe.Image tex,
                                                    ModelInstanceRenderData item, ModelSlotRenderData slot) {
        return new AhriOpaqueMeshRenderer.Draw().set(vertices, indices, 3, 64, 0, 12, 24, tex, new Matrix4f(), 1f, .35f, 0,
            1, 1, .6f, .5f, .4f, 1, 1, 1, item).owner(slot, true);
    }

    static ModelSlotRenderData zombieSlot() throws Exception {
        var slot = new ModelSlotRenderData();
        slot.character = (IsoZombie) UNSAFE.allocateInstance(IsoZombie.class);
        Field ready = ModelSlotRenderData.class.getDeclaredField("ready");
        ready.setAccessible(true);
        ready.setBoolean(slot, true);
        OpaqueProbe.require(slot.getModelData() == slot.modelData, "slot model data");
        return slot;
    }

    static ModelInstanceRenderData zombieItem(ModelSlotRenderData slot) throws Exception {
        var item = new ModelInstanceRenderData();
        var model = (Model) UNSAFE.allocateInstance(Model.class);
        model.tag = new Object();
        item.model = model;
        item.modelInstance = (ModelInstance) UNSAFE.allocateInstance(ModelInstance.class);
        item.modelInstance.animPlayer = slot.animPlayer;
        return item;
    }

    private static long counter(String name) throws Exception {
        Field field = ZombieFramePalette.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(null);
    }

    @SuppressWarnings("unchecked")
    private static EnumSet<LaunchOptimization> enabledOptions() throws Exception {
        Class<?> active = Class.forName("com.pzoptimizer.LaunchOptimization$Active");
        Field set = active.getDeclaredField("ENABLED");
        set.setAccessible(true);
        return (EnumSet<LaunchOptimization>) set.get(null);
    }

    private static byte[] read(int format, int type) {
        var buffer = ByteBuffer.allocateDirect(64 * 64 * 4);
        GL11C.glReadPixels(0, 0, 64, 64, format, type, buffer);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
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
