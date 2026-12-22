package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Arrays;
import org.lwjgl.glfw.GLFW;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import zombie.core.Core;
import zombie.core.DefaultShader;
import zombie.core.SceneShaderStore;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.AdditiveStyle;
import zombie.core.Styles.LightingStyle;
import zombie.core.Styles.Style;
import zombie.core.Styles.TransparentStyle;
import zombie.core.textures.Texture;
import zombie.core.opengl.ShaderProgram;
import zombie.debug.DebugOptions;

/**
 * Ahri Render Stage 3.4: owned multi-texture world sprite shader.
 *
 * Merges consecutive DefaultShader plain sprite runs inside SpriteRenderer$RingBuffer.render()
 * that differ only in texture0 (up to 8 texture units) and/or z / chunkDepth into a single
 * indexed draw call using Ahri's own GLSL 330 program (per-vertex depth + texture slot) and a
 * 4-buffer orphaned VAO/VBO/IBO ring (no persistent mapping, safe for Intel iGPU #94).
 */
public final class AhriSpriteShader {
    static final int MAX_SLOTS = 8;
    private static final int RING_SIZE = 4;
    // Compact vertex: vec2 pos (8) + vec2 uv (8) + rgba ubyte4 (4) + float depth (4) + float slot (4) = 28 bytes
    private static final int STRIDE = 28;
    private static final int STOCK_FLOATS_PER_VERT = 9; // 36 bytes

    private static final String VERT_SRC = """
        #version 330 core
        layout(location = 0) in vec2 vPos;
        layout(location = 1) in vec2 vUV;
        layout(location = 2) in vec4 vCol;
        layout(location = 3) in float vDepth;
        layout(location = 4) in float vTexSlot;
        uniform mat4 ModelViewProjection;
        out vec4 col;
        out vec2 texCoord;
        flat out int texSlot;
        void main() {
            vec4 o = ModelViewProjection * vec4(vPos.x, vPos.y, 0.0, 1.0);
            o.z = vDepth;
            gl_Position = o;
            texCoord = vUV;
            col = vCol;
            texSlot = int(floor(vTexSlot + 0.5));
        }
        """;

    private static final String FRAG_SRC = """
        #version 330 core
        uniform sampler2D uTextures[8];
        in vec4 col;
        in vec2 texCoord;
        flat in int texSlot;
        out vec4 fragColor;
        void main() {
            vec4 c = vec4(1.0);
            if (texSlot == 0) c = texture(uTextures[0], texCoord);
            else if (texSlot == 1) c = texture(uTextures[1], texCoord);
            else if (texSlot == 2) c = texture(uTextures[2], texCoord);
            else if (texSlot == 3) c = texture(uTextures[3], texCoord);
            else if (texSlot == 4) c = texture(uTextures[4], texCoord);
            else if (texSlot == 5) c = texture(uTextures[5], texCoord);
            else if (texSlot == 6) c = texture(uTextures[6], texCoord);
            else if (texSlot == 7) c = texture(uTextures[7], texCoord);
            c *= col;
            if (c.a == 0.0) discard;
            fragColor = c;
        }
        """;

    private static GLCapabilities context;
    private static long contextWindow;
    private static int program;
    private static int mvpLoc = -1;
    private static final int[] vaos = new int[RING_SIZE];
    private static final int[] vbos = new int[RING_SIZE];
    private static final int[] ibos = new int[RING_SIZE];
    private static int ringIndex;

    private static ByteBuffer vertBuf;
    private static ByteBuffer idxBuf;
    private static final FloatBuffer mvpBuf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private static final Matrix4f tmpPrj = new Matrix4f();
    private static final Matrix4f tmpMv = new Matrix4f();
    private static final Texture[] slotTextures = new Texture[MAX_SLOTS];
    private static final int[] slotTexIds = new int[MAX_SLOTS];
    private static final int[] savedTextures = new int[MAX_SLOTS];
    private static final int[] savedSamplers = new int[MAX_SLOTS];
    private static final int[] runSlots = new int[256];

    private static volatile boolean failed;
    private static ShaderProgram observedDefault;
    private static GLCapabilities checkedContext;
    private static int checkedProgram;
    private static boolean checkedStock;
    private static boolean announced;
    static volatile long runsMerged, drawCallsEmitted, drawCallsSaved;

    private AhriSpriteShader() {}

