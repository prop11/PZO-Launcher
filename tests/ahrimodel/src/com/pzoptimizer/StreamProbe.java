package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryUtil;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;

/**
 * Not a check: times a horde's worth of character draws (run.py --stream). The meshes are tiny on screen, so the time is
 * the driver's and not the fill rate. "stock" issues the calls the game makes per mesh; the rest go through Ahri.
 */
final class StreamProbe {
    private static final int SLOTS = 250, SKINNED = 3, MESHES = 12, BONES = 38, TRIANGLES = 900, IN_FLIGHT = 3;
    private static final int WARM = 150, FRAMES = 500, ROUNDS = 3;

    private static AhriOpaqueMeshRenderer renderer;
    private static Extension extension;
    private static AhriPzoeModelProgram skinned, still;
    private static int indices;
    private static final int[] skinnedMesh = new int[MESHES], staticMesh = new int[MESHES];
    private static final OpaqueProbe.Image[] textures = new OpaqueProbe.Image[MESHES];
    private static final ArrayList<ModelSlotRenderData> slots = new ArrayList<>();
    private static final ArrayList<AhriOpaqueMeshRenderer.Draw[]> draws = new ArrayList<>();
    private static final float[] lights = new float[30];
    private static final Matrix4f camera = new Matrix4f();

    interface Frame { void run(); }

