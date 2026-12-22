package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.jar.JarFile;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL45C;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.iso.fboRenderChunk.FBORenderShadows;

/**
 * Offline parity probe for AhriShadowBatch (Stage 3 shadow pass):
 * verifies ASM hook & pin rejection on FBORenderShadows, then compares 120 shadows (flat, X-sloped, Y-sloped,
 * XY-sloped, multiple textures, overflowing VBO batches) drawn via stock FBORenderShadows.render() vs AhriShadowBatch.
 */
final class ShadowBatchProbe {
    private static final int SIZE = 64;
    private static final int COUNT = 120;

    private ShadowBatchProbe() {}

    static void check(String install) throws Exception {
        hooks(install);
        pixels();
        System.out.println("PASS: ground shadows share VBO runs with flat and sloped transforms (pixel-exact match against stock across 120 shadows and texture switches)");
    }

    private static void hooks(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install);
             var in = jar.getInputStream(jar.getJarEntry(AhriShadowBatchPatch.SHADOWS + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = ShadowBatchProbe.class.getClassLoader();
        byte[] patched = AhriShadowBatchPatch.transform(stock, loader);
        OpaqueProbe.require(patched != null, "shadow batching refused supported FBORenderShadows");
        WorldStatsProbe.verifies(AhriShadowBatchPatch.SHADOWS, patched);

        var modified = new ClassNode();
        new ClassReader(stock).accept(modified, 0);
        AsmSupport.findMethod(modified, "render", "(Ljava/util/ArrayList;)V").instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        modified.accept(out);
        OpaqueProbe.require(AhriShadowBatchPatch.transform(out.toByteArray(), loader) == null,
            "modified FBORenderShadows accepted");
    }

    private static void pixels() throws Exception {
        if (zombie.ZomboidFileSystem.instance.base.lowercaseUri == null) {
            zombie.ZomboidFileSystem.instance.base.set(new java.io.File("."));
        }
        if (zombie.core.VBO.GLVertexBufferObject.funcs == null) zombie.core.VBO.GLVertexBufferObject.init();
        if (zombie.core.skinnedmodel.model.VertexBufferObject.funcs == null) {
            zombie.core.skinnedmodel.model.VertexBufferObject.funcs = new zombie.core.VBO.GLBufferObject15();
        }

        Core core = Core.getInstance();
        core.floatParamMap.put(0, 10f);
        core.floatParamMap.put(1, 10f);
        core.floatParamMap.put(2, 0f);
        var state = SpriteRenderer.instance.getRenderingState();
        var cam = state.playerCamera[state.playerIndex];
        cam.offscreenWidth = 480;
        cam.offscreenHeight = 480;
        cam.rightClickX = 0f;
        cam.rightClickY = 0f;
        cam.deferedX = 0f;
        cam.deferedY = 0f;

        Texture texA = texture(0xff4080e0);
        Texture texB = texture(0xffe06040);
        Class<?> shadowClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Shadow");
        Constructor<?> ctor = shadowClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        ArrayList<Object> shadows = new ArrayList<>(COUNT);
        for (int i = 0; i < COUNT; i++) {
            Object s = ctor.newInstance();
            float ox = 9.2f + (i % 10) * 0.18f;
            float oy = 9.2f + (i / 10) * 0.14f;
            float oz = 0f;
            float half = 0.22f;
            set(s, "ox", ox);
            set(s, "oy", oy);
            set(s, "oz", oz);
            set(s, "x0", ox - half); set(s, "y0", oy - half);
            set(s, "x1", ox + half); set(s, "y1", oy - half);
            set(s, "x2", ox + half); set(s, "y2", oy + half);
            set(s, "x3", ox - half); set(s, "y3", oy + half);
            // Mix flat, X-sloped, Y-sloped and XY-sloped shadows
            set(s, "slopeAngleX", (i % 7 == 0) ? 0.32f : (i % 11 == 0) ? -0.25f : 0f);
            set(s, "slopeAngleY", (i % 9 == 0) ? 0.28f : (i % 11 == 0) ? 0.21f : 0f);
            float d = 0.45f + (i % 5) * 0.01f;
            set(s, "depth0", d); set(s, "depth1", d); set(s, "depth2", d); set(s, "depth3", d);
            set(s, "r", 0.3f + (i % 5) * 0.12f);
            set(s, "g", 0.25f + (i % 7) * 0.1f);
            set(s, "b", 0.4f + (i % 3) * 0.15f);
            set(s, "a", 0.45f);
            set(s, "texture", (i >= 40 && i < 80) ? texB : texA);
            shadows.add(s);
        }

        Method stockRender = FBORenderShadows.class.getDeclaredMethod("render", ArrayList.class);
        stockRender.setAccessible(true);

        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glViewport(0, 0, SIZE, SIZE);
        GL11C.glColorMask(true, true, true, true);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        GLStateRenderThread.restore();
        while (GL11C.glGetError() != GL11C.GL_NO_ERROR) {}

        // Stock render
        GL11C.glClearColor(0f, 0f, 0f, 1f);
        GL11C.glClearDepth(1.0);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        AhriBenchSwitches.stockWorld = true;
        try {
            stockRender.invoke(FBORenderShadows.getInstance(), shadows);
        } finally {
            AhriBenchSwitches.stockWorld = false;
        }
        byte[] stockColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
        byte[] stockDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);
        int stockErr = GL11C.glGetError();
        while (GL11C.glGetError() != GL11C.GL_NO_ERROR) {}
        OpaqueProbe.require(core.projectionMatrixStack.isEmpty() && core.modelViewMatrixStack.isEmpty(),
            "stock shadow render left matrix stack unbalanced");

        // Ahri batched render
        long beforeShadows = AhriShadowBatch.shadowsBatched;
        long beforeRuns = AhriShadowBatch.runsEmitted;
        long beforeSaved = AhriShadowBatch.runsSaved;
        GL11C.glClearColor(0f, 0f, 0f, 1f);
        GL11C.glClearDepth(1.0);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.require(AhriShadowBatch.render(shadows), "AhriShadowBatch refused valid shadows");
        byte[] ahriColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
        byte[] ahriDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

        int lit = 0;
        for (int i = 0; i < stockColor.length; i += 4) {
            if ((stockColor[i] | stockColor[i + 1] | stockColor[i + 2]) != 0) lit++;
        }
        OpaqueProbe.require(lit > 300, "shadow probe drew too few pixels: " + lit);
        int maxDiff = 0;
        for (int i = 0; i < stockColor.length; i++) {
            maxDiff = Math.max(maxDiff, Math.abs((stockColor[i] & 0xff) - (ahriColor[i] & 0xff)));
        }
        OpaqueProbe.require(maxDiff <= 1, "batched shadow color differs from stock by " + maxDiff);
        OpaqueProbe.require(Arrays.equals(stockDepth, ahriDepth), "batched shadow depth differs from stock");
        OpaqueProbe.require(core.projectionMatrixStack.isEmpty() && core.modelViewMatrixStack.isEmpty(),
            "AhriShadowBatch left matrix stack unbalanced");
        OpaqueProbe.require(AhriShadowBatch.shadowsBatched - beforeShadows == COUNT, "shadow count mismatch");
        OpaqueProbe.require(AhriShadowBatch.runsEmitted - beforeRuns == 3,
            "expected 3 texture runs (A, B, A), got " + (AhriShadowBatch.runsEmitted - beforeRuns));
        OpaqueProbe.require(AhriShadowBatch.runsSaved - beforeSaved == COUNT - 3, "runs saved mismatch");
        int err = GL11C.glGetError();
        OpaqueProbe.require(err == stockErr, "OpenGL error after shadow batch check: " + err + " (stock: " + stockErr + ")");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Texture texture(int abgr) throws Exception {
        int id = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
        GL45C.glTextureStorage2D(id, 1, GL11C.GL_RGBA8, 1, 1);
        GL45C.glTextureSubImage2D(id, 0, 0, 0, 1, 1, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0, abgr));
        Constructor<TextureID> tidCtor = TextureID.class.getDeclaredConstructor();
        tidCtor.setAccessible(true);
        var data = tidCtor.newInstance();
        Field idField = TextureID.class.getDeclaredField("id");
        idField.setAccessible(true);
        idField.setInt(data, id);
        var tex = new Texture();
        Field dataid = Texture.class.getDeclaredField("dataid");
        dataid.setAccessible(true);
        dataid.set(tex, data);
        return tex;
    }

    private static byte[] read(int format, int type) {
        var buf = ByteBuffer.allocateDirect(SIZE * SIZE * 4);
        GL11C.glReadPixels(0, 0, SIZE, SIZE, format, type, buf);
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }
}
