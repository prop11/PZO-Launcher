package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import gnu.trove.list.array.TIntArrayList;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import zombie.core.ShaderHelper;
import zombie.core.DefaultShader;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.ShaderProgram;
import zombie.core.opengl.VBOLinesShader;
import zombie.core.opengl.VBORenderer;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.textures.Texture;
import zombie.iso.IsoCamera;
import zombie.iso.weather.fx.IsoWeatherFX;
import zombie.iso.weather.fx.ParticleRectangle;
import zombie.iso.weather.fx.WeatherParticle;
import zombie.iso.weather.fx.WeatherParticleDrawer;

/**
 * Weather particles (rain, snow, clouds, fog) as one tile repeated across the screen.
 *
 * ParticleRectangle.render draws its particle set once per screen cell, offset by the cell origin. With ~20 x 10 cells
 * every particle gets added to the drawer ~200 times on the main thread and turned into ~200 quads on the render
 * thread, but every cell shows the same particles. So I add the set once at the origin and the drawer keeps the list
 * of cell positions. The render thread packs those quads into one vertex buffer and draws it once per cell with the
 * offset folded into the ModelViewProjection uniform (same VBORenderer shader and vertex layout). Per texture the draws
 * go cell by cell in stock order so blending matches, and particles stock would cull per cell as off screen get clipped
 * by the GPU instead. Rain's per-cell double maths can differ from the GPU offset by float rounding (well under a
 * thousandth of a pixel).
 */
public final class WeatherTileBatcher {

    private static volatile boolean active = !System.getProperty("os.name", "").toLowerCase().contains("mac");
    // The rectangle patch only queues tiles; without the drawer patch nothing would draw them
    static volatile boolean drawerPatched;
    public static final AtomicLong tilesBuilt = new AtomicLong();
    public static final AtomicLong tileDraws = new AtomicLong();

    private static final int SLOTS = 8;
    private static final int STRIDE = 36; // position 3, colour 4, uv 2 floats, as VBORenderer.formatPositionColorUv
    private static final int FLOATS_PER_QUAD = 4 * STRIDE / Float.BYTES;

    // Holder class: these handles load game classes, and the agent calls my patch methods while one of those is still
    // being defined
    private static final class H {
        private static final VarHandle PR_WIDTH, PR_HEIGHT, PR_PARTICLES, PR_ID, P_ALPHA;
        private static final VarHandle D_BUFFER, D_TEXTURES, D_BY_TEXTURE, FX_INSTANCE, FX_DEBUG_BOUNDS;
        static {
            VarHandle w = null, h = null, parts = null, id = null, alpha = null, buf = null, tex = null, byTex = null;
            VarHandle fxInstance = null, fxDebug = null;
            try {
                MethodHandles.Lookup l = MethodHandles.lookup();
                MethodHandles.Lookup pr = MethodHandles.privateLookupIn(ParticleRectangle.class, l);
                w = pr.findVarHandle(ParticleRectangle.class, "width", int.class);
                h = pr.findVarHandle(ParticleRectangle.class, "height", int.class);
                parts = pr.findVarHandle(ParticleRectangle.class, "particles", WeatherParticle[].class);
                id = pr.findVarHandle(ParticleRectangle.class, "id", int.class);
                alpha = MethodHandles.privateLookupIn(WeatherParticle.class, l).findVarHandle(WeatherParticle.class, "renderAlpha", float.class);
                MethodHandles.Lookup d = MethodHandles.privateLookupIn(WeatherParticleDrawer.class, l);
                buf = d.findVarHandle(WeatherParticleDrawer.class, "particleBuffer", ByteBuffer.class);
                tex = d.findVarHandle(WeatherParticleDrawer.class, "textures", ArrayList.class);
                byTex = d.findVarHandle(WeatherParticleDrawer.class, "particlesByTexture", TIntArrayList[].class);
                MethodHandles.Lookup fx = MethodHandles.privateLookupIn(IsoWeatherFX.class, l);
                fxInstance = fx.findStaticVarHandle(IsoWeatherFX.class, "instance", IsoWeatherFX.class);
                fxDebug = fx.findStaticVarHandle(IsoWeatherFX.class, "debugBounds", boolean.class);
            } catch (Throwable t) {
                PZOLogger.warn("[WeatherTileBatcher] fields unavailable, tiles disabled: " + t);
                active = false;
            }
            PR_WIDTH = w;
            PR_HEIGHT = h;
            PR_PARTICLES = parts;
            PR_ID = id;
            P_ALPHA = alpha;
            D_BUFFER = buf;
            D_TEXTURES = tex;
            D_BY_TEXTURE = byTex;
            FX_INSTANCE = fxInstance;
            FX_DEBUG_BOUNDS = fxDebug;
        }
    }

