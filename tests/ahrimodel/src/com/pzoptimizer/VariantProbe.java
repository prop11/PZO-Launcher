package com.pzoptimizer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.opengl.*;

/** With -Dpzo.variants=true: which GL state makes the driver build the PZOE character shader again, and for how long. */
final class VariantProbe {
    private static int array, vertices, indices, texture;

    static void run() throws Exception {
        int source = PzoeSkinProbe.link("basicEffect.vert", true, new ArrayList<>());
        int[] stages = new int[8], n = new int[1];
        GL20C.glGetAttachedShaders(source, n, stages);
        int[] types = new int[n[0]];
        String[] text = new String[n[0]];
        for (int i = 0; i < n[0]; i++) {
            types[i] = GL20C.glGetShaderi(stages[i], GL20C.GL_SHADER_TYPE);
            text[i] = GL20C.glGetShaderSource(stages[i]);
        }
        vertices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(vertices, new float[64], GL15C.GL_STATIC_DRAW);
        indices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(indices, new int[] {0, 1, 2}, GL15C.GL_STATIC_DRAW);
        int rgba = fbo(GL11C.GL_RGBA8, false), depthTex = fbo(GL11C.GL_RGBA8, true), half = fbo(GL30C.GL_RGBA16F, false);
        Map<String, Runnable> changes = new LinkedHashMap<>();
        changes.put("same again", () -> {});
        changes.put("cull FRONT", () -> GL11.glCullFace(GL11.GL_FRONT));
        changes.put("front face CW", () -> GL11.glFrontFace(GL11.GL_CW));
        changes.put("cull FRONT + CW", () -> { GL11.glCullFace(GL11.GL_FRONT); GL11.glFrontFace(GL11.GL_CW); });
        changes.put("GL_RGBA target", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGBA, GL30C.GL_DEPTH24_STENCIL8)));
        changes.put("depth32f stencil8", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGBA8, GL30C.GL_DEPTH32F_STENCIL8)));
        changes.put("depth 24 only", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGBA8, GL14.GL_DEPTH_COMPONENT24)));
        changes.put("depth 16", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGBA8, GL14.GL_DEPTH_COMPONENT16)));
        changes.put("no depth", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGBA8, 0)));
        changes.put("sRGB target", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL21.GL_SRGB8_ALPHA8, GL30C.GL_DEPTH24_STENCIL8)));
        changes.put("RGB8 target", () -> GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, gameFbo(GL11C.GL_RGB8, GL30C.GL_DEPTH24_STENCIL8)));
        changes.put("blend sep + stencil off", () -> { GL14.glBlendFuncSeparate(0x302, 0x303, 1, 0x303); GL11.glDisable(GL11.GL_STENCIL_TEST); });
        changes.put("stale array on 5", () -> {
            GL45C.glVertexArrayAttribFormat(array, 5, 2, GL11C.GL_FLOAT, false, 64);
            GL45C.glVertexArrayAttribBinding(array, 5, 1);
            GL45C.glVertexArrayVertexBuffer(array, 1, vertices, 0, 72);
            GL45C.glEnableVertexArrayAttrib(array, 5);
        });
        changes.put("viewport offset", () -> GL11.glViewport(3, 5, 1000, 700));
        changes.put("point smooth, line width", () -> GL11.glLineWidth(3f));
        changes.put("uniform int changed", () -> {
            int p = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
            GL20C.glUniform1i(GL20C.glGetUniformLocation(p, "pzoZombiePaletteBase"), 5);
            GL20C.glUniform1f(GL20C.glGetUniformLocation(p, "Alpha"), 0f);
        });
        changes.put("cubemap on unit 5", () -> {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
            GL11.glEnable(GL13.GL_TEXTURE_CUBE_MAP);
        });
        for (var e : changes.entrySet()) {
            int program = fresh(types, text);
            double first = time(program, rgba, () -> {}), again = time(program, rgba, e.getValue());
            double back = time(program, rgba, () -> {});
            System.out.printf("VARIANT %-28s first %4.0f ms, changed %4.0f ms, back %4.0f ms%n", e.getKey(), first, again, back);
            GL20C.glDeleteProgram(program);
        }
        // Does the binary carry the finished variant to another program?
        int one = fresh(types, text);
        double before = time(one, rgba, () -> {});
        int[] len = new int[1], format = new int[1];
        GL41C.glProgramParameteri(one, GL41C.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, 1);
        var data = org.lwjgl.system.MemoryUtil.memAlloc(GL20C.glGetProgrami(one, GL41C.GL_PROGRAM_BINARY_LENGTH));
        GL41C.glGetProgramBinary(one, len, format, data);
        int two = GL20C.glCreateProgram();
        GL41C.glProgramBinary(two, format[0], data);
        System.out.printf("VARIANT binary: made %.0f ms, loaded program's first draw %.0f ms%n", before, time(two, rgba, () -> {}));
        GL20C.glDeleteProgram(one);
        GL20C.glDeleteProgram(two);
        GL20C.glDeleteProgram(source);
    }

    private static int salt;
    private static boolean arrays;

    private static int fresh(int[] types, String[] text) {
        int p = GL20C.glCreateProgram();
        String unique = Long.toHexString(System.nanoTime()) + "_" + salt++;
        for (int i = 0; i < types.length; i++) {
            int s = GL20C.glCreateShader(types[i]);
            GL20C.glShaderSource(s, text[i] + "\nfloat salt" + unique + "_" + i + "() { return 1.0; }\n");
            GL20C.glCompileShader(s);
            GL20C.glAttachShader(p, s);
            GL20C.glDeleteShader(s);
        }
        GL20C.glLinkProgram(p);
        OpaqueProbe.require(GL20C.glGetProgrami(p, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(p));
        return p;
    }

    private static double time(int program, int fbo, Runnable change) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        int was = GL11C.glGetInteger(GL30C.GL_FRAMEBUFFER_BINDING), vao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int used = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL11.glEnable(GL11.GL_ALPHA_TEST);
        GL11.glAlphaFunc(GL11.GL_GREATER, .01f);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(0x302, 0x303);
        GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glEnable(GL11.GL_STENCIL_TEST);
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        GL20C.glUseProgram(program);
        layout(new int[] {3, 3, 4, 4, 2});
        change.run();
        GL11C.glFinish();
        long t = System.nanoTime();
        if (arrays) GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        else GL11C.glDrawElements(GL11C.GL_TRIANGLES, 3, GL11C.GL_UNSIGNED_INT, 0);
        arrays = false;
        GL11C.glFinish();
        double ms = (System.nanoTime() - t) / 1e6;
        GL20C.glUseProgram(used);
        GL30C.glBindVertexArray(vao);
        GL45C.glDeleteVertexArrays(array);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, was);
        GL11.glPopAttrib();
        return ms;
    }

    private static void layout(int[] sizes) {
        if (array != 0) GL45C.glDeleteVertexArrays(array);
        array = GL45C.glCreateVertexArrays();
        int[] offsets = {0, 12, 32, 48, 24};
        for (int i = 0; i < 5; i++) {
            if (sizes[i] == 0) continue;
            GL45C.glVertexArrayAttribFormat(array, i, sizes[i], GL11C.GL_FLOAT, false, offsets[i]);
            GL45C.glVertexArrayAttribBinding(array, i, 0);
            GL45C.glEnableVertexArrayAttrib(array, i);
        }
        GL45C.glVertexArrayVertexBuffer(array, 0, vertices, 0, 64);
        GL45C.glVertexArrayElementBuffer(array, indices);
        GL30C.glBindVertexArray(array);
    }

    private static int gameFbo(int color, int depth) {
        int f = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, f);
        int c = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, c);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, color, 16, 16, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, 0L);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, c, 0);
        if (depth != 0) {
            int d = GL30C.glGenRenderbuffers();
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, d);
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, depth, 16, 16);
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, depth == GL30C.GL_DEPTH24_STENCIL8 || depth == GL30C.GL_DEPTH32F_STENCIL8
                ? GL30C.GL_DEPTH_STENCIL_ATTACHMENT : GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_RENDERBUFFER, d);
        }
        return f;
    }

    private static int fbo(int format, boolean depthTexture) {
        int f = GL45C.glCreateFramebuffers(), c = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
        GL45C.glTextureStorage2D(c, 1, format, 16, 16);
        GL45C.glNamedFramebufferTexture(f, GL30C.GL_COLOR_ATTACHMENT0, c, 0);
        if (depthTexture) {
            int d = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
            GL45C.glTextureStorage2D(d, 1, GL30C.GL_DEPTH24_STENCIL8, 16, 16);
            GL45C.glNamedFramebufferTexture(f, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, d, 0);
        } else {
            int d = GL45C.glCreateRenderbuffers();
            GL45C.glNamedRenderbufferStorage(d, GL30C.GL_DEPTH24_STENCIL8, 16, 16);
            GL45C.glNamedFramebufferRenderbuffer(f, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, GL30C.GL_RENDERBUFFER, d);
        }
        return f;
    }
}
