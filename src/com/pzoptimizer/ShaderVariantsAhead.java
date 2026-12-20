package com.pzoptimizer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * The last part of a shader's compile, done on the loading screen (part of JVM_ShaderWarmup).
 *
 * AMD's driver finishes a linked program at its first draw, and again for every new mix of vertex layout, alpha test,
 * blending on or off, colour mask and target format. With PZO Enhancements' patches the character shader takes half a
 * second each time, and a first launch met about 17 of those mixes in its first half minute of play. I draw one empty
 * triangle with each mix the game uses (recorded in game with ColdShaderTrace), so they're built while the loading
 * screen waits. Later launches find them in the driver's cache and in the stored binary, and this takes a few ms.
 *
 * The triangle has no area and the target is my own, except for the one mix that goes to the window. A mix that's
 * missing here only costs what it did before.
 */
final class ShaderVariantsAhead {
    private static final boolean off = "false".equals(System.getProperty("pzo.shaderVariants"));

    // Targets: the world's (depth + stencil), one with depth only (corpse atlas, chunk textures, item icons), the window
    private static final int WORLD = 0, DEPTH_ONLY = 1, WINDOW = 2;
    private static final int GREATER = GL11C.GL_GREATER, ALWAYS = GL11C.GL_ALWAYS, NO_ALPHA = 0;

    // Attribute arrays as {index, floats (0 = 4 bytes), offset, stride}
    private static final int[][] SKIN = {{0, 3, 0, 64}, {1, 3, 12, 64}, {2, 4, 24, 64}, {3, 4, 40, 64}, {4, 2, 56, 64}};
    private static final int[][] SKIN_UV2 = {{0, 3, 0, 72}, {1, 3, 12, 72}, {2, 4, 24, 72}, {3, 4, 40, 72}, {4, 2, 56, 72}, {5, 2, 64, 72}};
    private static final int[][] RIGID = {{0, 3, 0, 32}, {1, 3, 12, 32}, {2, 2, 24, 32}};
    private static final int[][] SPRITE = {{0, 2, 0, 36}, {1, 2, 8, 36}, {2, 0, 16, 36}, {3, 2, 20, 36}, {4, 2, 28, 36}};
    private static final int[][] VBO_UV = {{0, 3, 0, 36}, {1, 2, 12, 36}, {2, 4, 20, 36}};
    private static final int[][] PUDDLE = {{0, 3, 0, 36}, {1, 4, 12, 36}, {2, 2, 28, 36}, {3, 2, 20, 36}, {4, 2, 28, 36}};
    // The game leaves arrays it no longer needs switched on, and those count as well
    private static final int[][] LEFT_SPRITE = {{3, 2, 20, 36}, {4, 2, 28, 36}};
    private static final int[][] LEFT_SKIN = {{4, 2, 56, 64}};
    private static final int[][] LEFT_UV2 = {{5, 2, 64, 72}};
    private static final int[][] LEFT_SKIN_UV2 = {{4, 2, 56, 64}, {5, 2, 64, 72}};

    /** One mix. shared: the arrays come from one buffer binding, as in Ahri's vertex arrays. */
    private record Mix(String program, int target, int alpha, boolean blend, boolean colour, boolean shared, int[][] layout, int[][] left) {}

    private static final List<Mix> MIXES = new ArrayList<>();

    private static void mix(String program, int target, int alpha, int[][] layout, int[][] left) {
        MIXES.add(new Mix(program, target, alpha, true, true, false, layout, left));
    }