    private WeatherTileBatcher() {}

    public static void setActive(boolean value) {
        active = value && H.D_BUFFER != null;
    }

    /**
     * One ParticleRectangle's particles for one frame: per texture slot the particle buffer offsets, and the cell
     * positions.
     */
    private static final class Tile {
        final int[][] positions = new int[SLOTS][];
        final int[] counts = new int[SLOTS];
        float[] cellXY = new float[64];
        int cellCount;
    }

    private static final class Batch {
        final ArrayList<Tile> tiles = new ArrayList<>();
    }

    // Drawer -> batch, kept here so WeatherParticleDrawer keeps its stock shape (see ZombieBuddyCompat). Only a few
    // drawers and they live a long time; pairs are appended copy-on-write so readers don't need a lock
    private static volatile Object[] batchPairs = new Object[0];

    private static Batch batch(WeatherParticleDrawer drawer, boolean create) {
        Object[] pairs = batchPairs;
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i] == drawer) return (Batch) pairs[i + 1];
        }
        if (!create) return null;
        synchronized (WeatherTileBatcher.class) {
            pairs = batchPairs;
            for (int i = 0; i < pairs.length; i += 2) {
                if (pairs[i] == drawer) return (Batch) pairs[i + 1];
            }
            Batch b = new Batch();
            Object[] grown = java.util.Arrays.copyOf(pairs, pairs.length + 2);
            grown[pairs.length] = drawer;
            grown[pairs.length + 1] = b;
            batchPairs = grown;
            return b;
        }
    }

    // Main thread

    // WeatherParticleDrawer.startFrame: the drawer's particle buffer is being reset, so are its tiles
    public static void onStartFrame(WeatherParticleDrawer drawer) {
        if (H.D_BUFFER == null) return;
        Batch b = batch(drawer, false);
        if (b != null) b.tiles.clear();
    }

    /** Replaces the body of ParticleRectangle.render when it returns true. */
    public static boolean renderTiled(ParticleRectangle rect) {
        if (!active || !drawerPatched || !GameCompat.chunkRendererEnabled() || (boolean) H.FX_DEBUG_BOUNDS.get()) return false;
        WeatherParticle[] particles = (WeatherParticle[]) H.PR_PARTICLES.get(rect);
        if (particles == null) return false;
        int width = (int) H.PR_WIDTH.get(rect);
        int height = (int) H.PR_HEIGHT.get(rect);

        // Cell grid exactly as stock computes it
        int player = IsoCamera.frameState.playerIndex;
        int screenW = IsoCamera.frameState.offscreenWidth;
        int screenH = IsoCamera.frameState.offscreenHeight;
        int cellsW = (int) Math.ceil(screenW / width) + 2;
        int cellsH = (int) Math.ceil(screenH / height) + 2;
        int gridOffsetX = IsoCamera.frameState.offX >= 0.0F
            ? (int) IsoCamera.frameState.offX % width
            : width - (int) Math.abs(IsoCamera.frameState.offX) % width;
        int gridOffsetY = IsoCamera.frameState.offY >= 0.0F
            ? (int) IsoCamera.frameState.offY % height
            : height - (int) Math.abs(IsoCamera.frameState.offY) % height;
        int baseX = -gridOffsetX;
        int baseY = -gridOffsetY;
        SpriteRenderer.instance.StartShader(0, player);

        WeatherParticleDrawer drawer = ((IsoWeatherFX) H.FX_INSTANCE.get()).getDrawer((int) H.PR_ID.get(rect));
        TIntArrayList[] byTexture = (TIntArrayList[]) H.D_BY_TEXTURE.get(drawer);
        int[] start = new int[SLOTS];
        for (int i = 0; i < SLOTS; i++) start[i] = byTexture[i].size();

        for (WeatherParticle p : particles) {
            if (p != null && !((float) H.P_ALPHA.get(p) <= 0.0F)) {
                p.render(0.0F, 0.0F);
            }
        }

        // Pull this rectangle's entries out of the drawer's own lists so its stock pass doesn't draw them too
        Tile tile = new Tile();
        boolean any = false;
        for (int i = 0; i < SLOTS; i++) {
            int n = byTexture[i].size() - start[i];
            tile.counts[i] = n;
            if (n > 0) {
                tile.positions[i] = byTexture[i].toArray(start[i], n);
                byTexture[i].remove(start[i], n);
                any = true;
            }
        }
        if (!any) return true;
        for (int cy = -1; cy < cellsH; cy++) {
            for (int cx = -1; cx < cellsW; cx++) {
                if (tile.cellCount * 2 + 2 > tile.cellXY.length) tile.cellXY = Arrays.copyOf(tile.cellXY, tile.cellXY.length * 2);
                tile.cellXY[tile.cellCount * 2] = baseX + cx * width;
                tile.cellXY[tile.cellCount * 2 + 1] = baseY + cy * height;
                tile.cellCount++;
            }
        }
        batch(drawer, true).tiles.add(tile);
        tilesBuilt.incrementAndGet();
        return true;
    }

    // Render thread

    private static VBOLinesShader shader;
    private static final int VBO_RING_SIZE = 4;
    private static int[] vboRing;
    private static int vboIndex = 0;
    private static int vao, ibo, indexCapacity;
    private static org.lwjgl.opengl.GLCapabilities context;
    private static ByteBuffer staging;
    private static final Matrix4f BASE = new Matrix4f();
    private static final Matrix4f MVP = new Matrix4f();

    // WeatherParticleDrawer.render, after its GL state is pushed and before its own VBORenderer pass
    public static void drawTiles(WeatherParticleDrawer drawer) {
        if (H.D_BUFFER == null) return;
        Batch b = batch(drawer, false);
        if (b == null || b.tiles.isEmpty()) return;
        ByteBuffer particles = (ByteBuffer) H.D_BUFFER.get(drawer);
        @SuppressWarnings("unchecked")
        ArrayList<Texture> textures = (ArrayList<Texture>) H.D_TEXTURES.get(drawer);
        var capabilities = GL.getCapabilities();
        if (!capabilities.OpenGL33) {
            drawWithVboRenderer(b, particles, textures);
            return;
        }
        if (context != capabilities) {
            context = capabilities;
            shader = null;
            vboRing = null;
            vao = ibo = indexCapacity = 0;
        }

        int maxVertices = 0;
        for (Tile tile : b.tiles) {
            for (int count : tile.counts) {
                if (count > 16383) {
                    drawWithVboRenderer(b, particles, textures);
                    return;
                }
                maxVertices = Math.max(maxVertices, count * 4);
            }
        }
        ShaderProgram program = weatherProgram();
        if (program == null || !program.isCompiled()) {
            drawWithVboRenderer(b, particles, textures);
            return;
        }

        VBORenderer.getInstance().flush();
        if (vboRing == null) {
            vao = GL30.glGenVertexArrays();
            ibo = GL15.glGenBuffers();
            vboRing = new int[VBO_RING_SIZE];
            for (int i = 0; i < VBO_RING_SIZE; i++) {
                vboRing[i] = GL15.glGenBuffers();
            }
        }
        int previousProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        boolean defaultActive = DefaultShader.isActive;
        int previousVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int previousArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int previousActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int previousTextureId = Texture.lastTextureID;
        int previousLastTextureId = Texture.lastlastTextureID;
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int previousSampler = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        boolean matrixReady = false;
        try {
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ibo);
            if (indexCapacity < maxVertices) {
                ShortBuffer sequence = BufferUtils.createShortBuffer(maxVertices);
                for (int i = 0; i < maxVertices; i++) sequence.put((short) i);
                sequence.flip();
                GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, sequence, GL15.GL_STATIC_DRAW);
                indexCapacity = maxVertices;
            }
            ShaderHelper.forgetCurrentlyBound();
            Texture.lastTextureID = -1;
            program.Start();
            VertexBufferObject.setModelViewProjection(program);
            BASE.set(program.projection).mul(program.modelView);
            matrixReady = true;
            program.setValue("userDepth", 0.0F);
            GL11.glDisable(2929);
            GL11.glEnable(3553);
            GL13.glActiveTexture(33984);
            GL20.glEnableVertexAttribArray(0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glEnableVertexAttribArray(2);
            GL20.glDisableVertexAttribArray(3);
            GL20.glDisableVertexAttribArray(4);

            // Texture-major, then tile, then cell, then particle: the order stock's per-texture lists hold
            for (int slot = 0; slot < SLOTS && slot < textures.size(); slot++) {
                Texture texture = textures.get(slot);
                for (Tile tile : b.tiles) {
                    int n = tile.counts[slot];
                    if (n <= 0) continue;
                    packQuads(particles, tile.positions[slot], n, texture);
                    int curVbo = vboRing[(vboIndex++) & (VBO_RING_SIZE - 1)];
                    GL15.glBindBuffer(34962, curVbo);
                    GL15.glBufferData(34962, staging, 35040);
                    GL20.glVertexAttribPointer(0, 3, 5126, false, STRIDE, 0L);
                    GL20.glVertexAttribPointer(1, 4, 5126, true, STRIDE, 12L);
                    GL20.glVertexAttribPointer(2, 2, 5126, false, STRIDE, 28L);
                    texture.getTextureId().bind();
                    for (int o = 0; o < tile.cellCount; o++) {
                        MVP.set(BASE).translate(tile.cellXY[o * 2], tile.cellXY[o * 2 + 1], 0.0F);
                        program.setValue("ModelViewProjection", MVP);
                        GL12.glDrawRangeElements(GL11.GL_QUADS, 0, n * 4, n * 4, GL11.GL_UNSIGNED_SHORT, 0L);
                    }
                    tileDraws.addAndGet(tile.cellCount);
                }
            }

        } finally {
            try {
                // setModelViewProjection caches the stack matrices. Restore its unshifted value.
                if (matrixReady) program.setValue("ModelViewProjection", BASE);
            } finally {
                GL30.glBindVertexArray(previousVao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, previousArray);
                GL11.glPopAttrib();
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousTexture);
                GL33.glBindSampler(0, previousSampler);
                GL13.glActiveTexture(previousActive);
                GL20.glUseProgram(previousProgram);
                ShaderHelper.forgetCurrentlyBound();
                DefaultShader.isActive = defaultActive;
                Texture.lastTextureID = previousTextureId;
                Texture.lastlastTextureID = previousLastTextureId;
                SpriteRenderer.ringBuffer.restoreVbos = true;
                SpriteRenderer.ringBuffer.restoreBoundTextures = true;
            }
        }
    }

    private static ShaderProgram weatherProgram() {
        int before = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        boolean defaultActive = DefaultShader.isActive;
        int textureId = Texture.lastTextureID, lastTextureId = Texture.lastlastTextureID;
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        try {
            if (shader == null) shader = new VBOLinesShader("vboRenderer_PositionColorUV");
            return shader.getProgram();
        } catch (RuntimeException | LinkageError failure) {
            return null;
        } finally {
            GL11.glPopAttrib();
            GL20.glUseProgram(before);
            ShaderHelper.forgetCurrentlyBound();
            DefaultShader.isActive = defaultActive;
            Texture.lastTextureID = textureId;
            Texture.lastlastTextureID = lastTextureId;
        }
    }

    private static void packQuads(ByteBuffer particles, int[] positions, int n, Texture texture) {
        pack(particles, positions, n, texture.getXStart(), texture.getYStart(), texture.getXEnd(), texture.getYEnd());
    }

    private static final VarHandle FLOAT_BE = MethodHandles.byteArrayViewVarHandle(float[].class, java.nio.ByteOrder.BIG_ENDIAN);
    private static final VarHandle FLOAT_LE = MethodHandles.byteArrayViewVarHandle(float[].class, java.nio.ByteOrder.LITTLE_ENDIAN);
    private static FloatBuffer stagingFloats;
    private static float[] packed = new float[0];
    private static final float[] QUAD = new float[12];

    /*
     * The quads go into a float array first and into the direct buffer in one copy: putting them one float at a time
     * paid the buffer's bounds and memory-session checks 36 times a particle. Particle floats are read straight from
     * the drawer's heap buffer when it has one. Same floats in the same order as before.
     */
    static ByteBuffer pack(ByteBuffer particles, int[] positions, int n, float u0, float v0, float u1, float v1) {
        int floats = n * FLOATS_PER_QUAD;
        if (packed.length < floats) packed = new float[Math.max(floats, 1 << 14)];
        packFloats(particles, positions, n, u0, v0, u1, v1, packed);
        return stage(packed, floats);
    }

    private static ByteBuffer stage(float[] out, int floats) {
        if (staging == null || staging.capacity() < floats * 4) {
            staging = BufferUtils.createByteBuffer(Math.max(floats * 4, 1 << 16));
            stagingFloats = staging.asFloatBuffer();
        }
        stagingFloats.clear();
        stagingFloats.put(out, 0, floats);
        staging.clear();
        staging.limit(floats * 4);
        return staging;
    }

    private static void packFloats(ByteBuffer particles, int[] positions, int count,
                                   float u0, float v0, float u1, float v1, float[] out) {
        boolean heap = particles.hasArray() && !particles.isReadOnly();
        byte[] ba = heap ? particles.array() : null;
        int base = heap ? particles.arrayOffset() : 0;
        VarHandle vh = particles.order() == java.nio.ByteOrder.BIG_ENDIAN ? FLOAT_BE : FLOAT_LE;
        float[] q = QUAD;
        int w = 0;
        for (int j = 0; j < count; j++) {
            int p = positions[j];
            if (heap) {
                // Same bounds as getFloat(index): it throws when index + 4 > limit
                if (p < 0 || p + 48 > particles.limit()) throw new IndexOutOfBoundsException(p);
                for (int k = 0; k < 12; k++) q[k] = (float) vh.get(ba, base + p + k * 4);
            } else {
                for (int k = 0; k < 12; k++) q[k] = particles.getFloat(p + k * 4);
            }
            float r = q[8], g = q[9], bl = q[10], a = q[11];
            w = vertex(out, w, q[0], q[1], r, g, bl, a, u0, v0);
            w = vertex(out, w, q[2], q[3], r, g, bl, a, u1, v0);
            w = vertex(out, w, q[4], q[5], r, g, bl, a, u1, v1);
            w = vertex(out, w, q[6], q[7], r, g, bl, a, u0, v1);
        }
    }

    private static int vertex(float[] o, int w, float x, float y, float r, float g, float b, float a, float u, float v) {
        o[w] = x;
        o[w + 1] = y;
        o[w + 2] = 0.0F;
        o[w + 3] = r;
        o[w + 4] = g;
        o[w + 5] = b;
        o[w + 6] = a;
        o[w + 7] = u;
        o[w + 8] = v;
        return w + 9;
    }

    // No usable shader: same quads through VBORenderer, one per cell, the way stock would have added them
    private static void drawWithVboRenderer(Batch b, ByteBuffer particles, ArrayList<Texture> textures) {
        VBORenderer vbor = VBORenderer.getInstance();
        for (int slot = 0; slot < SLOTS && slot < textures.size(); slot++) {
            Texture texture = textures.get(slot);
            for (Tile tile : b.tiles) {
                int n = tile.counts[slot];
                if (n <= 0) continue;
                vbor.startRun(vbor.formatPositionColorUv);
                vbor.setMode(7);
                vbor.setTextureID(texture.getTextureId());
                for (int o = 0; o < tile.cellCount; o++) {
                    float ox = tile.cellXY[o * 2], oy = tile.cellXY[o * 2 + 1];
                    for (int j = 0; j < n; j++) {
                        int p = tile.positions[slot][j];
                        vbor.addQuad(
                            ox + particles.getFloat(p), oy + particles.getFloat(p + 4), texture.getXStart(), texture.getYStart(),
                            ox + particles.getFloat(p + 8), oy + particles.getFloat(p + 12), texture.getXEnd(), texture.getYStart(),
                            ox + particles.getFloat(p + 16), oy + particles.getFloat(p + 20), texture.getXEnd(), texture.getYEnd(),
                            ox + particles.getFloat(p + 24), oy + particles.getFloat(p + 28), texture.getXStart(), texture.getYEnd(),
                            0.0F, particles.getFloat(p + 32), particles.getFloat(p + 36), particles.getFloat(p + 40), particles.getFloat(p + 44));
                    }
                }
                vbor.endRun();
            }
        }
        vbor.flush();
        AhriGlState.invalidate();
    }


    static boolean patchParticleRectangle(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "render", "()V");
        if (m == null) return false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            // Already has this patch, a second prefix would queue every tile twice
            if (insn instanceof MethodInsnNode mi && "renderTiled".equals(mi.name) && "com/pzoptimizer/WeatherTileBatcher".equals(mi.owner)) {
                return false;
            }
        }
        InsnList head = new InsnList();
        LabelNode stock = new LabelNode();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/WeatherTileBatcher", "renderTiled",
            "(Lzombie/iso/weather/fx/ParticleRectangle;)Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        head.add(new InsnNode(Opcodes.RETURN));
        head.add(stock);
        m.instructions.insert(head);
        return true;
    }

    static boolean patchDrawer(ClassNode node) {
        MethodNode render = AsmSupport.findMethod(node, "render", "()V");
        MethodNode startFrame = AsmSupport.findMethod(node, "startFrame", "()V");
        if (render == null || startFrame == null) return false;
        MethodInsnNode firstVbor = null;
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            // Already has this patch (another agent handed the bytes back), a second hook would draw the tiles twice
            if (insn instanceof MethodInsnNode mi && "drawTiles".equals(mi.name) && "com/pzoptimizer/WeatherTileBatcher".equals(mi.owner)) {
                return false;
            }
            if (firstVbor == null && insn instanceof MethodInsnNode mi && "zombie/core/opengl/VBORenderer".equals(mi.owner)
                    && "getInstance".equals(mi.name)) {
                firstVbor = mi;
            }
        }
        if (firstVbor == null) return false;

        InsnList draw = new InsnList();
        draw.add(new VarInsnNode(Opcodes.ALOAD, 0));
        draw.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/WeatherTileBatcher", "drawTiles",
            "(Lzombie/iso/weather/fx/WeatherParticleDrawer;)V", false));
        render.instructions.insertBefore(firstVbor, draw);

        InsnList reset = new InsnList();
        reset.add(new VarInsnNode(Opcodes.ALOAD, 0));
        reset.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/WeatherTileBatcher", "onStartFrame",
            "(Lzombie/iso/weather/fx/WeatherParticleDrawer;)V", false));
        startFrame.instructions.insert(reset);
        return true;
    }

}
