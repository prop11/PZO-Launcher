package com.pzoptimizer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import zombie.core.Core;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.iso.weather.fog.FogShader;
import zombie.iso.weather.fog.ImprovedFog;
import zombie.iso.weather.fog.ImprovedFogDrawer;

/**
 * JVM_OnePassFog. Stock fog draws one screen-wide strip per tile row per level, each its own draw call with its own
 * uniforms, and writes gl_FragDepth so the depth test can't reject anything early. Up to a dozen strips cover each
 * pixel. This draws all strips in one call (the per-strip values ride along as vertex data), puts the depth in the
 * vertex so early depth works, samples a mipmapped copy of the noise, and renders into a quarter-size buffer.
 *
 * Every strip of a pixel has the same colour, so blending them premultiplied into an empty buffer and laying that over
 * the scene once gives the same result as drawing them one by one. The upscale weighs the four nearest fog texels by
 * how close their depth is to the pixel's own, so fog doesn't bleed over thin things in front of it like wires and
 * fences. Falls back to the stock path on anything it doesn't expect (other drawing modes, splitscreen, odd GL state).
 */
public final class OnePassFog {
    private static final int SCALE = 4;
    private static final int FLOATS = 12, VERTS = 6;
    // How hard a depth difference pulls a fog texel's weight down in the upscale
    private static final float DEPTH_WEIGHT = 4096f;

    private static volatile String capturedSource;
    private static GLCapabilities context;
    private static int program, composite, vao, vbo, compositeVao, sampler, mippedTexture;
    private static int fogFbo, fogColor, fogDepth, sceneFbo, sceneDepth, width, height, fullWidth, fullHeight;
    private static int uMvp, uScreen, uTexture, uScaling, uColor, uWorld, uParam, uCamera, uNoise, uPixelScale;
    private static int cColor, cFogDepth, cSceneDepth, cScale, cWeight;
    private static boolean failed, logged;
    private static FloatBuffer vertices;
    private static final Matrix4f MVP = new Matrix4f();
    // Render thread only
    private static final float[] values = new float[28];

    private OnePassFog() {}

    /** Called for every shader source the game loads; keeps the fog fragment shader as the game built it. */
    static String shaderSource(String name, String source) {
        if (name != null && source != null && ShaderPatchHost.baseName(name).equals("fog.frag")) capturedSource = source;
        return source;
    }

    private static final class Fields {
        static final Field[] F;
        static final Field RECTS;
        static {
            Field[] f = null;
            Field r = null;
            try {
                String[] names = {"screenInfo1", "screenInfo2", "screenInfo3", "screenInfo4", "textureInfo1", "textureInfo2",
                    "textureInfo3", "textureInfo4", "worldOffset1", "worldOffset2", "worldOffset3", "worldOffset4", "scalingInfo1",
                    "scalingInfo2", "scalingInfo3", "scalingInfo4", "colorInfo1", "colorInfo2", "colorInfo3", "colorInfo4",
                    "paramInfo1", "paramInfo2", "paramInfo3", "paramInfo4", "cameraInfo1", "cameraInfo2", "cameraInfo3", "cameraInfo4"};
                f = new Field[names.length];
                for (int i = 0; i < names.length; i++) {
                    f[i] = ImprovedFogDrawer.class.getDeclaredField(names[i]);
                    f[i].setAccessible(true);
                }
                r = ImprovedFogDrawer.class.getDeclaredField("rectangleBuffer");
                r.setAccessible(true);
            } catch (Throwable t) {
                PZOLogger.warn("[OnePassFog] Fog drawer fields not found, using stock fog: " + t);
                f = null;
                r = null;
            }
            F = f;
            RECTS = r;
        }
    }

