package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.jar.JarFile;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL45C;
import zombie.core.Core;
import zombie.core.DefaultShader;
import zombie.core.ShaderHelper;
import zombie.core.Styles.TransparentStyle;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/** Offline parity probes for sprite submission, program tracking and weather state. */
final class SpriteShaderProbe {
    private static final int SIZE = 64;
    private static final int RUNS = 10;

    private SpriteShaderProbe() {}

    static void check(String install) throws Exception {
        hooks(install);
        stateTracker();
        staleShaderBinding();
        weatherState();
        pixels();
    }

    private static void hooks(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install);
             var in = jar.getInputStream(jar.getJarEntry(AhriSpriteShaderPatch.RING + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = SpriteShaderProbe.class.getClassLoader();
        byte[] standalone = AhriSpriteShaderPatch.transform(stock, null, loader);
        OpaqueProbe.require(standalone != null, "AhriSpriteShaderPatch refused supported RingBuffer");
        WorldStatsProbe.verifies(AhriSpriteShaderPatch.RING, standalone);

        // Stack on top of SpriteOpenGLBackend + AhriHeldBatch + AhriWorldStats
        byte[] backend = SpriteOpenGLBackendPatch.transform(stock, loader);
        byte[] held = AhriHeldBatchPatch.transform(stock, backend, loader);
        byte[] counted = AhriWorldStatsPatch.transform(stock, held, loader);
        byte[] stacked = AhriSpriteShaderPatch.transform(stock, counted, loader);
        OpaqueProbe.require(stacked != null, "AhriSpriteShaderPatch refused stacked RingBuffer");
        WorldStatsProbe.verifies(AhriSpriteShaderPatch.RING, stacked);

        // Pin rejection on modified render()
        var mod = new ClassNode();
        new ClassReader(stock).accept(mod, 0);
        AsmSupport.findMethod(mod, "render", "()V").instructions.insert(new InsnNode(Opcodes.NOP));
        var w = new ClassWriter(0);
        mod.accept(w);
        OpaqueProbe.require(AhriSpriteShaderPatch.transform(w.toByteArray(), null, loader) == null,
            "modified RingBuffer accepted by AhriSpriteShaderPatch");

        if (Boolean.getBoolean("pzo.ahriSpriteBuildRanges")) {
            var modifiedBuilder = new ClassNode();
            new ClassReader(stock).accept(modifiedBuilder, 0);
            modifiedBuilder.methods.stream().filter(method -> method.name.equals("prepareCurrentRun")).findFirst()
                .orElseThrow().instructions.insert(new InsnNode(Opcodes.NOP));
            var writer = new ClassWriter(0);
            modifiedBuilder.accept(writer);
            byte[] baseline = AhriSpriteShaderPatch.transform(writer.toByteArray(), null, loader);
            OpaqueProbe.require(baseline != null, "unsupported builder disabled the baseline sprite shader");
            var patched = new ClassNode();
            new ClassReader(baseline).accept(patched, 0);
            for (var method : patched.methods) for (var instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call && call.owner.equals("com/pzoptimizer/AhriSpriteShader")) {
                    OpaqueProbe.require(!call.name.equals("recordBuiltRange"), "modified sprite builder accepted");
                }
            }
        }
    }

    private static void stateTracker() {
        AhriGlState.invalidate();
        long beforeIssued = AhriGlState.glCallsIssued;
        long beforeSaved = AhriGlState.glCallsSaved;

        AhriGlState.depthTest(true);
        AhriGlState.depthTest(true);
        AhriGlState.depthMask(false);
        AhriGlState.depthMask(false);
        AhriGlState.depthFunc(GL11C.GL_LEQUAL);
        AhriGlState.depthFunc(GL11C.GL_LEQUAL);
        AhriGlState.activeTexture(0);
        AhriGlState.activeTexture(0);
        OpaqueProbe.require(AhriGlState.glCallsIssued - beforeIssued == 4, "expected 4 issued GL calls");
        OpaqueProbe.require(AhriGlState.glCallsSaved - beforeSaved == 4, "expected 4 saved GL calls");

        AhriGlState.invalidate();
        long afterInvIssued = AhriGlState.glCallsIssued;
        AhriGlState.depthTest(true);
        OpaqueProbe.require(AhriGlState.glCallsIssued == afterInvIssued + 1, "invalidate() did not force re-issue");
        AhriGlState.depthMask(true);
        AhriGlState.invalidate();
    }

