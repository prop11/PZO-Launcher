package com.pzoptimizer;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjglx.opengl.Display;
import zombie.core.Core;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.core.textures.TextureFBO;

/**
 * Keeps the finished world image and everything drawn over it (cursor, reticle, text, UI) apart until the frame is
 * shown. Frame generation moves the world image and lays the same UI over it, so the UI never smears.
 *
 * Per frame: once the world is on the back buffer, with its weather and night shader applied, it's copied into a short
 * history. The rest of the frame draws into a see-through layer. The layer goes over the world right before the swap,
 * which gives the picture the game would have drawn.
 *
 * Only installed when the launch asks for it (AhriCompositionPatch.ON), so normal play has none of this.
 */
public final class AhriComposition {
    static final int HISTORY = 3;
    // The render states hold three frames, one more can be in the game's hands
    private static final Scene[] scenes = {new Scene(), new Scene(), new Scene(), new Scene()};
    private static final int[] historyFbo = new int[HISTORY], historyTexture = new int[HISTORY];
    private static final AhriFrame[] history = {new AhriFrame(), new AhriFrame(), new AhriFrame()};
    private static final float[] CLEAR_ZERO = {0f, 0f, 0f, 0f};
    private static long queued;
    private static int newest = -1, filled;
    private static int layerFbo, layerTexture, layerDepth, width, height;
    private static int program, vao;
    private static boolean layerOpen, sceneReady, announced;
    private static volatile boolean failed;
    static volatile long composed, skipped;

    private AhriComposition() {}

    static boolean failed() {
        return failed;
    }

    /** Game thread, from MultiTextureFBO2.render: the world is queued and the cursor comes next. */
    public static void worldDone() {
        if (failed || AhriBenchSwitches.stockComposition || ViewpointStanddownGovernor.ownViewNow()) return;
        Scene scene = scenes[(int) (queued % scenes.length)];
        scene.frame.capture(++queued);
        SpriteRenderer.instance.drawGeneric(scene);
    }

    private static final class Scene extends TextureDraw.GenericDrawer {
        final AhriFrame frame = new AhriFrame();

        @Override
        public void render() {
            if (failed) return;
            try {
                openLayer(frame);
            } catch (RuntimeException | LinkageError error) {
                fail(error);
            }
        }
    }

