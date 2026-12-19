package com.pzoptimizer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;

/**
 * Skinned meshes through Ahri's copy of the PZOE-patched character program, against the same draw through the
 * patched program itself. Runs while AdapterProbe's PZOE patches are committed.
 */
final class PzoeSkinProbe {
    private static final float[] AMBIENT = {.55f, .45f, .35f};
    private static final float[] TINT = {.9f, .8f, .7f};

    static void check(AhriOpaqueMeshRenderer renderer, Extension extension, OpaqueProbe.Image tex, int indices,
                      ModelInstanceRenderData wet, ModelInstanceRenderData dry) throws Exception {
        OpaqueProbe.require(ShaderPatchHost.ahriModelMaterial() == ShaderPatchHost.AhriModelMaterial.PZOE
            && ShaderPatchHost.ahriSkinnedMaterial() == ShaderPatchHost.AhriModelMaterial.PZOE,
            "PZOE skinned patches not accepted for Ahri");
        int vertices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(vertices, new float[] {
            -.32f,-.5f,0, 0,0,1, 0,0, .25f,.75f,0,0, 0,1,0,0,
             .32f,-.5f,0, 0,0,1, 1,0, .25f,.75f,0,0, 0,1,0,0,
               0,.55f,0, 0,0,1, .5f,1, .25f,.75f,0,0, 0,1,0,0
        }, GL15C.GL_STATIC_DRAW);
        try (var mem = MemoryStack.stackPush()) {
            var palette = mem.mallocFloat(32);
            new Matrix4f().translation(.2f,0,0).transpose().get(0,palette);
            new Matrix4f().translation(.6f,0,0).transpose().get(16,palette);
            for (boolean rewritten : new boolean[] {false, true}) {
                var applied = new ArrayList<String>();
                int source = link("basicEffect.vert", rewritten, applied);
                OpaqueProbe.require(applied.containsAll(List.of("PZOE_GoreVBody", "PZOE_SnowCharsVSkin", "PZOE_ModelLookVSkin")),
                    "skinned-only PZOE patches did not apply: " + applied);
                byte[] dryPixels = null;
                var copy = new AhriPzoeModelProgram(source, extension);
                try {
                    OpaqueProbe.require(copy.skinned(), "skinned PZOE copy has no MatrixPalette");
                    for (var data : List.of(dry, wet)) {
                        var draw = new AhriOpaqueMeshRenderer.Draw().set(vertices, indices, 3, 64, 0, 12, 24, tex,
                            new Matrix4f(), 1f, .35f, 0, 1, 1, AMBIENT[0], AMBIENT[1], AMBIENT[2], TINT[0], TINT[1], TINT[2], data);
                        draw.skin(draw.skinStorage().set(32, 48, palette));
                        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
                        OpaqueProbe.draw(renderer, List.of(draw), new Matrix4f(), new float[30], 0, 1f, copy);
                        byte[] ahri = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
                        byte[] ahriDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);
                        OpaqueProbe.require(OpaqueProbe.pixel(48,32) != 0 && OpaqueProbe.pixel(16,32) == 0,
                            "skinned PZOE draw was not moved by its bones");
                        reference(source, extension, vertices, indices, tex, palette, data, mem);
                        OpaqueProbe.require(Arrays.equals(ahri, read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE)),
                            "Ahri skinned PZOE color differs" + (rewritten ? " with the zombie palette rewrite" : ""));
                        OpaqueProbe.require(Arrays.equals(ahriDepth, read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT)),
                            "Ahri skinned PZOE depth differs" + (rewritten ? " with the zombie palette rewrite" : ""));
                        if (data == dry) dryPixels = ahri;
                        else OpaqueProbe.require(!Arrays.equals(dryPixels, ahri), "wet material had no effect on a skinned mesh");
                    }
                } finally {
                    copy.close();
                    GL20C.glDeleteProgram(source);
                }
            }
        } finally {
            GL15C.glDeleteBuffers(vertices);
        }
        programCache(extension);
        OpaqueProbe.require(GL11C.glGetError() == GL11C.GL_NO_ERROR, "skinned PZOE OpenGL error");
        System.out.println("PASS: skinned PZOE materials (wet and dry, with and without the zombie palette rewrite) "
            + "match the patched game program in color and depth; static and skinned copies stay cached");
    }

    /** Alternating static and skinned sources must reuse their linked copies, not relink. */
    private static void programCache(Extension extension) throws Exception {
        int staticSource = link("basicEffect_static.vert", false, new ArrayList<>());
        int skinnedSource = link("basicEffect.vert", false, new ArrayList<>());
        Class<?> sourceType = Class.forName("com.pzoptimizer.AhriOpaqueModelPass$Source");
        Constructor<?> make = sourceType.getDeclaredConstructor(int.class, boolean.class);
        make.setAccessible(true);
        Method prepare = AhriOpaqueModelPass.class.getDeclaredMethod("prepareCompatibility", sourceType, Extension.class);
        prepare.setAccessible(true);
        Method close = AhriOpaqueModelPass.class.getDeclaredMethod("closeCompatibility");
        close.setAccessible(true);
        var active = AhriOpaqueModelPass.class.getDeclaredField("compatibilityProgram");
        active.setAccessible(true);
        Object a = make.newInstance(staticSource, true), b = make.newInstance(skinnedSource, true);
        try {
            prepare.invoke(null, a, extension);
            Object first = active.get(null);
            prepare.invoke(null, b, extension);
            Object second = active.get(null);
            prepare.invoke(null, a, extension);
            OpaqueProbe.require(first != null && second != null && first != second, "adapter programs not linked");
            OpaqueProbe.require(active.get(null) == first, "static copy was relinked after a skinned mesh");
            OpaqueProbe.require(!((AhriPzoeModelProgram) first).skinned() && ((AhriPzoeModelProgram) second).skinned(),
                "static and skinned copies mixed up");
        } finally {
            close.invoke(null);
            GL20C.glDeleteProgram(staticSource);
            GL20C.glDeleteProgram(skinnedSource);
        }
        OpaqueProbe.require(active.get(null) == null, "closing left an active adapter program");
    }

    private static void reference(int program, Extension extension, int vertices, int indices, OpaqueProbe.Image tex,
                                  FloatBuffer palette, ModelInstanceRenderData data, MemoryStack mem) {
        int array = GL45C.glCreateVertexArrays();
        int[] sizes = {3, 3, 4, 4, 2}, offsets = {0, 12, 32, 48, 24};
        for (int i = 0; i < 5; i++) {
            GL45C.glVertexArrayAttribFormat(array, i, sizes[i], GL11C.GL_FLOAT, false, offsets[i]);
            GL45C.glVertexArrayAttribBinding(array, i, 0);
            GL45C.glEnableVertexArrayAttrib(array, i);
        }
        GL45C.glVertexArrayVertexBuffer(array, 0, vertices, 0, 64);
        GL45C.glVertexArrayElementBuffer(array, indices);
        int previousArray = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL11.glPushAttrib(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_POLYGON_BIT | GL11.GL_ENABLE_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        try {
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LESS);
            GL11C.glEnable(GL11C.GL_BLEND);
            GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glEnable(GL11.GL_ALPHA_TEST);
            GL11.glAlphaFunc(GL11.GL_GREATER, .01f);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL20C.glUseProgram(program);
            GL30C.glBindVertexArray(array);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            tex.bind();
            GL20C.glUniform1i(u(program, "Texture"), 0);
            GL20C.glUniformMatrix4fv(u(program, "ModelViewProjection"), false, new Matrix4f().get(mem.mallocFloat(16)));
            GL20C.glUniformMatrix4fv(u(program, "MatrixPalette"), true, palette);
            GL20C.glUniform1f(u(program, "Alpha"), 1f);
            GL20C.glUniform1f(u(program, "FinalScale"), 1f);
            GL20C.glUniform1f(u(program, "targetDepth"), .35f);
            GL20C.glUniform2f(u(program, "UVScale"), 1f, 1f);
            GL20C.glUniform3f(u(program, "AmbientColour"), AMBIENT[0], AMBIENT[1], AMBIENT[2]);
            GL20C.glUniform3f(u(program, "TintColour"), TINT[0], TINT[1], TINT[2]);
            for (int i = 0; i < 5; i++) {
                GL20C.glUniform3f(u(program, "Light" + i + "Direction"), 0f, 1f, 0f);
                GL20C.glUniform3f(u(program, "Light" + i + "Colour"), 0f, 0f, 0f);
            }
            extension.bindAhriModelMaterial(program, data);
            GL11C.glDrawElements(GL11C.GL_TRIANGLES, 3, GL11C.GL_UNSIGNED_INT, 0L);
        } finally {
            GL20C.glUseProgram(0);
            GL30C.glBindVertexArray(previousArray);
            GL30C.glDeleteVertexArrays(array);
            GL11.glPopAttrib();
            GL13C.glActiveTexture(previousUnit);
        }
    }

    /** Links the PZOE-patched character program the way the game builds it, optionally with the zombie palette rewrite. */
    static int link(String vertexFile, boolean rewritten, List<String> applied) throws Exception {
        return link(vertexFile, rewritten, applied, true);
    }

    static int link(String vertexFile, boolean rewritten, List<String> applied, boolean patched) throws Exception {
        int program = GL20C.glCreateProgram();
        String[] files = {vertexFile, "basicEffect.frag"};
        for (int stage = 0; stage < 2; stage++) {
            var units = new ArrayList<String>();
            PzoeShaderCheck.units(files[stage], units);
            for (String unit : units) {
                String code = PzoeShaderCheck.preprocess(unit, new ArrayList<>());
                if (patched) code = ShaderPatchHost.patchForTest(unit, code, applied);
                if (stage == 0 && rewritten) {
                    String palette = ZombiePaletteShader.rewrite(code, true);
                    OpaqueProbe.require(!palette.equals(code), "zombie palette rewrite did not apply to the PZOE program");
                    code = palette;
                }
                int shader = PzoeShaderCheck.compile(stage == 0 ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER, code, unit);
                OpaqueProbe.require(shader != 0, unit);
                GL20C.glAttachShader(program, shader);
                GL20C.glDeleteShader(shader);
            }
        }
        GL20C.glLinkProgram(program);
        OpaqueProbe.require(GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(program));
        return program;
    }

    private static int u(int program, String name) {
        return GL20C.glGetUniformLocation(program, name);
    }

    private static byte[] read(int format, int type) {
        var buffer = ByteBuffer.allocateDirect(64 * 64 * 4);
        GL11C.glReadPixels(0, 0, 64, 64, format, type, buffer);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }
}