    static void run(AhriOpaqueMeshRenderer r, Extension e) throws Exception {
        renderer = r;
        extension = e;
        int a = PzoeSkinProbe.link("basicEffect.vert", true, new ArrayList<>());
        int b = PzoeSkinProbe.link("basicEffect_static.vert", false, new ArrayList<>());
        skinned = new AhriPzoeModelProgram(a, e);
        still = new AhriPzoeModelProgram(b, e);
        scene();
        int color = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D), depth = GL45C.glCreateRenderbuffers();
        GL45C.glTextureStorage2D(color, 1, GL11C.GL_RGBA8, 1024, 1024);
        GL45C.glNamedRenderbufferStorage(depth, GL30C.GL_DEPTH24_STENCIL8, 1024, 1024);
        int target = GL45C.glCreateFramebuffers();
        GL45C.glNamedFramebufferTexture(target, GL30C.GL_COLOR_ATTACHMENT0, color, 0);
        GL45C.glNamedFramebufferRenderbuffer(target, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, GL30C.GL_RENDERBUFFER, depth);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, target);
        GL11C.glViewport(0, 0, 1024, 1024);

        String[] names = {"stock calls", "Ahri", "Ahri, no client push", "Ahri, no slot push/pop", "Ahri, one batch", "one batch, by program"};
        Frame[] frames = {StreamProbe::stockFrame, StreamProbe::ahriFrame, StreamProbe::noClientFrame, StreamProbe::noPushFrame, StreamProbe::oneBatchFrame,
            StreamProbe::sortedFrame};
        double[][][] results = new double[frames.length][ROUNDS][];
        for (int round = 0; round < ROUNDS; round++) {
            for (int i = 0; i < frames.length; i++) results[i][round] = time(frames[i]);
        }
        System.out.printf(Locale.ROOT, "%n%d slots, %d skinned + 1 static mesh each, %s%n", SLOTS, SKINNED, GL11C.glGetString(GL11C.GL_RENDERER));
        System.out.println(ZombieFramePalette.report());
        for (int i = 0; i < frames.length; i++) {
            for (double[] v : results[i]) {
                System.out.printf(Locale.ROOT, "  %-22s calls %.3f ms   GPU %.3f ms   frame %.3f ms%n", names[i], v[0], v[1], v[2]);
            }
        }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glViewport(0, 0, 64, 64);
        skinned.close();
        still.close();
        int error = GL11C.glGetError();
        System.out.println("GL error " + Integer.toHexString(error));
    }

    private static double[] time(Frame frame) {
        long[] fences = new long[IN_FLIGHT];
        int[] queries = new int[IN_FLIGHT * 2];
        GL15C.glGenQueries(queries);
        double[] cpu = new double[FRAMES], gpu = new double[FRAMES];
        long started = 0;
        for (int f = 0; f < WARM + FRAMES; f++) {
            int s = f % IN_FLIGHT;
            if (fences[s] != 0) {
                GL32C.glClientWaitSync(fences[s], GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000_000L);
                GL32C.glDeleteSync(fences[s]);
                long ns = GL33C.glGetQueryObjectui64(queries[s * 2 + 1], GL15C.GL_QUERY_RESULT)
                    - GL33C.glGetQueryObjectui64(queries[s * 2], GL15C.GL_QUERY_RESULT);
                int at = f - IN_FLIGHT - WARM;
                if (at >= 0) gpu[at] = ns / 1e6;
            }
            if (f == WARM) started = System.nanoTime();
            GL33C.glQueryCounter(queries[s * 2], GL33C.GL_TIMESTAMP);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            long t = System.nanoTime();
            ZombieFramePalette.begin();
            frame.run();
            ZombieFramePalette.finish();
            if (f >= WARM) cpu[f - WARM] = (System.nanoTime() - t) / 1e6;
            GL33C.glQueryCounter(queries[s * 2 + 1], GL33C.GL_TIMESTAMP);
            fences[s] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            GL11C.glFlush();
        }
        GL11C.glFinish();
        double wall = (System.nanoTime() - started) / 1e6 / FRAMES;
        for (long fence : fences) GL32C.glDeleteSync(fence);
        GL15C.glDeleteQueries(queries);
        Arrays.sort(cpu);
        double[] g = Arrays.copyOf(gpu, FRAMES - IN_FLIGHT);
        Arrays.sort(g);
        return new double[] {cpu[FRAMES / 2], g[g.length / 2], wall};
    }

    private static void ahriFrame() {
        for (int i = 0; i < SLOTS; i++) {
            AhriOpaqueMeshRenderer.Draw[] d = draws.get(i);
            GL11.glPushClientAttrib(-1);
            GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
            renderer.draw(List.of(d[0], d[1], d[2]), camera, lights, 2, 1f, skinned);
            renderer.draw(List.of(d[3]), camera, lights, 2, 1f, still);
            renderer.close();
            state();
            GL11.glPopAttrib();
            GL11.glPopClientAttrib();
        }
    }

    private static void noClientFrame() {
        for (int i = 0; i < SLOTS; i++) {
            AhriOpaqueMeshRenderer.Draw[] d = draws.get(i);
            GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
            renderer.draw(List.of(d[0], d[1], d[2]), camera, lights, 2, 1f, skinned);
            renderer.draw(List.of(d[3]), camera, lights, 2, 1f, still);
            renderer.close();
            state();
            GL11.glPopAttrib();
        }
    }

    // The next three are ceilings, not things the pass does: what is left if a batch could span characters
    private static void noPushFrame() {
        for (int i = 0; i < SLOTS; i++) {
            AhriOpaqueMeshRenderer.Draw[] d = draws.get(i);
            renderer.draw(List.of(d[0], d[1], d[2]), camera, lights, 2, 1f, skinned);
            renderer.draw(List.of(d[3]), camera, lights, 2, 1f, still);
            renderer.close();
            state();
        }
    }

    private static void oneBatchFrame() {
        for (int i = 0; i < SLOTS; i++) {
            AhriOpaqueMeshRenderer.Draw[] d = draws.get(i);
            renderer.draw(List.of(d[0], d[1], d[2]), camera, lights, 2, 1f, skinned);
            renderer.draw(List.of(d[3]), camera, lights, 2, 1f, still);
        }
        renderer.close();
        state();
    }

    private static void sortedFrame() {
        for (int i = 0; i < SLOTS; i++) {
            AhriOpaqueMeshRenderer.Draw[] d = draws.get(i);
            renderer.draw(List.of(d[0], d[1], d[2]), camera, lights, 2, 1f, skinned);
        }
        for (int i = 0; i < SLOTS; i++) renderer.draw(List.of(draws.get(i)[3]), camera, lights, 2, 1f, still);
        renderer.close();
        state();
    }

    // What GLStateRenderThread.restore() sends after each stock mesh and after each Ahri batch
    private static void state() {
        GL11.glAlphaFunc(GL11.GL_GREATER, 0f);
        GL11.glEnable(GL11.GL_ALPHA_TEST);
        GL11.glEnable(GL11.GL_BLEND);
        GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColorMask(true, true, true, true);
        GL11.glDepthFunc(GL11.GL_LEQUAL);
        GL11.glDepthMask(true);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 255);
        GL11.glStencilMask(255);
        GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
        GL11.glDisable(GL11.GL_STENCIL_TEST);
    }

    // Model.DrawChar's own calls for each mesh, with the same programs and material uploads
    private static void stockFrame() {
        FloatBuffer matrix = matrixScratch;
        for (int i = 0; i < SLOTS; i++) {
            GL11.glPushClientAttrib(-1);
            GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
            for (AhriOpaqueMeshRenderer.Draw d : draws.get(i)) {
                GL11.glEnable(GL11.GL_CULL_FACE);
                GL11.glCullFace(GL11.GL_FRONT);
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                GL11.glEnable(GL11.GL_ALPHA_TEST);
                GL11.glDepthFunc(GL11.GL_LESS);
                GL11.glAlphaFunc(GL11.GL_GREATER, .01f);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                var program = d.skin == null ? still : skinned;
                program.begin(camera, matrix, lights, 2, 1f);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                d.texture.bind();
                program.material(d, matrix);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, d.vertices);
                attribute(0, 3, d, d.position);
                attribute(1, 3, d, d.normal);
                if (d.skin == null) {
                    attribute(2, 2, d, d.texCoord);
                } else {
                    attribute(2, 4, d, d.skin.weights);
                    attribute(3, 4, d, d.skin.bones);
                    attribute(4, 2, d, d.texCoord);
                }
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, d.indices);
                GL11.glDrawElements(GL11.GL_TRIANGLES, d.count, GL11.GL_UNSIGNED_INT, 0L);
                if (d.skin != null) {
                    GL20.glDisableVertexAttribArray(2);
                    GL20.glDisableVertexAttribArray(3);
                }
                ZombieFramePalette.endAhri();
                GL20.glUseProgram(0);
                state();
            }
            GL11.glPopAttrib();
            GL11.glPopClientAttrib();
        }
    }

    private static void attribute(int at, int size, AhriOpaqueMeshRenderer.Draw d, int offset) {
        GL20.glVertexAttribPointer(at, size, GL11.GL_FLOAT, false, d.stride, offset);
        GL20.glEnableVertexAttribArray(at);
    }

    private static final FloatBuffer matrixScratch = MemoryUtil.memAllocFloat(16);

    private static void scene() throws Exception {
        var random = new java.util.Random(7);
        int corners = TRIANGLES * 3;
        int[] order = new int[corners];
        for (int i = 0; i < corners; i++) order[i] = i;
        indices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(indices, order, GL15C.GL_STATIC_DRAW);
        for (int m = 0; m < MESHES; m++) {
            float[] v = new float[corners * 16], s = new float[corners * 8];
            for (int i = 0; i < corners; i++) {
                float x = (random.nextFloat() - .5f) * .02f, y = (random.nextFloat() - .5f) * .05f, z = random.nextFloat() * .01f;
                float u = random.nextFloat(), w = random.nextFloat();
                int bone = random.nextInt(BONES);
                float[] one = {x, y, z, 0, 0, 1, u, w, .5f, .5f, 0, 0, bone, (bone + 1) % BONES, 0, 0};
                System.arraycopy(one, 0, v, i * 16, 16);
                System.arraycopy(one, 0, s, i * 8, 8);
            }
            skinnedMesh[m] = GL45C.glCreateBuffers();
            GL45C.glNamedBufferData(skinnedMesh[m], v, GL15C.GL_STATIC_DRAW);
            staticMesh[m] = GL45C.glCreateBuffers();
            GL45C.glNamedBufferData(staticMesh[m], s, GL15C.GL_STATIC_DRAW);
            int id = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
            GL45C.glTextureStorage2D(id, 1, GL11C.GL_RGBA8, 64, 64);
            var pixels = ByteBuffer.allocateDirect(64 * 64 * 4);
            for (int i = 0; i < 64 * 64; i++) pixels.put((byte) random.nextInt()).put((byte) 90).put((byte) 90).put((byte) 255);
            GL45C.glTextureSubImage2D(id, 0, 0, 0, 64, 64, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels.flip());
            textures[m] = new OpaqueProbe.Image(id);
        }
        lights[1] = 1f;
        lights[3] = .3f;
        lights[7] = 1f;
        lights[10] = .2f;
        for (int i = 0; i < SLOTS; i++) {
            var slot = ZombieProbe.zombieSlot();
            slots.add(slot);
            float x = random.nextFloat() * 1.8f - .9f, y = random.nextFloat() * 1.8f - .9f;
            FloatBuffer palette = MemoryUtil.memAllocFloat(BONES * 16);
            for (int b = 0; b < BONES; b++) new Matrix4f().translation(x, y, 0).rotateZ(b * .01f).transpose().get(b * 16, palette);
            var d = new AhriOpaqueMeshRenderer.Draw[SKINNED + 1];
            Object skeleton = new Object();
            for (int k = 0; k <= SKINNED; k++) {
                ModelInstanceRenderData item = ZombieProbe.zombieItem(slot);
                item.model.tag = skeleton;
                item.properties.SetVector4("PZOWetModel", (i % 5) * .2f, 0f, 0f, 0f);
                int m = random.nextInt(MESHES);
                boolean skin = k < SKINNED;
                d[k] = new AhriOpaqueMeshRenderer.Draw().set(skin ? skinnedMesh[m] : staticMesh[m], indices, corners, skin ? 64 : 32,
                    0, 12, 24, textures[random.nextInt(MESHES)], new Matrix4f().translation(x, y, 0).transpose(), 1f, .4f,
                    GL11C.GL_FRONT, 1, 1, .4f, .4f, .4f, 1, 1, 1, item).owner(slot, true);
                if (skin) d[k].skin(d[k].skinStorage().set(32, 48, palette));
            }
            draws.add(d);
        }
    }
}