    static void openLayer(AhriFrame frame) {
        int w = Display.getFramebufferWidth(), h = Display.getFramebufferHeight();
        Core core = Core.getInstance();
        // The game must be drawing straight to a window of its own size
        if (layerOpen || TextureFBO.lastID != 0 || w <= 0 || h <= 0 || w != core.getScreenWidth() || h != core.getScreenHeight()) {
            skipped++;
            filled = 0;
            return;
        }
        ensureTargets(w, h);
        int slot = (newest + 1) % HISTORY;
        GL11.glPushAttrib(GL11.GL_SCISSOR_BIT | GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT
            | GL11.GL_STENCIL_BUFFER_BIT);
        try {
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, 0);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, historyFbo[slot]);
            // A screenshot leaves the front buffer selected for reads
            int read = GL11C.glGetInteger(GL11C.GL_READ_BUFFER);
            if (read != GL11C.GL_BACK) GL11C.glReadBuffer(GL11C.GL_BACK);
            GL30C.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11C.GL_COLOR_BUFFER_BIT, GL11C.GL_NEAREST);
            if (read != GL11C.GL_BACK) GL11C.glReadBuffer(read);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, layerFbo);
            GL11C.glColorMask(true, true, true, true);
            GL11C.glDepthMask(true);
            GL11C.glStencilMask(0xff);
            GL30C.glClearBufferfv(GL11C.GL_COLOR, 0, CLEAR_ZERO);
            GL30C.glClearBufferfi(GL30C.GL_DEPTH_STENCIL, 0, 1f, 0);
        } finally {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GL11.glPopAttrib();
        }
        // After the pop: it also puts back the window's draw buffer, which the layer doesn't have
        bind(layerFbo);
        history[slot].copyFrom(frame);
        newest = slot;
        filled = Math.min(filled + 1, HISTORY);
        layerOpen = true;
        AhriBlend.begin();
        if (!announced) {
            announced = true;
            PZOLogger.info("[Ahri] World and UI composed apart at " + w + "x" + h);
        }
    }

    // The game's own binding stack has to know, or the next endDrawing goes back to the window
    private static void bind(int fbo) {
        WorldRenderScale.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        TextureFBO.lastID = fbo;
    }

    /** Render thread, every frame right before the swap. */
    static void beforeSwap() {
        sceneReady = false;
        if (!layerOpen) return;
        try {
            layerOpen = false;
            AhriBlend.end();
            bind(0);
            sceneReady = true;
            drawLayer();
            composed++;
            AhriFrameCapture.frame();
        } catch (RuntimeException | LinkageError error) {
            fail(error);
        }
    }

    /** Lays the UI over whatever world image is on the back buffer. Used again for every generated frame. */
    static void drawLayer() {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        int boundVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        try {
            fullScreen();
            GL11C.glEnable(GL11C.GL_BLEND);
            GL14C.glBlendEquation(GL14C.GL_FUNC_ADD);
            GL11C.glBlendFunc(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            GL20C.glUseProgram(program);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, layerTexture);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        } finally {
            GL30C.glBindVertexArray(boundVao);
            GL11.glPopAttrib();
            forgetState();
        }
    }

    static void fullScreen() {
        GL11C.glViewport(0, 0, width, height);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glDisable(GL11C.GL_BLEND);
        GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11C.glColorMask(true, true, true, true);
        GL30C.glBindVertexArray(vao);
    }

    // The game remembers what it bound last and would skip binding it again
    static void forgetState() {
        ShaderHelper.forgetCurrentlyBound();
        // The next frame's UI starts drawing without picking a shader and expects this one
        ShaderHelper.glUseProgramObjectARB(0);
        WorldRenderScale.notifyRawProgram(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM));
        Texture.lastTextureID = -1;
        SpriteRenderer.ringBuffer.restoreBoundTextures = true;
        SpriteRenderer.ringBuffer.restoreVbos = true;
        GLStateRenderThread.restore();
    }

    /** World images so far, newest first (age 0). Only valid between beforeSwap and the next frame. */
    static int texture(int age) {
        return historyTexture[Math.floorMod(newest - age, HISTORY)];
    }

    /** The number the frame being built will get. Game thread. */
    static long nextNumber() {
        return queued + 1;
    }

    static AhriFrame frame(int age) {
        return history[Math.floorMod(newest - age, HISTORY)];
    }

    /** True when this frame's world and UI are apart and the last count frames can be used together. */
    static boolean ready(int count) {
        if (!sceneReady || filled < count) return false;
        for (int age = 1; age < count; age++) {
            if (frame(age).number != frame(0).number - age || !frame(0).sameViews(frame(age))) return false;
        }
        return true;
    }

    static int width() {
        return width;
    }

    static int height() {
        return height;
    }

    private static void ensureTargets(int w, int h) {
        if (width == w && height == h) return;
        if (!GL.getCapabilities().OpenGL33) throw new IllegalStateException("OpenGL 3.3 is required");
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        if (GL11C.glGetInteger(GL13C.GL_SAMPLES) != 0) throw new IllegalStateException("the window has multisampling on");
        if (program == 0) createProgram();
        deleteTargets();
        try {
            for (int i = 0; i < HISTORY; i++) {
                historyTexture[i] = colorTexture(w, h);
                historyFbo[i] = target(historyTexture[i], 0);
            }
            layerTexture = colorTexture(w, h);
            layerDepth = GL30C.glGenRenderbuffers();
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, layerDepth);
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL30C.GL_DEPTH24_STENCIL8, w, h);
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, 0);
            layerFbo = target(layerTexture, layerDepth);
        } finally {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        }
        width = w;
        height = h;
        newest = -1;
        filled = 0;
    }

    static int colorTexture(int w, int h) {
        int id = GL11C.glGenTextures();
        int before = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, w, h, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, 0x812F /* CLAMP_TO_EDGE */);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, 0x812F);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, before);
        return id;
    }

    static int target(int texture, int depth) {
        int fbo = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, texture, 0);
        if (depth != 0) {
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, GL30C.GL_RENDERBUFFER, depth);
        }
        int status = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER);
        if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            GL30C.glDeleteFramebuffers(fbo);
            throw new IllegalStateException("render target incomplete: 0x" + Integer.toHexString(status));
        }
        return fbo;
    }

    private static void deleteTargets() {
        for (int i = 0; i < HISTORY; i++) {
            if (historyFbo[i] != 0) GL30C.glDeleteFramebuffers(historyFbo[i]);
            if (historyTexture[i] != 0) GL11C.glDeleteTextures(historyTexture[i]);
            historyFbo[i] = historyTexture[i] = 0;
        }
        if (layerFbo != 0) GL30C.glDeleteFramebuffers(layerFbo);
        if (layerTexture != 0) GL11C.glDeleteTextures(layerTexture);
        if (layerDepth != 0) GL30C.glDeleteRenderbuffers(layerDepth);
        layerFbo = layerTexture = layerDepth = 0;
        width = height = 0;
    }

    static final String FULL_SCREEN = """
        #version 330 core
        void main() {
            gl_Position = vec4(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0, 0.0, 1.0);
        }
        """;

    private static void createProgram() {
        int vertex = compile(GL20C.GL_VERTEX_SHADER, FULL_SCREEN);
        program = link(vertex, """
            #version 330 core
            uniform sampler2D Layer;
            out vec4 color;
            void main() {
                color = texelFetch(Layer, ivec2(gl_FragCoord.xy), 0);
            }
            """);
        GL20C.glDeleteShader(vertex);
        vao = GL30C.glGenVertexArrays();
    }

    static int link(int vertex, String fragmentSource) {
        int fragment = compile(GL20C.GL_FRAGMENT_SHADER, fragmentSource);
        int id = GL20C.glCreateProgram();
        GL20C.glAttachShader(id, vertex);
        GL20C.glAttachShader(id, fragment);
        GL20C.glLinkProgram(id);
        GL20C.glDeleteShader(fragment);
        if (GL20C.glGetProgrami(id, GL20C.GL_LINK_STATUS) == 0) {
            String log = GL20C.glGetProgramInfoLog(id);
            GL20C.glDeleteProgram(id);
            throw new IllegalStateException("program link failed: " + log);
        }
        return id;
    }

    static int compile(int type, String source) {
        int id = GL20C.glCreateShader(type);
        GL20C.glShaderSource(id, source);
        GL20C.glCompileShader(id);
        if (GL20C.glGetShaderi(id, GL20C.GL_COMPILE_STATUS) == 0) {
            String log = GL20C.glGetShaderInfoLog(id);
            GL20C.glDeleteShader(id);
            throw new IllegalStateException("shader compile failed: " + log);
        }
        return id;
    }

    // Turns itself off and hands the window back. The frame it happens in may lose its UI.
    static void fail(Throwable error) {
        if (failed) return;
        failed = true;
        layerOpen = sceneReady = false;
        PZOLogger.warn("[Ahri] World and UI composition off for this session: " + error);
        try {
            AhriBlend.end();
            if (TextureFBO.lastID == layerFbo) bind(0);
            deleteTargets();
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    static String diagnosticJson() {
        return "{\"composed\": " + composed + ", \"skipped\": " + skipped + ", \"failed\": " + failed + "}";
    }
}