    static {
        for (int target : new int[] {WORLD, DEPTH_ONLY}) {
            mix("basicEffect|0|0", target, GREATER, SKIN, null);
            mix("basicEffect|0|0", target, GREATER, SKIN, LEFT_UV2);
            mix("basicEffect|0|0", target, GREATER, SKIN_UV2, null);
            mix("basicEffect|1|0", target, GREATER, RIGID, LEFT_SPRITE);
            mix("basicEffect|1|0", target, GREATER, RIGID, LEFT_SKIN_UV2);
        }
        mix("basicEffect|1|0", WORLD, GREATER, RIGID, LEFT_SKIN);
        mix("basicEffect|1|0", WORLD, ALWAYS, RIGID, LEFT_SPRITE);
        mix("basicEffect|1|0", DEPTH_ONLY, NO_ALPHA, RIGID, LEFT_SPRITE);
        MIXES.add(new Mix("basicEffect|1|0", DEPTH_ONLY, GREATER, true, false, false, RIGID, LEFT_SPRITE));
        MIXES.add(new Mix("ahri|1", WORLD, GREATER, true, true, true, RIGID, null));
        MIXES.add(new Mix("ahri|0", WORLD, GREATER, true, true, true, SKIN, null));
        // Ahri never reads the second uv set
        MIXES.add(new Mix("ahri|0", WORLD, GREATER, true, true, true, java.util.Arrays.copyOf(SKIN_UV2, 5), null));
        mix("chunkShader", WORLD, GREATER, SPRITE, null);
        MIXES.add(new Mix("screen", WINDOW, GREATER, false, true, false, SPRITE, null));
        MIXES.add(new Mix("screen", WORLD, NO_ALPHA, false, true, false, VBO_UV, null));
        mix("tileWithDepth", WORLD, GREATER, SPRITE, null);
        mix("tileWithDepth", DEPTH_ONLY, GREATER, SPRITE, null);
        mix("seamFix2", DEPTH_ONLY, GREATER, SPRITE, null);
        MIXES.add(new Mix("seamFix2", DEPTH_ONLY, GREATER, true, false, false, SPRITE, null));
        mix("puddles_hq", WORLD, ALWAYS, PUDDLE, null);
        mix("puddles_hq", WORLD, GREATER, PUDDLE, null);
    }

    private static int vertices, indices, world, depthOnly;
    private static boolean failed;
    // program id + mix: a program that was linked again has a new id or comes back through forget()
    private static final Set<Long> drawn = new HashSet<>();
    private static final Set<Integer> slow = new HashSet<>();
    private static int made;
    private static double totalMs;

    private ShaderVariantsAhead() {}

    static int count() {
        return off ? 0 : MIXES.size();
    }