    /**
     * Attempts to merge consecutive eligible DefaultShader sprite runs starting at index.
     * Returns the last merged run index (>= index + 1) when drawn by Ahri, or -1 to run stock.
     */
    public static int tryMerge(SpriteRenderer.RingBuffer ring, int index) {
        if (failed || !Access.READY || AhriBenchSwitches.stockWorld || SpriteOpenGLBackend.skipDraws
                || !DefaultShader.isActive || ViewpointStanddownGovernor.ownViewNow()) {
            return -1;
        }
        if (DebugOptions.instance.checks.boundTextures.getValue()) return -1;
        if (ShaderPatchHost.hasPatch("default.vert") || ShaderPatchHost.hasPatch("default.frag")) return -1;

        int submitted = -1;
        try {
            int prevProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
            if (!matchesStockProgram(prevProgram)) return -1;
            int numRuns = (int) Access.NUM_RUNS.get(ring);
            if (index + 1 >= numRuns) return -1;
            Object[] runs = (Object[]) Access.STATE_RUNS.get(ring);

            Object first = runs[index];
            if (!eligibleRun(first)) return -1;
            Style firstStyle = (Style) Access.RUN_STYLE.get(first);
            int firstStyleId = firstStyle.getStyleID();
            byte firstAttrib = (byte) Access.RUN_ATTRIB.get(first);

            int slotCount = 0;
            int totalVerts = 0;
            int totalIndices = 0;
            int last = index - 1;
            int maxRuns = Math.min(numRuns - index, runSlots.length);

            for (int offset = 0; offset < maxRuns; offset++) {
                Object run = runs[index + offset];
                if (offset > 0) {
                    if (!eligibleRun(run)) break;
                    Style s = (Style) Access.RUN_STYLE.get(run);
                    if (s != firstStyle && s.getStyleID() != firstStyleId) break;
                    if ((byte) Access.RUN_ATTRIB.get(run) != firstAttrib) break;
                }
                int len = (int) Access.RUN_LENGTH.get(run);
                int sIdx = (int) Access.RUN_START_INDEX.get(run);
                int eIdx = (int) Access.RUN_END_INDEX.get(run);
                int idxCount = eIdx - sIdx;
                if (len <= 0 || idxCount <= 0) break;
                if (totalVerts + len > 65535) break;

                Texture t0 = (Texture) Access.RUN_TEX0.get(run);
                int slot = -1;
                if (t0 != null) {
                    int tid = t0.getID();
                    if (tid <= 0) break; // texture not ready yet; let stock handle bind/upload
                    for (int k = 0; k < slotCount; k++) {
                        if (slotTexIds[k] == tid) {
                            slot = k;
                            break;
                        }
                    }
                    if (slot < 0) {
                        if (slotCount >= MAX_SLOTS) break;
                        slot = slotCount;
                        slotTextures[slotCount] = t0;
                        slotTexIds[slotCount] = tid;
                        slotCount++;
                    }
                }
                runSlots[offset] = slot;
                totalVerts += len;
                totalIndices += idxCount;
                last = index + offset;
            }

            int merged = last - index + 1;
            if (merged < 2) {
                clearSlots(slotCount);
                return -1;
            }

            int seq = (int) Access.SEQUENCE.get(ring);
            ByteBuffer[] vertBytesArr = (ByteBuffer[]) Access.VERTICES_BYTES.get(ring);
            ShortBuffer[] idxArr = (ShortBuffer[]) Access.INDICES.get(ring);
            ByteBuffer srcVertBytes = vertBytesArr[seq];
            ShortBuffer srcIndices = idxArr[seq];
            if (srcVertBytes == null || srcIndices == null) {
                clearSlots(slotCount);
                return -1;
            }

            if (!ensureResources()) {
                clearSlots(slotCount);
                return -1;
            }

            // Apply style state transitions identically to StateRun.render()
            Style lastStyle = (Style) Access.LAST_STYLE.get(ring);
            if (firstStyle != lastStyle) {
                if (lastStyle != null && (!SpriteRenderer.RingBuffer.ignoreStyles
                        || (lastStyle != AdditiveStyle.instance
                            && lastStyle != TransparentStyle.instance
                            && lastStyle != LightingStyle.instance))) {
                    lastStyle.resetState();
                }
                if (!SpriteRenderer.RingBuffer.ignoreStyles
                        || (firstStyle != AdditiveStyle.instance
                            && firstStyle != TransparentStyle.instance
                            && firstStyle != LightingStyle.instance)) {
                    firstStyle.setupState();
                }
                Access.LAST_STYLE.set(ring, firstStyle);
            }

            // Pack compact 28-byte vertices and rebased 16-bit indices
            int neededVertBytes = totalVerts * STRIDE;
            int neededIdxBytes = totalIndices * Short.BYTES;
            if (vertBuf == null || vertBuf.capacity() < neededVertBytes) {
                vertBuf = ByteBuffer.allocateDirect(Math.max(neededVertBytes, 16384)).order(ByteOrder.nativeOrder());
            }
            if (idxBuf == null || idxBuf.capacity() < neededIdxBytes) {
                idxBuf = ByteBuffer.allocateDirect(Math.max(neededIdxBytes, 8192)).order(ByteOrder.nativeOrder());
            }
            vertBuf.clear();
            idxBuf.clear();

            int dstVertBase = 0;
            for (int offset = 0; offset < merged; offset++) {
                Object run = runs[index + offset];
                int start = (int) Access.RUN_START.get(run);
                int len = (int) Access.RUN_LENGTH.get(run);
                int startIdx = (int) Access.RUN_START_INDEX.get(run);
                int endIdx = (int) Access.RUN_END_INDEX.get(run);
                float depth = (float) Access.RUN_CHUNK_DEPTH.get(run) + (float) Access.RUN_Z.get(run);
                float slotF = (float) runSlots[offset];

                int srcByte = start * (STOCK_FLOATS_PER_VERT * Float.BYTES);
                for (int v = 0; v < len; v++) {
                    vertBuf.putFloat(srcVertBytes.getFloat(srcByte));       // x
                    vertBuf.putFloat(srcVertBytes.getFloat(srcByte + 4));   // y
                    vertBuf.putFloat(srcVertBytes.getFloat(srcByte + 8));   // u
                    vertBuf.putFloat(srcVertBytes.getFloat(srcByte + 12));  // v
                    vertBuf.putInt(srcVertBytes.getInt(srcByte + 16));      // rgba ubyte4
                    vertBuf.putFloat(depth);                                // depth
                    vertBuf.putFloat(slotF);                                // texture slot
                    srcByte += STOCK_FLOATS_PER_VERT * Float.BYTES;
                }

                int delta = dstVertBase - start;
                for (int k = startIdx; k < endIdx; k++) {
                    int idx = (srcIndices.get(k) & 0xFFFF) + delta;
                    idxBuf.putShort((short) idx);
                }
                dstVertBase += len;
            }
            vertBuf.flip();
            idxBuf.flip();

            // Compute exact same ModelViewProjection as VertexBufferObject.setModelViewProjection
            Core core = Core.getInstance();
            if (core.modelViewMatrixStack.isEmpty()) {
                tmpMv.identity();
                tmpPrj.identity();
            } else {
                tmpMv.set(core.modelViewMatrixStack.peek());
                tmpPrj.set(core.projectionMatrixStack.peek());
            }
            tmpPrj.mul(tmpMv);
            mvpBuf.clear();
            tmpPrj.get(mvpBuf);

            int slotIdx = ringIndex;
            ringIndex = (ringIndex + 1) % RING_SIZE;

            int oldUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            int captured = 0;
            AhriGlState.invalidate();
            try {
                for (int u = 0; u < slotCount; u++) {
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + u);
                    savedTextures[u] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
                    savedSamplers[u] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
                    captured++;
                }
                AhriGlState.invalidate();
                AhriGlState.useProgram(program);
                GL20C.glUniformMatrix4fv(mvpLoc, false, mvpBuf);

                for (int u = 0; u < slotCount; u++) {
                    AhriGlState.bindTexture2D(u, slotTexIds[u]);
                    // Stock samples every sprite through unit zero, including its sampler object.
                    GL33C.glBindSampler(u, savedSamplers[0]);
                }
                AhriGlState.activeTexture(0);

                AhriGlState.bindVertexArray(vaos[slotIdx]);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbos[slotIdx]);
                GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, neededVertBytes, GL15C.GL_STREAM_DRAW);
                GL15C.glBufferSubData(GL15C.GL_ARRAY_BUFFER, 0L, vertBuf);

                GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibos[slotIdx]);
                GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, neededIdxBytes, GL15C.GL_STREAM_DRAW);
                GL15C.glBufferSubData(GL15C.GL_ELEMENT_ARRAY_BUFFER, 0L, idxBuf);

                GL11C.glDrawElements(GL11C.GL_TRIANGLES, totalIndices, GL11C.GL_UNSIGNED_SHORT, 0L);
                submitted = last;
            } finally {
                // Restore bindings cleanly so subsequent stock/mod draws see exact stock GL state
                ring.restoreVbos = true;
                ring.restoreBoundTextures = true;
                Access.LAST_TEX0.set(ring, null);
                Access.LAST_TEX1.set(ring, null);
                Access.LAST_TEX2.set(ring, null);
                for (int u = captured - 1; u >= 0; u--) {
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + u);
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, savedTextures[u]);
                    GL33C.glBindSampler(u, savedSamplers[u]);
                }
                GL13C.glActiveTexture(oldUnit);
                AhriGlState.bindVertexArray(0);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
                GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, 0);
                GL20C.glUseProgram(prevProgram);
                Texture.lastTextureID = -1;
                AhriGlState.invalidate();
                clearSlots(slotCount);
            }

            runsMerged += merged;
            drawCallsEmitted++;
            drawCallsSaved += merged - 1;
            if (!announced) {
                announced = true;
                PZOLogger.info("[Ahri] Batching DefaultShader world sprites through owned 8-texture shader");
            }
            return last;
        } catch (Throwable t) {
            fail(t);
            clearSlots(MAX_SLOTS);
            return submitted;
        }
    }

    /** Identify the actual linked stages, including replacements made outside the PZO shader patch API. */
    private static boolean matchesStockProgram(int id) {
        if (id == 0) return false;
        GLCapabilities caps = GL.getCapabilities();
        if (SceneShaderStore.defaultShader != null) {
            ShaderProgram live = SceneShaderStore.defaultShader.getProgram();
            if (live != observedDefault) {
                observedDefault = live;
                checkedProgram = 0;
                if (live != null) live.addCompileListener(relinked -> checkedProgram = 0);
            }
        }
        if (checkedContext == caps && checkedProgram == id) return checkedStock;
        checkedContext = caps;
        checkedProgram = id;
        checkedStock = false;
        if (GL20C.glGetProgrami(id, GL20C.GL_ATTACHED_SHADERS) != 2) return false;
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            var shaders = stack.mallocInt(2);
            GL20C.glGetAttachedShaders(id, count, shaders);
            boolean vert = false, frag = false;
            for (int i = 0; i < count.get(0); i++) {
                int shader = shaders.get(i);
                StringBuilder normalized = new StringBuilder();
                GL20C.glGetShaderSource(shader).lines().forEach(line -> normalized.append(line.trim()).append('\n'));
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(normalized.toString().getBytes(StandardCharsets.UTF_8)));
                int type = GL20C.glGetShaderi(shader, GL20C.GL_SHADER_TYPE);
                if (type == GL20C.GL_VERTEX_SHADER) vert = hash.equals("e20663df2b6a0caf3b813afeabe254737af7f226d2dbc80d9ec93d6699792d77");
                if (type == GL20C.GL_FRAGMENT_SHADER) frag = hash.equals("dabc5fd4fcd6bc6a5ba1a1b70b7d88ebfe202bd7df5cccf27583f9c47aeef7cc");
            }
            checkedStock = vert && frag;
        } catch (Exception ignored) {
            checkedStock = false;
        }
        return checkedStock;
    }

    private static boolean eligibleRun(Object run) {
        Style style = (Style) Access.RUN_STYLE.get(run);
        if (style == null || !style.getRenderSprite()) return false;
        ArrayList<?> ops = (ArrayList<?>) Access.RUN_OPS.get(run);
        if (ops == null || !ops.isEmpty()) return false;
        if (Access.RUN_TEX1.get(run) != null || Access.RUN_TEX2.get(run) != null) return false;
        return (int) Access.RUN_LENGTH.get(run) > 0;
    }

    private static void clearSlots(int count) {
        for (int i = 0; i < count; i++) {
            slotTextures[i] = null;
            slotTexIds[i] = 0;
        }
    }

    private static boolean ensureResources() {
        GLCapabilities now = GL.getCapabilities();
        if (!now.OpenGL33) return false;
        if (now == context && program != 0) return true;
        long window = GLFW.glfwGetCurrentContext();
        if (window == 0L) return false;
        if (contextWindow == window) releaseWindow(window);
        Arrays.fill(vaos, 0);
        Arrays.fill(vbos, 0);
        Arrays.fill(ibos, 0);
        program = 0;
        context = now;
        contextWindow = window;
        int vs = compile(GL20C.GL_VERTEX_SHADER, VERT_SRC);
        int fs = compile(GL20C.GL_FRAGMENT_SHADER, FRAG_SRC);
        int prog = GL20C.glCreateProgram();
        GL20C.glAttachShader(prog, vs);
        GL20C.glAttachShader(prog, fs);
        GL20C.glLinkProgram(prog);
        GL20C.glDeleteShader(vs);
        GL20C.glDeleteShader(fs);
        if (GL20C.glGetProgrami(prog, GL20C.GL_LINK_STATUS) == 0) {
            String log = GL20C.glGetProgramInfoLog(prog);
            GL20C.glDeleteProgram(prog);
            throw new IllegalStateException("AhriSpriteShader link failed: " + log);
        }
        program = prog;
        mvpLoc = GL20C.glGetUniformLocation(prog, "ModelViewProjection");
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        GL20C.glUseProgram(prog);
        int texLoc = GL20C.glGetUniformLocation(prog, "uTextures");
        GL20C.glUniform1iv(texLoc, new int[] {0, 1, 2, 3, 4, 5, 6, 7});
        GL20C.glUseProgram(prevProg);

        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        int prevIbo = GL11C.glGetInteger(GL15C.GL_ELEMENT_ARRAY_BUFFER_BINDING);
        try {
            for (int i = 0; i < RING_SIZE; i++) {
                vaos[i] = GL30C.glGenVertexArrays();
                vbos[i] = GL15C.glGenBuffers();
                ibos[i] = GL15C.glGenBuffers();
                GL30C.glBindVertexArray(vaos[i]);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbos[i]);
                GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ibos[i]);
                GL20C.glEnableVertexAttribArray(0);
                GL20C.glVertexAttribPointer(0, 2, GL11C.GL_FLOAT, false, STRIDE, 0L);
                GL20C.glEnableVertexAttribArray(1);
                GL20C.glVertexAttribPointer(1, 2, GL11C.GL_FLOAT, false, STRIDE, 8L);
                GL20C.glEnableVertexAttribArray(2);
                GL20C.glVertexAttribPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, true, STRIDE, 16L);
                GL20C.glEnableVertexAttribArray(3);
                GL20C.glVertexAttribPointer(3, 1, GL11C.GL_FLOAT, false, STRIDE, 20L);
                GL20C.glEnableVertexAttribArray(4);
                GL20C.glVertexAttribPointer(4, 1, GL11C.GL_FLOAT, false, STRIDE, 24L);
            }
        } finally {
            GL30C.glBindVertexArray(prevVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevVbo);
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, prevIbo);
        }
        ringIndex = 0;
        return true;
    }

    private static int compile(int type, String src) {
        int s = GL20C.glCreateShader(type);
        GL20C.glShaderSource(s, src);
        GL20C.glCompileShader(s);
        if (GL20C.glGetShaderi(s, GL20C.GL_COMPILE_STATUS) == 0) {
            String log = GL20C.glGetShaderInfoLog(s);
            GL20C.glDeleteShader(s);
            throw new IllegalStateException("AhriSpriteShader compile failed: " + log);
        }
        return s;
    }

    private static void fail(Throwable t) {
        if (failed) return;
        failed = true;
        PZOLogger.warn("[Ahri] World sprite shader disabled for this session: " + t);
        try {
            releaseWindow(GLFW.glfwGetCurrentContext());
        } catch (Throwable ignored) {
        }
    }

    static void releaseWindow(long window) {
        if (window == 0L || contextWindow != window) return;
        try {
            if (GLFW.glfwGetCurrentContext() == window) {
                for (int i = 0; i < RING_SIZE; i++) {
                    if (vaos[i] != 0) GL30C.glDeleteVertexArrays(vaos[i]);
                    if (vbos[i] != 0) GL15C.glDeleteBuffers(vbos[i]);
                    if (ibos[i] != 0) GL15C.glDeleteBuffers(ibos[i]);
                }
                if (program != 0) GL20C.glDeleteProgram(program);
                AhriGlState.invalidate();
            }
        } finally {
            Arrays.fill(vaos, 0);
            Arrays.fill(vbos, 0);
            Arrays.fill(ibos, 0);
            program = 0;
            contextWindow = 0;
            context = null;
            checkedContext = null;
            checkedProgram = 0;
        }
    }

    static String diagnosticJson() {
        return "{\"runs_merged\": " + runsMerged + ", \"draws\": " + drawCallsEmitted
            + ", \"draws_saved\": " + drawCallsSaved + ", \"failed\": " + failed + "}";
    }

    private static final class Access {
        static final VarHandle SEQUENCE, NUM_RUNS, STATE_RUNS, VERTICES_BYTES, INDICES;
        static final VarHandle LAST_STYLE, LAST_TEX0, LAST_TEX1, LAST_TEX2;
        static final VarHandle RUN_STYLE, RUN_OPS, RUN_TEX0, RUN_TEX1, RUN_TEX2, RUN_ATTRIB;
        static final VarHandle RUN_START, RUN_LENGTH, RUN_START_INDEX, RUN_END_INDEX, RUN_Z, RUN_CHUNK_DEPTH;
        static final boolean READY;

        static {
            VarHandle seq = null, nr = null, sr = null, vb = null, idx = null;
            VarHandle ls = null, lt0 = null, lt1 = null, lt2 = null;
            VarHandle rs = null, ro = null, rt0 = null, rt1 = null, rt2 = null, ra = null;
            VarHandle rstart = null, rlen = null, rsi = null, rei = null, rz = null, rcd = null;
            boolean ok = false;
            try {
                var ringLookup = MethodHandles.privateLookupIn(SpriteRenderer.RingBuffer.class, MethodHandles.lookup());
                seq = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "sequence", int.class);
                nr = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "numRuns", int.class);
                Class<?> runClass = Class.forName("zombie.core.SpriteRenderer$RingBuffer$StateRun");
                sr = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "stateRun", runClass.arrayType());
                vb = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "verticesBytes", ByteBuffer[].class);
                idx = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "indices", ShortBuffer[].class);
                ls = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "lastRenderedStyle", Style.class);
                lt0 = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "lastRenderedTexture0", Texture.class);
                lt1 = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "lastRenderedTexture1", Texture.class);
                lt2 = ringLookup.findVarHandle(SpriteRenderer.RingBuffer.class, "lastRenderedTexture2", Texture.class);

                var runLookup = MethodHandles.privateLookupIn(runClass, MethodHandles.lookup());
                rs = runLookup.findVarHandle(runClass, "style", Style.class);
                ro = runLookup.findVarHandle(runClass, "ops", ArrayList.class);
                rt0 = runLookup.findVarHandle(runClass, "texture0", Texture.class);
                rt1 = runLookup.findVarHandle(runClass, "texture1", Texture.class);
                rt2 = runLookup.findVarHandle(runClass, "texture2", Texture.class);
                ra = runLookup.findVarHandle(runClass, "useAttribArray", byte.class);
                rstart = runLookup.findVarHandle(runClass, "start", int.class);
                rlen = runLookup.findVarHandle(runClass, "length", int.class);
                rsi = runLookup.findVarHandle(runClass, "startIndex", int.class);
                rei = runLookup.findVarHandle(runClass, "endIndex", int.class);
                rz = runLookup.findVarHandle(runClass, "z", float.class);
                rcd = runLookup.findVarHandle(runClass, "chunkDepth", float.class);
                ok = true;
            } catch (Throwable t) {
                PZOLogger.info("[Ahri] World sprite shader field lookup unavailable: " + t);
            }
            SEQUENCE = seq; NUM_RUNS = nr; STATE_RUNS = sr; VERTICES_BYTES = vb; INDICES = idx;
            LAST_STYLE = ls; LAST_TEX0 = lt0; LAST_TEX1 = lt1; LAST_TEX2 = lt2;
            RUN_STYLE = rs; RUN_OPS = ro; RUN_TEX0 = rt0; RUN_TEX1 = rt1; RUN_TEX2 = rt2; RUN_ATTRIB = ra;
            RUN_START = rstart; RUN_LENGTH = rlen; RUN_START_INDEX = rsi; RUN_END_INDEX = rei; RUN_Z = rz; RUN_CHUNK_DEPTH = rcd;
            READY = ok;
        }
    }
}