    public static boolean draw(ImprovedFogDrawer drawer) {
        if (Core.debug || !GameCompat.chunkRendererEnabled() || WorldRenderScale.getRenderThreadScale() < 1f
                || ViewpointStanddownGovernor.isOwnViewActive() || Fields.F == null) return false;
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL33) return false;
        if (context != caps) {
            context = caps;
            failed = false;
            program = composite = vao = vbo = compositeVao = sampler = mippedTexture = 0;
            fogFbo = fogColor = fogDepth = sceneFbo = sceneDepth = width = height = fullWidth = fullHeight = 0;
        }
        if (failed || GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB) || GL11.glGetInteger(GL13.GL_SAMPLES) != 0) return false;
        var stock = FogShader.instance.getProgram();
        if (stock == null || !stock.isCompiled()) return false;
        var world = Core.getInstance().getOffscreenBuffer();
        int draw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (world == null || draw == 0 || world.getBufferId() != draw || zombie.characters.IsoPlayer.numPlayers != 1) return false;

        ByteBuffer rects;
        float[] v = values;
        try {
            rects = (ByteBuffer) Fields.RECTS.get(drawer);
            for (int i = 0; i < v.length; i++) v[i] = Fields.F[i].getFloat(drawer);
        } catch (Throwable t) {
            failed = true;
            return false;
        }
        // Stock only draws a buffer it hasn't read yet
        if (rects == null || rects.position() != 0) return true;
        int count = rects.limit() / 60;
        if (count == 0) return true;

        var noise = ImprovedFog.getNoiseTexture();
        int noiseId = noise == null || noise.getTextureId() == null ? 0 : noise.getTextureId().getID();
        if (noiseId <= 0) return false;

        int w, h;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var viewport = stack.mallocInt(4);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            if (viewport.get(0) != 0 || viewport.get(1) != 0) return false;
            w = viewport.get(2);
            h = viewport.get(3);
            var range = stack.mallocFloat(2);
            GL11.glGetFloatv(GL11.GL_DEPTH_RANGE, range);
            // The vertex depth stands in for gl_FragDepth only while window depth is the plain 0..1
            if (range.get(0) != 0f || range.get(1) != 1f) return false;
        }
        if (w < 256 || h < 256) return false;

        int read = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int oldProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int oldVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int oldArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int oldSampler0 = 0;
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            oldSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            if (!prepare(w, h)) return false;
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, draw);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneFbo);
            GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_STENCIL_BUFFER_BIT, GL11.GL_NEAREST);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, sceneFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fogFbo);
            GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, width, height, GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_STENCIL_BUFFER_BIT, GL11.GL_NEAREST);
            if (GL11.glGetError() != GL11.GL_NO_ERROR) {
                failed = true;
                PZOLogger.warn("[OnePassFog] Scene depth could not be copied, using stock fog");
                return false;
            }
            GL11.glViewport(0, 0, width, height);
            GL11.glColorMask(true, true, true, true);
            GL11.glClearColor(0f, 0f, 0f, 0f);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);

            fillVertices(rects, count);
            GL20.glUseProgram(program);
            Matrix4f mv = Core.getInstance().modelViewMatrixStack.isEmpty() ? null : Core.getInstance().modelViewMatrixStack.peek();
            Matrix4f pr = Core.getInstance().projectionMatrixStack.isEmpty() ? null : Core.getInstance().projectionMatrixStack.peek();
            if (mv == null || pr == null) MVP.identity();
            else MVP.set(pr).mul(mv);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                GL20.glUniformMatrix4fv(uMvp, false, MVP.get(stack.mallocFloat(16)));
            }
            GL20.glUniform4f(uScreen, v[0], v[1], v[2], 0f);
            GL20.glUniform4f(uTexture, v[4], v[5], v[6], v[7]);
            GL20.glUniform4f(uWorld, v[8], v[9], v[10], v[11]);
            GL20.glUniform4f(uScaling, v[12], v[13], 0f, v[15]);
            GL20.glUniform4f(uColor, v[16], v[17], v[18], v[19]);
            GL20.glUniform4f(uParam, v[20], v[21], v[22], v[23]);
            GL20.glUniform4f(uCamera, v[24], v[25], v[26], 0f);
            GL20.glUniform1i(uNoise, 0);
            GL20.glUniform1f(uPixelScale, SCALE);

            GL11.glBindTexture(GL11.GL_TEXTURE_2D, noiseId);
            mipmaps(noiseId);
            GL33.glBindSampler(0, sampler);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LESS);
            GL11.glDepthMask(false);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glEnable(GL11.GL_BLEND);
            GL14.glBlendEquation(GL14.GL_FUNC_ADD);
            GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vertices.capacity() * 4, GL15.GL_STREAM_DRAW);
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0, vertices);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, count * VERTS);
            GL33.glBindSampler(0, oldSampler0);

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GL11.glViewport(0, 0, w, h);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColorMask(true, true, true, false);
            GL20.glUseProgram(composite);
            GL20.glUniform1f(cScale, SCALE);
            GL20.glUniform1f(cWeight, DEPTH_WEIGHT);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepth);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, fogDepth);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, fogColor);
            GL30.glBindVertexArray(compositeVao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if (!logged) {
                logged = true;
                PZOLogger.info("[OnePassFog] Drawing fog in one pass at quarter size (" + count + " strips, " + width + "x" + height + ")");
            }
            return true;
        } finally {
            GL33.glBindSampler(0, oldSampler0);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GL30.glBindVertexArray(oldVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, oldArray);
            GL11.glPopAttrib();
            GL20.glUseProgram(oldProgram);
            WorldRenderScale.notifyRawProgram(oldProgram);
            ShaderHelper.forgetCurrentlyBound();
            zombie.core.textures.Texture.lastTextureID = -1;
            SpriteRenderer.ringBuffer.restoreVbos = true;
            SpriteRenderer.ringBuffer.restoreBoundTextures = true;
        }
    }

    // Two triangles per strip; the strip's own values are copied to all six corners
    private static void fillVertices(ByteBuffer r, int count) {
        int need = count * VERTS * FLOATS;
        if (vertices == null || vertices.capacity() < need) {
            if (vertices != null) MemoryUtil.memFree(vertices);
            vertices = MemoryUtil.memAllocFloat(Math.max(need, 256 * VERTS * FLOATS));
        }
        vertices.clear();
        for (int i = 0; i < count; i++) {
            int o = i * 60;
            float sx = r.getFloat(o), sy = r.getFloat(o + 4), ex = r.getFloat(o + 8), ey = r.getFloat(o + 12);
            float u0 = r.getFloat(o + 16), v0 = r.getFloat(o + 20), u1 = r.getFloat(o + 24), v1 = r.getFloat(o + 28);
            float d0 = r.getFloat(o + 32), d1 = r.getFloat(o + 36), d2 = r.getFloat(o + 40), d3 = r.getFloat(o + 44);
            float offset = r.getFloat(o + 48), layerAlpha = r.getFloat(o + 52);
            int zLayer = r.getInt(o + 56);
            float rx = (int) sx, ry = (int) sy, rw = (int) (ex - sx), rh = (int) (ey - sy);
            corner(sx, sy, u0, v0, d0, rx, ry, rw, rh, layerAlpha, offset, zLayer);
            corner(ex, sy, u1, v0, d1, rx, ry, rw, rh, layerAlpha, offset, zLayer);
            corner(ex, ey, u1, v1, d2, rx, ry, rw, rh, layerAlpha, offset, zLayer);
            corner(sx, sy, u0, v0, d0, rx, ry, rw, rh, layerAlpha, offset, zLayer);
            corner(ex, ey, u1, v1, d2, rx, ry, rw, rh, layerAlpha, offset, zLayer);
            corner(sx, ey, u0, v1, d3, rx, ry, rw, rh, layerAlpha, offset, zLayer);
        }
        vertices.flip();
    }

    private static void corner(float x, float y, float u, float v, float depth, float rx, float ry, float rw, float rh,
                               float layerAlpha, float offset, float zLayer) {
        vertices.put(x).put(y).put(u).put(v).put(depth).put(rx).put(ry).put(rw).put(rh).put(layerAlpha).put(offset).put(zLayer);
    }

    private static void mipmaps(int noiseId) {
        if (mippedTexture == noiseId) return;
        int wrapS = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S);
        int wrapT = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T);
        int unpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
        // The texture's own filter stays as it was; only my sampler reads the mips
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_WRAP_S, wrapS);
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_WRAP_T, wrapT);
        mippedTexture = noiseId;
    }

    private static boolean prepare(int w, int h) {
        if (program == 0) {
            if (!buildPrograms()) {
                failed = true;
                return false;
            }
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            int stride = FLOATS * 4;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, stride, 0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, stride, 8);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 1, GL11.GL_FLOAT, false, stride, 16);
            GL20.glEnableVertexAttribArray(3);
            GL20.glVertexAttribPointer(3, 4, GL11.GL_FLOAT, false, stride, 20);
            GL20.glEnableVertexAttribArray(4);
            GL20.glVertexAttribPointer(4, 3, GL11.GL_FLOAT, false, stride, 36);
            compositeVao = GL30.glGenVertexArrays();
            sampler = GL33.glGenSamplers();
            fogFbo = GL30.glGenFramebuffers();
            sceneFbo = GL30.glGenFramebuffers();
            fogColor = GL11.glGenTextures();
            fogDepth = GL11.glGenTextures();
            sceneDepth = GL11.glGenTextures();
        }
        int lw = (w + SCALE - 1) / SCALE, lh = (h + SCALE - 1) / SCALE;
        if (w != fullWidth || h != fullHeight) {
            depthTexture(sceneDepth, w, h);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneFbo);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL11.GL_TEXTURE_2D, sceneDepth, 0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            if (!complete("scene depth")) return false;

            GL11.glBindTexture(GL11.GL_TEXTURE_2D, fogColor);
            int unpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            try {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, lw, lh, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
            } finally {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
            }
            nearestClamp();
            depthTexture(fogDepth, lw, lh);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fogFbo);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, fogColor, 0);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL11.GL_TEXTURE_2D, fogDepth, 0);
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
            if (!complete("fog")) return false;
            fullWidth = w;
            fullHeight = h;
            width = lw;
            height = lh;
        }
        return true;
    }

    private static void depthTexture(int id, int w, int h) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        int unpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        try {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH24_STENCIL8, w, h, 0, GL30.GL_DEPTH_STENCIL,
                GL30.GL_UNSIGNED_INT_24_8, (ByteBuffer) null);
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
        }
        nearestClamp();
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
    }

    private static void nearestClamp() {
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
    }

    private static boolean complete(String what) {
        if (GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) == GL30.GL_FRAMEBUFFER_COMPLETE) return true;
        failed = true;
        PZOLogger.warn("[OnePassFog] The " + what + " framebuffer is incomplete, using stock fog");
        return false;
    }

    /** The stock fragment shader with the per-strip uniforms turned into flat inputs; null if it isn't the one I know. */
    static String fragmentSource(String source) {
        if (source == null) return null;
        String s = source;
        // The math header only redeclares built-ins; its bodies live in a unit I don't link
        s = s.replaceAll("(?s)// Include begin #include \"util/math\".*?// Include end\\s+#include \"util/math\"", "");
        s = s.replaceAll("(?m)^\\s*#include\\s+\"util/math\"\\s*$", "");
        if (s.contains("#include")) return null;
        String[][] swaps = {
            {"uniform vec4 screenInfo;", "uniform vec4 PZO_screenInfo;\n#define screenInfo vec4(PZO_screenInfo.xyz, pzoRow.x)"},
            {"uniform vec4 rectangleInfo;", "#define rectangleInfo pzoRect"},
            {"uniform vec4 scalingInfo;", "uniform vec4 PZO_scalingInfo;\n#define scalingInfo vec4(PZO_scalingInfo.xy, pzoRow.z, PZO_scalingInfo.w)"},
            {"uniform vec4 cameraInfo;", "uniform vec4 PZO_cameraInfo;\n#define cameraInfo vec4(PZO_cameraInfo.xyz, pzoRow.y)"},
        };
        for (String[] swap : swaps) {
            if (count(s, swap[0]) != 1) return null;
            s = s.replace(swap[0], swap[1]);
        }
        if (!s.contains("gl_FragDepth = vDepth;") || !s.contains("void main(") || !s.contains("gl_FragCoord")) return null;
        s = s.replace("gl_FragDepth = vDepth;", "");
        if (s.contains("gl_FragDepth")) return null;
        s = s.replace("gl_FragCoord.x", "(gl_FragCoord.x * PZO_FogPixelScale)").replace("gl_FragCoord.y", "(gl_FragCoord.y * PZO_FogPixelScale)");
        int version = s.indexOf("#version");
        if (version < 0) return null;
        int eol = s.indexOf('\n', version);
        if (eol < 0) return null;
        return s.substring(0, eol + 1) + "flat in vec4 pzoRect;\nflat in vec3 pzoRow;\nuniform float PZO_FogPixelScale;\n" + s.substring(eol + 1);
    }

    private static int count(String s, String what) {
        int n = 0;
        for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) n++;
        return n;
    }

    private static String loadSource() {
        String s = capturedSource;
        if (s != null) return s;
        try {
            String path = zombie.ZomboidFileSystem.instance.getString("media/shaders/fog.frag");
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(path)), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean buildPrograms() {
        String frag = fragmentSource(loadSource());
        if (frag == null) {
            PZOLogger.warn("[OnePassFog] fog.frag is not the shader I know (changed by the game or a mod), using stock fog");
            return false;
        }
        String vert = """
            #version 140
            in vec2 aPos;
            in vec2 aUV;
            in float aDepth;
            in vec4 aRect;
            in vec3 aRow;
            uniform mat4 PZO_Mvp;
            out vec4 vColor;
            out vec2 vUV1;
            out float vDepth;
            flat out vec4 pzoRect;
            flat out vec3 pzoRow;
            void main() {
                vec4 p = PZO_Mvp * vec4(aPos, 0.0, 1.0);
                p.z = (aDepth * 2.0 - 1.0) * p.w;
                gl_Position = p;
                vColor = vec4(1.0);
                vUV1 = aUV;
                vDepth = aDepth;
                pzoRect = aRect;
                pzoRow = aRow;
            }
            """;
        program = link(vert, frag, "aPos", "aUV", "aDepth", "aRect", "aRow");
        if (program == 0) return false;
        uMvp = GL20.glGetUniformLocation(program, "PZO_Mvp");
        uScreen = GL20.glGetUniformLocation(program, "PZO_screenInfo");
        uScaling = GL20.glGetUniformLocation(program, "PZO_scalingInfo");
        uCamera = GL20.glGetUniformLocation(program, "PZO_cameraInfo");
        uTexture = GL20.glGetUniformLocation(program, "textureInfo");
        uColor = GL20.glGetUniformLocation(program, "colorInfo");
        uWorld = GL20.glGetUniformLocation(program, "worldOffset");
        uParam = GL20.glGetUniformLocation(program, "paramInfo");
        uNoise = GL20.glGetUniformLocation(program, "NoiseTexture");
        uPixelScale = GL20.glGetUniformLocation(program, "PZO_FogPixelScale");
        if (uMvp < 0 || uPixelScale < 0) {
            PZOLogger.warn("[OnePassFog] Fog program is missing uniforms, using stock fog");
            return false;
        }
        composite = link("""
            #version 140
            void main() {
                vec2 p = vec2(gl_VertexID == 1 ? 4.0 : 0.0, gl_VertexID == 2 ? 4.0 : 0.0);
                gl_Position = vec4(p - 1.0, 0.0, 1.0);
            }
            """, """
            #version 140
            uniform sampler2D fogColor;
            uniform sampler2D fogDepth;
            uniform sampler2D sceneDepth;
            uniform float scale;
            uniform float weight;
            out vec4 result;
            void main() {
                float d = texelFetch(sceneDepth, ivec2(gl_FragCoord.xy), 0).r;
                vec2 f = gl_FragCoord.xy / scale - 0.5;
                ivec2 b = ivec2(floor(f));
                vec2 t = f - vec2(b);
                ivec2 top = textureSize(fogColor, 0) - 1;
                vec4 sum = vec4(0.0);
                float total = 0.0;
                vec4 nearest = vec4(0.0);
                float best = 1e9;
                for (int j = 0; j < 2; j++) {
                    for (int i = 0; i < 2; i++) {
                        ivec2 q = clamp(b + ivec2(i, j), ivec2(0), top);
                        vec4 c = texelFetch(fogColor, q, 0);
                        float dz = abs(texelFetch(fogDepth, q, 0).r - d);
                        float bw = (i == 0 ? 1.0 - t.x : t.x) * (j == 0 ? 1.0 - t.y : t.y);
                        float w = bw / (1.0 + dz * weight);
                        sum += c * w;
                        total += w;
                        if (dz < best) { best = dz; nearest = c; }
                    }
                }
                result = total > 1e-4 ? sum / total : nearest;
            }
            """);
        if (composite == 0) return false;
        GL20.glUseProgram(composite);
        GL20.glUniform1i(GL20.glGetUniformLocation(composite, "fogColor"), 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(composite, "fogDepth"), 1);
        GL20.glUniform1i(GL20.glGetUniformLocation(composite, "sceneDepth"), 2);
        cScale = GL20.glGetUniformLocation(composite, "scale");
        cWeight = GL20.glGetUniformLocation(composite, "weight");
        return true;
    }

    private static int link(String vertSource, String fragSource, String... attributes) {
        int vert = compile(GL20.GL_VERTEX_SHADER, vertSource);
        int frag = compile(GL20.GL_FRAGMENT_SHADER, fragSource);
        int p = 0;
        if (vert != 0 && frag != 0) {
            p = GL20.glCreateProgram();
            GL20.glAttachShader(p, vert);
            GL20.glAttachShader(p, frag);
            for (int i = 0; i < attributes.length; i++) GL20.glBindAttribLocation(p, i, attributes[i]);
            GL20.glLinkProgram(p);
            if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                PZOLogger.warn("[OnePassFog] " + GL20.glGetProgramInfoLog(p));
                GL20.glDeleteProgram(p);
                p = 0;
            }
        }
        if (vert != 0) GL20.glDeleteShader(vert);
        if (frag != 0) GL20.glDeleteShader(frag);
        return p;
    }

    private static int compile(int type, String source) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_FALSE) return shader;
        PZOLogger.warn("[OnePassFog] " + GL20.glGetShaderInfoLog(shader));
        GL20.glDeleteShader(shader);
        return 0;
    }
}