    /** Render thread. True when something had to be compiled, so the caller ends its slice. */
    static boolean draw(int index) {
        if (off || failed || !GL.getCapabilities().OpenGL45 || PersistentSpriteVbo.intelIntegrated()) return false;
        Mix mix = MIXES.get(index);
        int program = program(mix.program);
        if (program == 0 || !drawn.add((long) program << 8 | index)) return false;
        try {
            double ms = draw(program, mix);
            totalMs += ms;
            made++;
            if (ms > 20) {
                slow.add(program);
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            failed = true;
            PZOLogger.warn("[ShaderVariants] stopped: " + error);
        }
        return false;
    }

    /** Render thread, after the last one: stores the binaries again, now with the finished parts in them. */
    static void finish() {
        if (made == 0) return;
        int stored = 0;
        for (int program : slow) if (ShaderCache.storeAgain(program)) stored++;
        PZOLogger.info(String.format("[ShaderVariants] %d draw setups ready in %.0f ms, %d program(s) stored again", made, totalMs, stored));
        slow.clear();
        made = 0;
        totalMs = 0;
        GL15C.glDeleteBuffers(vertices);
        GL15C.glDeleteBuffers(indices);
        GL30C.glDeleteFramebuffers(world);
        GL30C.glDeleteFramebuffers(depthOnly);
        GL11C.glDeleteTextures(colours);
        GL30C.glDeleteRenderbuffers(depths);
        vertices = 0;
    }

    private static int program(String name) {
        if (name.startsWith("ahri|")) return AhriOpaqueModelPass.copyFor(name.endsWith("1"));
        String key = name.indexOf('|') < 0 ? name + "|0|0" : name;
        zombie.core.opengl.ShaderProgram p = ShaderWarmup.made(key);
        return p == null || !p.isCompiled() ? 0 : p.getShaderID();
    }

    private static final int[] colours = new int[2], depths = new int[2];

    private static void allocate() {
        if (vertices != 0) return;
        vertices = GL15C.glGenBuffers();
        indices = GL15C.glGenBuffers();
        world = target(0, GL30C.GL_DEPTH24_STENCIL8, GL30C.GL_DEPTH_STENCIL_ATTACHMENT);
        depthOnly = target(1, org.lwjgl.opengl.GL14C.GL_DEPTH_COMPONENT24, GL30C.GL_DEPTH_ATTACHMENT);
    }

    private static int target(int i, int depthFormat, int attachment) {
        int colour = colours[i] = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, colour);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA, 16, 16, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        int depth = depths[i] = GL30C.glGenRenderbuffers();
        GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, depth);
        GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, depthFormat, 16, 16);
        int fbo = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, colour, 0);
        GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, attachment, GL30C.GL_RENDERBUFFER, depth);
        return fbo;
    }

    private static double draw(int program, Mix mix) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        int drawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING), readFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int renderbuffer = GL11C.glGetInteger(GL30C.GL_RENDERBUFFER_BINDING), texture = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int vao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING), used = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int arrayBuffer = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        int array = GL30C.glGenVertexArrays();
        try {
            allocate();
            GL30C.glBindVertexArray(array);
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, indices);
            GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, new int[] {0, 1, 2}, GL15C.GL_STATIC_DRAW);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vertices);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, new float[64], GL15C.GL_STATIC_DRAW);
            arrays(array, mix.layout, mix.shared);
            if (mix.left != null) arrays(array, mix.left, false);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, mix.target == WINDOW ? 0 : mix.target == WORLD ? world : depthOnly);
            set(GL11.GL_ALPHA_TEST, mix.alpha != NO_ALPHA);
            GL11.glAlphaFunc(mix.alpha == NO_ALPHA ? ALWAYS : mix.alpha, .01f);
            set(GL11C.GL_BLEND, mix.blend);
            GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            GL11C.glColorMask(mix.colour, mix.colour, mix.colour, mix.colour);
            // Nothing may reach the window, whatever a vertex shader makes of empty vertices
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
            GL11C.glScissor(0, 0, 0, 0);
            GL11C.glDepthMask(false);
            GL20C.glUseProgram(program);
            long start = System.nanoTime();
            GL11C.glDrawElements(GL11C.GL_TRIANGLES, 3, GL11C.GL_UNSIGNED_INT, 0L);
            // The driver compiles on its own thread; waiting here keeps it on the loading screen
            GL11C.glFinish();
            return (System.nanoTime() - start) / 1e6;
        } finally {
            GL20C.glUseProgram(used);
            GL30C.glBindVertexArray(vao);
            GL30C.glDeleteVertexArrays(array);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, arrayBuffer);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, readFbo);
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, renderbuffer);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
            GL11.glPopAttrib();
            for (int i = 0; i < 16 && GL11C.glGetError() != GL11C.GL_NO_ERROR; i++) {}
        }
    }

    private static void set(int capability, boolean on) {
        if (on) GL11C.glEnable(capability);
        else GL11C.glDisable(capability);
    }

    private static void arrays(int array, int[][] layout, boolean shared) {
        for (int[] a : layout) {
            int size = a[1] == 0 ? 4 : a[1], type = a[1] == 0 ? GL11C.GL_UNSIGNED_BYTE : GL11C.GL_FLOAT;
            if (shared) {
                org.lwjgl.opengl.GL45C.glVertexArrayAttribFormat(array, a[0], size, type, false, a[2]);
                org.lwjgl.opengl.GL45C.glVertexArrayAttribBinding(array, a[0], 0);
                org.lwjgl.opengl.GL45C.glVertexArrayVertexBuffer(array, 0, vertices, 0, a[3]);
            } else {
                GL20C.glVertexAttribPointer(a[0], size, type, a[1] == 0, a[3], a[2]);
            }
            GL20C.glEnableVertexAttribArray(a[0]);
        }
    }
}
