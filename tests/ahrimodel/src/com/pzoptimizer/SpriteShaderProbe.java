package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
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
import zombie.core.SpriteRenderer;
import zombie.core.Styles.TransparentStyle;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/**
 * Offline OpenGL parity probe for AhriSpriteShader (Stage 3.4) and AhriGlState (unified tracker):
 * 1. Verifies RingBuffer.render() patching standalone and stacked with SpriteOpenGLBackend + AhriHeldBatch + AhriWorldStats,
 *    plus pin rejection on modified bytecode.
 * 2. Verifies AhriGlState tracks redundant calls and resets cleanly on invalidate().
 * 3. Renders 10 consecutive DefaultShader sprite runs spanning 6 textures + untextured quads + distinct Z/chunkDepth values
 *    via stock default.vert/default.frag vs AhriSpriteShader.tryMerge() and compares color, depth, draw count, and GL state.
 */
final class SpriteShaderProbe {
    private static final int SIZE = 64;
    private static final int RUNS = 10;

    private SpriteShaderProbe() {}

    static void check(String install) throws Exception {
        hooks(install);
        stateTracker();
        pixels();
        System.out.println("PASS: owned 8-texture world sprite shader merges DefaultShader runs with per-vertex depth (pixel/depth/state match against stock) and AhriGlState deduplicates redundant GL calls");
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

    private static void pixels() throws Exception {
        // Compile stock default.vert + default.frag into a real GL program for reference rendering
        int stockProg = linkStockDefault();
        int uDiffuse = GL20C.glGetUniformLocation(stockProg, "DIFFUSE");
        int uUseTex = GL20C.glGetUniformLocation(stockProg, "useTexture");
        int uMvp = GL20C.glGetUniformLocation(stockProg, "ModelViewProjection");
        int uChunkDepth = GL20C.glGetUniformLocation(stockProg, "chunkDepth");
        int uZDepth = GL20C.glGetUniformLocation(stockProg, "zDepth");

        Texture[] texs = new Texture[] {
            texture(0xff3060e0),
            texture(0xffe05030),
            texture(0xff30d050),
            texture(0xffd0c020),
            texture(0xffc040d0),
            texture(0xff30d0d0),
        };

        // Build a synthetic SpriteRenderer$RingBuffer populated with 10 runs (6 textures + untextured + varied Z/chunkDepth)
        Constructor<SpriteRenderer.RingBuffer> rbCtor = SpriteRenderer.RingBuffer.class.getDeclaredConstructor();
        rbCtor.setAccessible(true);
        SpriteRenderer.RingBuffer ring = rbCtor.newInstance();
        Class<?> runClass = Class.forName("zombie.core.SpriteRenderer$RingBuffer$StateRun");
        Constructor<?> runCtor = runClass.getDeclaredConstructor(SpriteRenderer.RingBuffer.class);
        runCtor.setAccessible(true);
        Object[] runs = (Object[]) java.lang.reflect.Array.newInstance(runClass, RUNS);

        ByteBuffer vertBytes = ByteBuffer.allocateDirect(RUNS * 4 * 36).order(ByteOrder.nativeOrder());
        ShortBuffer indices = ByteBuffer.allocateDirect(RUNS * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        FloatBuffer stockPosBuf = ByteBuffer.allocateDirect(RUNS * 4 * 36).order(ByteOrder.nativeOrder()).asFloatBuffer();

        float[] zVals = new float[RUNS];
        float[] cdVals = new float[RUNS];
        Texture[] runTex = new Texture[RUNS];

        int vCursor = 0;
        int iCursor = 0;
        for (int r = 0; r < RUNS; r++) {
            Object run = runCtor.newInstance(ring);
            float x = 4f + (r % 5) * 11f;
            float y = 6f + (r / 5) * 24f;
            float w = 14f;
            float h = 18f;
            int rgba = 0xc0000000 | ((60 + r * 18) << 16) | ((220 - r * 14) << 8) | (100 + (r % 4) * 35);
            float z = 0.05f + (r % 4) * 0.12f;
            float cd = -0.30f + (r % 3) * 0.15f;
            Texture tex = (r == 4 || r == 8) ? null : texs[r % texs.length];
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

            set(run, "style", TransparentStyle.instance);
            set(run, "texture0", tex);
            set(run, "texture1", null);
            set(run, "texture2", null);
            set(run, "useAttribArray", (byte) 0);
            set(run, "start", vCursor);
            set(run, "length", 4);
            set(run, "startIndex", iCursor);
            set(run, "endIndex", iCursor + 6);
            set(run, "z", z);
            set(run, "chunkDepth", cd);
            runs[r] = run;
            vCursor += 4;
            iCursor += 6;
        }
        vertBytes.flip();
        stockPosBuf.put(vertBytes.asFloatBuffer());
        stockPosBuf.flip();

        set(ring, "sequence", 0);
        set(ring, "numRuns", RUNS);
        set(ring, "stateRun", runs);
        set(ring, "verticesBytes", new ByteBuffer[] {vertBytes});
        set(ring, "indices", new ShortBuffer[] {indices});
        set(ring, "lastRenderedStyle", null);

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
                if (runTex[r] != null) {
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, runTex[r].getID());
                    GL20C.glUniform1i(uUseTex, 1);
                } else {
                    GL20C.glUniform1i(uUseTex, 0);
                }
                GL11C.glDrawElements(GL11C.GL_TRIANGLES, 6, GL11C.GL_UNSIGNED_SHORT, (long) r * 6 * 2L);
            }
            GL30C.glBindVertexArray(0);
            byte[] stockColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            byte[] stockDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

            // 2. AhriSpriteShader merged draw (all 10 runs in 1 draw call)
            GL11C.glClearColor(0.05f, 0.05f, 0.08f, 1f);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            set(ring, "lastRenderedStyle", null);
            DefaultShader.isActive = true;
            GL20C.glUseProgram(stockProg);
            int sampler = GL33C.glGenSamplers();
            int previousTexture = runTex[0].getID();
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + 4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, previousTexture);
            GL33C.glBindSampler(4, sampler);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            long beforeMerged = AhriSpriteShader.runsMerged;
            long beforeSaved = AhriSpriteShader.drawCallsSaved;
            int last;
            try {
                last = AhriSpriteShader.tryMerge(ring, 0);
            } finally {
                DefaultShader.isActive = false;
            }
            OpaqueProbe.require(last == RUNS - 1, "expected all " + RUNS + " runs merged, got last=" + last);
            OpaqueProbe.require(AhriSpriteShader.runsMerged - beforeMerged == RUNS, "runsMerged mismatch");
            OpaqueProbe.require(AhriSpriteShader.drawCallsSaved - beforeSaved == RUNS - 1, "drawCallsSaved mismatch");
            OpaqueProbe.require(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == stockProg, "previous GL program not restored");
            OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == 0, "VAO binding not restored to 0");
            OpaqueProbe.require(GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE) == GL13C.GL_TEXTURE0, "active texture unit not restored");
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + 4);
            OpaqueProbe.require(GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D) == previousTexture, "mod texture binding lost");
            OpaqueProbe.require(GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING) == sampler, "mod sampler binding lost");
            GL33C.glBindSampler(4, 0);
            GL33C.glDeleteSamplers(sampler);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            OpaqueProbe.require(ring.restoreVbos && ring.restoreBoundTextures, "RingBuffer restore flags not set");
            OpaqueProbe.require(GL11C.glGetError() == GL11C.GL_NO_ERROR, "GL error after AhriSpriteShader draw");

            byte[] ahriColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            byte[] ahriDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

            int lit = 0;
            for (int i = 0; i < stockColor.length; i += 4) {
                if ((stockColor[i] & 0xff) > 20 || (stockColor[i + 1] & 0xff) > 20) lit++;
            }
            OpaqueProbe.require(lit > 600, "sprite shader probe drew too few pixels: " + lit);
            OpaqueProbe.require(Arrays.equals(stockColor, ahriColor), "merged world sprite color differs from stock");
            OpaqueProbe.require(Arrays.equals(stockDepth, ahriDepth), "merged world sprite depth differs from stock");

            String vert = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.vert"));
            String frag = java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/default.frag"));
            int modifiedProgram = linkDefault(vert, frag.replace("gl_FragColor = c;", "gl_FragColor = vec4(c.bgr, c.a);"));
            try {
                GL20C.glUseProgram(modifiedProgram);
                DefaultShader.isActive = true;
                OpaqueProbe.require(AhriSpriteShader.tryMerge(ring, 0) == -1, "external default shader override was merged");
            } finally {
                DefaultShader.isActive = false;
                GL20C.glUseProgram(0);
                GL20C.glDeleteProgram(modifiedProgram);
            }
            var vaosField = AhriSpriteShader.class.getDeclaredField("vaos");
            var vbosField = AhriSpriteShader.class.getDeclaredField("vbos");
            var ibosField = AhriSpriteShader.class.getDeclaredField("ibos");
            var programField = AhriSpriteShader.class.getDeclaredField("program");
            vaosField.setAccessible(true);
            vbosField.setAccessible(true);
            ibosField.setAccessible(true);
            programField.setAccessible(true);
            int[] ownedVaos = ((int[]) vaosField.get(null)).clone();
            int[] ownedVbos = ((int[]) vbosField.get(null)).clone();
            int[] ownedIbos = ((int[]) ibosField.get(null)).clone();
            int ownedProgram = programField.getInt(null);
            AhriSpriteShader.releaseWindow(org.lwjgl.glfw.GLFW.glfwGetCurrentContext());
            for (int i = 0; i < ownedVaos.length; i++) {
                OpaqueProbe.require(!GL30C.glIsVertexArray(ownedVaos[i]) && !GL15C.glIsBuffer(ownedVbos[i])
                    && !GL15C.glIsBuffer(ownedIbos[i]), "world sprite ring did not release GPU objects");
            }
            OpaqueProbe.require(!GL20C.glIsProgram(ownedProgram), "world sprite program leaked");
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