    private static void staleShaderBinding() throws Exception {
        int first = linkStockDefault(), second = linkStockDefault();
        int before = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        boolean wasDefault = DefaultShader.isActive;
        try {
            ShaderHelper.forgetCurrentlyBound();
            ShaderHelper.glUseProgramObjectARB(first);
            GL20C.glUseProgram(second);
            OpaqueProbe.require(WeatherParticleGovernor.getLiveProgram(GL20C.GL_CURRENT_PROGRAM) == second,
                "weather restored a stale program instead of the live program");
            ShaderHelper.glUseProgramObjectARB(first);
            GL20C.glUseProgram(second);
            ChunkOpenGLBackend.useProgram(first);
            OpaqueProbe.require(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == first,
                "sprite shader bind incorrectly skipped after raw glUseProgram");
        } finally {
            GL20C.glUseProgram(before);
            ShaderHelper.forgetCurrentlyBound();
            DefaultShader.isActive = wasDefault;
            GL20C.glDeleteProgram(first);
            GL20C.glDeleteProgram(second);
        }
        System.out.println("PASS: weather restores the live shader and sprite submission repairs a stale ShaderHelper binding");
    }

    private static void weatherState() throws Exception {
        var drawer = new zombie.iso.weather.fx.WeatherParticleDrawer();
        var texture = texture(0xffb0c8f0);
        drawer.startFrame();
        drawer.addParticle(texture, -0.7f, -0.7f, 0.3f, 0.3f, 0.8f, 0.9f, 1f, 0.6f);
        Field data = drawer.getClass().getDeclaredField("particleBuffer");
        data.setAccessible(true);
        ((ByteBuffer) data.get(drawer)).flip();
        var batchMethod = WeatherTileBatcher.class.getDeclaredMethod("batch", drawer.getClass(), boolean.class);
        batchMethod.setAccessible(true);
        Object batch = batchMethod.invoke(null, drawer, true);
        Class<?> tileClass = Class.forName("com.pzoptimizer.WeatherTileBatcher$Tile");
        var makeTile = tileClass.getDeclaredConstructor();
        makeTile.setAccessible(true);
        Object tile = makeTile.newInstance();
        Field positions = tileClass.getDeclaredField("positions"), counts = tileClass.getDeclaredField("counts");
        positions.setAccessible(true);
        counts.setAccessible(true);
        ((int[][]) positions.get(tile))[0] = new int[] {0};
        ((int[]) counts.get(tile))[0] = 1;
        set(tile, "cellXY", new float[] {0f, 0f, 0.8f, 0.8f});
        set(tile, "cellCount", 2);
        Field tiles = batch.getClass().getDeclaredField("tiles");
        tiles.setAccessible(true);
        ((java.util.List<Object>) tiles.get(batch)).add(tile);
        int oldProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int oldVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int oldVbo = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        int oldActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        int shader = linkStockDefault(), vao = GL30C.glGenVertexArrays(), vbo = GL15C.glGenBuffers(), ibo = GL15C.glGenBuffers();
        int[] savedTextures = new int[8], savedSamplers = new int[8], samplers = new int[8];
        var core = Core.getInstance();
        core.modelViewMatrixStack.push(core.modelViewMatrixStack.alloc().identity());
        core.projectionMatrixStack.push(core.projectionMatrixStack.alloc().identity());
        try {
            for (int unit = 0; unit < 8; unit++) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                savedTextures[unit] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
                savedSamplers[unit] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
                samplers[unit] = GL33C.glGenSamplers();
                GL33C.glBindSampler(unit, samplers[unit]);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture.getID());
            }
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL30C.glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibo);
            GL20C.glUseProgram(shader);
            long drawn = WeatherTileBatcher.tileDraws.get();
            WeatherTileBatcher.drawTiles(drawer);
            OpaqueProbe.require(WeatherTileBatcher.tileDraws.get() == drawn + 2, "weather tile did not use its indexed GPU draw");
            OpaqueProbe.require(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == shader, "weather program leaked");
            OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == vao, "weather VAO leaked");
            OpaqueProbe.require(GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING) == vbo, "weather VBO leaked");
            OpaqueProbe.require(GL11C.glGetInteger(GL15C.GL_ELEMENT_ARRAY_BUFFER_BINDING) == ibo, "weather IBO leaked");
            OpaqueProbe.require(GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE) == GL13C.GL_TEXTURE3, "weather active texture leaked");
            for (int unit = 0; unit < 8; unit++) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                OpaqueProbe.require(GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D) == texture.getID(), "weather texture leaked on unit " + unit);
                OpaqueProbe.require(GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING) == samplers[unit], "weather sampler leaked on unit " + unit);
            }
        } finally {
            for (int unit = 0; unit < 8; unit++) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                GL33C.glBindSampler(unit, savedSamplers[unit]);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, savedTextures[unit]);
                if (samplers[unit] != 0) GL33C.glDeleteSamplers(samplers[unit]);
            }
            GL13C.glActiveTexture(oldActive);
            GL30C.glBindVertexArray(oldVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, oldVbo);
            GL20C.glUseProgram(oldProgram);
            ShaderHelper.forgetCurrentlyBound();
            Texture.lastTextureID = -1;
            GL30C.glDeleteVertexArrays(vao);
            GL15C.glDeleteBuffers(vbo);
            GL15C.glDeleteBuffers(ibo);
            GL20C.glDeleteProgram(shader);
            core.projectionMatrixStack.pop();
            core.modelViewMatrixStack.pop();
        }
        System.out.println("PASS: weather tiles submit indexed draws and restore program, VBO, VAO, IBO, texture units and samplers");
    }

    private static void pixels() throws Exception {
        // Compile stock default.vert + default.frag into a real GL program for reference rendering
        int stockProg = linkStockDefault();
        int uDiffuse = GL20C.glGetUniformLocation(stockProg, "DIFFUSE");
        int uUseTex = GL20C.glGetUniformLocation(stockProg, "useTexture");
        int uMvp = GL20C.glGetUniformLocation(stockProg, "ModelViewProjection");
        int uChunkDepth = GL20C.glGetUniformLocation(stockProg, "chunkDepth");
        int uZDepth = GL20C.glGetUniformLocation(stockProg, "zDepth");

        Texture[] texs = new Texture[] {
            pattern(0xff3060e0),
            pattern(0xffe05030),
            pattern(0xff30d050),
            pattern(0xffd0c020),
            pattern(0xffc040d0),
            pattern(0xff30d0d0),
            pattern(0xff713070),
            pattern(0xff3d50b0),
        };

        ByteBuffer vertBytes = ByteBuffer.allocateDirect(RUNS * 4 * 36).order(ByteOrder.nativeOrder());
        ShortBuffer indices = ByteBuffer.allocateDirect(RUNS * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer();

        float[] zVals = new float[RUNS];
        float[] cdVals = new float[RUNS];
        Texture[] runTex = new Texture[RUNS];

        int vCursor = 0;
        int iCursor = 0;
        for (int r = 0; r < RUNS; r++) {
            float x = 4f + (r % 5) * 11f;
            float y = 6f + (r / 5) * 24f;
            float w = 14f;
            float h = 18f;
            int rgba = 0xc0000000 | ((60 + r * 18) << 16) | ((220 - r * 14) << 8) | (100 + (r % 4) * 35);
            float z = 0.05f + (r % 4) * 0.12f;
            float cd = -0.30f + (r % 3) * 0.15f;
            Texture tex = texs[r % texs.length];
            zVals[r] = z;
            cdVals[r] = cd;
            runTex[r] = tex;

            putVert(vertBytes, x,     y,     0f, 0f, rgba);
            putVert(vertBytes, x + w, y,     1f, 0f, rgba);
            putVert(vertBytes, x + w, y + h, 1f, 1f, rgba);
            putVert(vertBytes, x,     y + h, 0f, 1f, rgba);

            indices.put(iCursor,     (short) vCursor);
            indices.put(iCursor + 1, (short) (vCursor + 1));
            indices.put(iCursor + 2, (short) (vCursor + 2));
            indices.put(iCursor + 3, (short) vCursor);
            indices.put(iCursor + 4, (short) (vCursor + 2));
            indices.put(iCursor + 5, (short) (vCursor + 3));

            vCursor += 4;
            iCursor += 6;
        }
        vertBytes.flip();
        // Set up orthographic projection in Core matrix stacks
        Core core = Core.getInstance();
        Matrix4f proj = core.projectionMatrixStack.alloc().setOrtho(0f, SIZE, SIZE, 0f, -1f, 1f);
        Matrix4f mv = core.modelViewMatrixStack.alloc().identity();
        core.projectionMatrixStack.push(proj);
        core.modelViewMatrixStack.push(mv);

        int stockVao = GL30C.glGenVertexArrays();
        int stockVbo = GL15C.glGenBuffers();
        int stockIbo = GL15C.glGenBuffers();
        GL30C.glBindVertexArray(stockVao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, stockVbo);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, vertBytes, GL15C.GL_STATIC_DRAW);
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, stockIbo);
        ByteBuffer idxBytes = ByteBuffer.allocateDirect(RUNS * 6 * 2).order(ByteOrder.nativeOrder());
        for (int k = 0; k < RUNS * 6; k++) idxBytes.putShort(indices.get(k));
        idxBytes.flip();
        GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, idxBytes, GL15C.GL_STATIC_DRAW);
        GL20C.glEnableVertexAttribArray(0);
        GL20C.glVertexAttribPointer(0, 2, GL11C.GL_FLOAT, false, 36, 0L);
        GL20C.glEnableVertexAttribArray(1);
        GL20C.glVertexAttribPointer(1, 2, GL11C.GL_FLOAT, false, 36, 8L);
        GL20C.glEnableVertexAttribArray(2);
        GL20C.glVertexAttribPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, true, 36, 16L);
        GL30C.glBindVertexArray(0);

        FloatBuffer mvpMat = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        new Matrix4f(proj).mul(mv).get(mvpMat);

        try {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GL11C.glViewport(0, 0, SIZE, SIZE);
            GL11C.glColorMask(true, true, true, true);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            while (GL11C.glGetError() != GL11C.GL_NO_ERROR) {}

            // 1. Stock reference draw (10 separate runs through default.vert / default.frag)
            GL11C.glClearColor(0.05f, 0.05f, 0.08f, 1f);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            TransparentStyle.instance.setupState();
            GL20C.glUseProgram(stockProg);
            GL20C.glUniform1i(uDiffuse, 0);
            GL20C.glUniformMatrix4fv(uMvp, false, mvpMat);
            GL30C.glBindVertexArray(stockVao);
            for (int r = 0; r < RUNS; r++) {
                GL20C.glUniform1f(uZDepth, zVals[r]);
                GL20C.glUniform1f(uChunkDepth, cdVals[r]);
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, runTex[r].getID());
                GL20C.glUniform1i(uUseTex, 1);
                GL11C.glDrawElements(GL11C.GL_TRIANGLES, 6, GL11C.GL_UNSIGNED_SHORT, (long) r * 6 * 2L);
            }
            GL30C.glBindVertexArray(0);
            byte[] stockColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            byte[] stockDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

            int lit = 0;
            for (int i = 0; i < stockColor.length; i += 4) {
                if ((stockColor[i] & 0xff) > 20 || (stockColor[i + 1] & 0xff) > 20) lit++;
            }
            OpaqueProbe.require(lit > 600, "sprite shader probe drew too few pixels: " + lit);
            OpaqueProbe.require(AhriSpriteShader.matchesStockProgram(stockProg), "live stock sprite program rejected");

            if (AhriSpriteIndirect.available()) {
                OpaqueProbe.require(AhriSpriteIndirect.prepare(), "indirect sprite program unavailable");
                GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
                GL20C.glUseProgram(stockProg);
                GL30C.glBindVertexArray(stockVao);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, stockVbo);
                int[] boundTextures = new int[AhriSpriteShader.MAX_SLOTS];
                int[] boundSamplers = new int[AhriSpriteShader.MAX_SLOTS];
                for (int unit = 0; unit < boundTextures.length; unit++) {
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                    boundTextures[unit] = texs[(unit + 1) % texs.length].getID();
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, boundTextures[unit]);
                    if (unit > 0) {
                        boundSamplers[unit] = GL33C.glGenSamplers();
                        GL33C.glBindSampler(unit, boundSamplers[unit]);
                    }
                }
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + 4);
                int commandBuffer = GL15C.glGenBuffers();
                GL15C.glBindBuffer(org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER, commandBuffer);
                try {
                    AhriSpriteIndirect.begin();
                    int[] textureIds = new int[AhriSpriteShader.MAX_SLOTS];
                    int count = 0;
                    for (int r = 0; r < RUNS; r++) {
                        int id = runTex[r].getID();
                        int slot = 0;
                        while (slot < count && textureIds[slot] != id) slot++;
                        if (slot == count) textureIds[count++] = id;
                        AhriSpriteIndirect.add(6 * r, 6, zVals[r] + cdVals[r], slot);
                    }
                    AhriSpriteIndirect.draw(mvpMat, textureIds, count, RUNS, stockProg);
                    OpaqueProbe.require(Arrays.equals(stockColor, read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE)), "indirect sprite color differs");
                    OpaqueProbe.require(Arrays.equals(stockDepth, read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT)), "indirect sprite depth differs");
                    OpaqueProbe.require(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == stockProg, "indirect draw leaked the shader");
                    OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == stockVao, "indirect draw leaked the VAO");
                    OpaqueProbe.require(GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING) == stockVbo, "indirect draw leaked the VBO");
                    OpaqueProbe.require(GL11C.glGetInteger(GL15C.GL_ELEMENT_ARRAY_BUFFER_BINDING) == stockIbo, "indirect draw leaked the IBO");
                    OpaqueProbe.require(GL11C.glGetInteger(org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING) == commandBuffer,
                        "indirect draw leaked the command buffer");
                    OpaqueProbe.require(GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE) == GL13C.GL_TEXTURE0 + 4, "indirect draw leaked the active unit");
                    for (int unit = 0; unit < boundTextures.length; unit++) {
                        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                        OpaqueProbe.require(GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D) == boundTextures[unit],
                            "indirect draw leaked a texture on unit " + unit);
                        OpaqueProbe.require(GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING) == boundSamplers[unit],
                            "indirect draw leaked a sampler on unit " + unit);
                    }
                    OpaqueProbe.require(GL11C.glGetError() == GL11C.GL_NO_ERROR, "indirect draw raised a GL error");
                } finally {
                    GL15C.glBindBuffer(org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
                    GL15C.glDeleteBuffers(commandBuffer);
                    for (int unit = 0; unit < boundTextures.length; unit++) {
                        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                        GL33C.glBindSampler(unit, 0);
                        if (boundSamplers[unit] != 0) GL33C.glDeleteSamplers(boundSamplers[unit]);
                        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
                    }
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
                    GL30C.glBindVertexArray(0);
                    AhriSpriteIndirect.releaseWindow(org.lwjgl.glfw.GLFW.glfwGetCurrentContext());
                }
                System.out.println("PASS: indirect sprite draws reuse stock vertices and indices, matching pixels and restoring live bindings");
            }

            String vert = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.vert"));
            String frag = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.frag"));
            int modifiedProgram = linkDefault(vert, frag.replace("gl_FragColor = c;", "gl_FragColor = vec4(c.bgr, c.a);"));
            try {
                GL20C.glUseProgram(modifiedProgram);
                OpaqueProbe.require(!AhriSpriteShader.matchesStockProgram(modifiedProgram), "external default shader override was accepted");
            } finally {
                GL20C.glUseProgram(0);
                GL20C.glDeleteProgram(modifiedProgram);
            }
        } finally {
            core.projectionMatrixStack.pop();
            core.modelViewMatrixStack.pop();
            GL20C.glUseProgram(0);
            GL30C.glDeleteVertexArrays(stockVao);
            GL15C.glDeleteBuffers(stockVbo);
            GL15C.glDeleteBuffers(stockIbo);
            GL20C.glDeleteProgram(stockProg);
        }
    }

    private static void putVert(ByteBuffer buf, float x, float y, float u, float v, int rgba) {
        buf.putFloat(x).putFloat(y).putFloat(u).putFloat(v).putInt(rgba);
        buf.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(0f); // unused tex1UV & tex2UV
    }

    private static int linkStockDefault() throws Exception {
        String vsSrc = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.vert"));
        String fsSrc = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.frag"));
        return linkDefault(vsSrc, fsSrc);
    }

    private static int linkDefault(String vsSrc, String fsSrc) {
        int vs = GL20C.glCreateShader(GL20C.GL_VERTEX_SHADER);
        GL20C.glShaderSource(vs, vsSrc);
        GL20C.glCompileShader(vs);
        int fs = GL20C.glCreateShader(GL20C.GL_FRAGMENT_SHADER);
        GL20C.glShaderSource(fs, fsSrc);
        GL20C.glCompileShader(fs);
        int p = GL20C.glCreateProgram();
        GL20C.glAttachShader(p, vs);
        GL20C.glAttachShader(p, fs);
        GL20C.glLinkProgram(p);
        GL20C.glDeleteShader(vs);
        GL20C.glDeleteShader(fs);
        OpaqueProbe.require(GL20C.glGetProgrami(p, GL20C.GL_LINK_STATUS) != 0, "stock default program link failed");
        return p;
    }

    private static Texture texture(int abgr) throws Exception {
        int id = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
        GL45C.glTextureStorage2D(id, 1, GL11C.GL_RGBA8, 1, 1);
        GL45C.glTextureSubImage2D(id, 0, 0, 0, 1, 1, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0, abgr));
        return wrapTexture(id);
    }

    private static Texture pattern(int abgr) throws Exception {
        int id = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
        GL45C.glTextureStorage2D(id, 2, GL11C.GL_RGBA8, 2, 2);
        ByteBuffer pixels = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
        pixels.putInt(abgr).putInt(abgr & 0x00ffffff).putInt(abgr ^ 0x00182030).putInt(abgr).flip();
        GL45C.glTextureSubImage2D(id, 0, 0, 0, 2, 2, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        GL45C.glGenerateTextureMipmap(id);
        GL45C.glTextureParameteri(id, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL45C.glTextureParameteri(id, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR_MIPMAP_LINEAR);
        return wrapTexture(id);
    }

    private static Texture wrapTexture(int id) throws Exception {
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

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static byte[] read(int format, int type) {
        var buf = ByteBuffer.allocateDirect(SIZE * SIZE * 4);
        GL11C.glReadPixels(0, 0, SIZE, SIZE, format, type, buf);
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }
}
