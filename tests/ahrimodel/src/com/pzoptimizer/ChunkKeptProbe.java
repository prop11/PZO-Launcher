package com.pzoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import sun.misc.Unsafe;
import zombie.core.opengl.Shader;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;

/*
 * PZOE's chunk binds against the real patched chunk shader: a chunk started after Ahri kept the program bound must
 * leave every uniform and texture unit exactly as a full bind would. The second chunk differs from the first in all
 * of its own values, so anything per chunk wrongly left to the frame part shows up as the first chunk's value.
 */
final class ChunkKeptProbe {
    private ChunkKeptProbe() {}

    static void check(Object extension) throws Exception {
        // Cards that are off by default, so their per-chunk values are in the shader too
        for (String card : List.of("PZOE_LEAKS", "PZOE_DRAINAGE", "PZOE_LITTER", "PZOE_SPEC")) ShaderPatchHost.define(card, "1");
        ShaderPatchHost.commit();
        int program = GL20C.glCreateProgram();
        var ids = new ArrayList<String>();
        AdapterProbe.attach(program, "chunkShader.vert", GL20C.GL_VERTEX_SHADER, ids);
        AdapterProbe.attach(program, "chunkShader.frag", GL20C.GL_FRAGMENT_SHADER, ids);
        GL20C.glLinkProgram(program);
        require(GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(program));
        require(ids.size() > 5, "too few PZOE chunk patches applied: " + ids);

        ClassLoader loader = extension.getClass().getClassLoader();
        Class<?> light = Class.forName("com.pzoptimizer.pzoe.PixelLight", true, loader);
        Method draw = light.getDeclaredMethod("chunkDraw", Shader.class, TextureDraw.class);
        Method kept = light.getDeclaredMethod("chunkKept", int.class);
        kept.setAccessible(true);
        Field conts = light.getDeclaredField("contChunks");
        Field error = light.getDeclaredField("drawError");
        conts.setAccessible(true);
        error.setAccessible(true);
        int ring = 24;
        int lightMap = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, lightMap);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        set(light, "texId", 0, lightMap);
        set(light, "texRing", 0, ring);

        Shader shader = new Shader("chunkShader") {
            @Override public int getID() { return program; }
        };
        TextureDraw first = chunk(loader, ring, 3f), second = chunk(loader, ring, 7f);
        // bare has neither baked normals nor weather marks; the others have both, each with its own
        TextureDraw bare = chunk(loader, ring, 11f), again = chunk(loader, ring, 7f);
        var textures = new ArrayList<Integer>();
        Map<Object, Object> normals = map(loader, "ChunkNormals", "cache");
        for (TextureDraw d : List.of(first, second, again)) {
            int id = GL11C.glGenTextures();
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
            textures.add(id);
            var target = Class.forName("com.pzoptimizer.pzoe.ChunkNormals$Target", true, loader)
                .getDeclaredConstructor(int.class, int.class, int.class);
            target.setAccessible(true);
            normals.put(d.tex1, target.newInstance(id, 1, 1));
        }
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        Class<?> weather = Class.forName("com.pzoptimizer.pzoe.WeatherGround", true, loader);
        Method key = weather.getDeclaredMethod("key", int.class, int.class, int.class);
        key.setAccessible(true);
        Field published = weather.getDeclaredField("published");
        published.setAccessible(true);
        Map<Object, Object> marks = new java.util.HashMap<>();
        for (int seed : new int[] {3, 7}) {
            float[] data = new float[256];
            Arrays.fill(data, seed);
            marks.put(key.invoke(null, seed, seed + 1, 0), data);
        }
        Object oldMarks = published.get(null);
        published.set(null, marks);
        require(GL20C.glGetUniformLocation(program, "PZOWeatherGround[0]") >= 0
            && GL20C.glGetUniformLocation(program, "PZOBakedNormalsReady") >= 0, "chunk shader has no weather ground or baked normals");
        GL20C.glUseProgram(program);
        try {
            draw.invoke(null, shader, first);
            draw.invoke(null, shader, second);
            Map<String, String> full = snapshot(program);
            long before = conts.getLong(null);
            draw.invoke(null, shader, first);
            require(!snapshot(program).equals(full), "the two test chunks bind the same values");
            kept.invoke(null, program);
            draw.invoke(null, shader, second);
            require(conts.getLong(null) == before + 1, "kept chunk still took the full bind");
            Map<String, String> fast = snapshot(program);
            require(fast.equals(full), "kept chunk binds differ from a full bind: " + diff(full, fast));

            // Runs of kept chunks, each against a full bind of the same chunk
            TextureDraw[] order = {first, bare, second, again, bare, bare, first, first, second, bare, again};
            var expected = new ArrayList<Map<String, String>>();
            for (TextureDraw d : order) {
                draw.invoke(null, shader, d);
                expected.add(snapshot(program));
            }
            long runStart = conts.getLong(null);
            for (int i = 0; i < order.length; i++) {
                if (i > 0) kept.invoke(null, program);
                draw.invoke(null, shader, order[i]);
                Map<String, String> got = snapshot(program);
                require(got.equals(expected.get(i)), "kept run differs at chunk " + i + ": " + diff(expected.get(i), got));
            }
            require(conts.getLong(null) == runStart + order.length - 1, "kept run took a full bind");
            before = conts.getLong(null) - 1;
            draw.invoke(null, shader, second);

            // A kept signal for another program, or with nothing to carry over, binds in full
            kept.invoke(null, program + 1);
            draw.invoke(null, shader, first);
            require(conts.getLong(null) == before + 1, "kept signal for another program was trusted");
            kept.invoke(null, program);
            draw.invoke(null, shader, invalid(loader));
            kept.invoke(null, program);
            draw.invoke(null, shader, second);
            require(conts.getLong(null) == before + 1, "kept signal after an invalid chunk was trusted");
            require(snapshot(program).equals(full), "full bind after an invalid chunk differs");
            require(error.get(null) == null, "chunkDraw failed: " + error.get(null));
            System.out.println("PASS: PZOE chunk binds after a kept program match a full bind (" + ids.size()
                + " chunk patches, " + full.size() + " uniforms and units)");
        } finally {
            GL20C.glUseProgram(0);
            GL11C.glDeleteTextures(lightMap);
            published.set(null, oldMarks);
            for (TextureDraw d : List.of(first, second, again)) normals.remove(d.tex1);
            for (int id : textures) GL11C.glDeleteTextures(id);
            GL20C.glDeleteProgram(program);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> map(ClassLoader loader, String owner, String field) throws Exception {
        Field f = Class.forName("com.pzoptimizer.pzoe." + owner, true, loader).getDeclaredField(field);
        f.setAccessible(true);
        return (Map<Object, Object>) f.get(null);
    }

    private static TextureDraw chunk(ClassLoader loader, int ring, float seed) throws Exception {
        TextureDraw draw = (TextureDraw) unsafe().allocateInstance(TextureDraw.class);
        draw.tex1 = (Texture) unsafe().allocateInstance(Texture.class);
        var data = Class.forName("com.pzoptimizer.pzoe.PixelLight$ChunkLightData", true, loader).getDeclaredConstructor();
        data.setAccessible(true);
        draw.drawer = (TextureDraw.GenericDrawer) data.newInstance();
        Field infoField = draw.drawer.getClass().getDeclaredField("info");
        infoField.setAccessible(true);
        float[] info = (float[]) infoField.get(draw.drawer);
        for (int i = 0; i < 4; i++) info[i] = seed + i * 0.25f;
        info[4] = seed * 8;
        info[5] = seed * 8 + 8;
        info[6] = seed > 5 ? 1 : 0;
        info[7] = 1f;
        info[8] = ring;
        info[9] = 0;
        return draw;
    }

    private static TextureDraw invalid(ClassLoader loader) throws Exception {
        TextureDraw draw = chunk(loader, 24, 5f);
        Field infoField = draw.drawer.getClass().getDeclaredField("info");
        infoField.setAccessible(true);
        ((float[]) infoField.get(draw.drawer))[7] = 0f;
        return draw;
    }

    // Every active uniform's value, and the 2D texture on units 0 to 20
    private static Map<String, String> snapshot(int program) {
        Map<String, String> out = new TreeMap<>();
        int count = GL20C.glGetProgrami(program, GL20C.GL_ACTIVE_UNIFORMS);
        var size = BufferUtils.createIntBuffer(1);
        var type = BufferUtils.createIntBuffer(1);
        var values = BufferUtils.createFloatBuffer(16);
        for (int i = 0; i < count; i++) {
            String name = GL20C.glGetActiveUniform(program, i, size, type);
            String base = name.endsWith("[0]") ? name.substring(0, name.length() - 3) : name;
            for (int e = 0; e < size.get(0); e++) {
                String element = size.get(0) > 1 ? base + "[" + e + "]" : name;
                int loc = GL20C.glGetUniformLocation(program, element);
                if (loc < 0) continue;
                values.clear();
                GL20C.glGetUniformfv(program, loc, values);
                float[] v = new float[16];
                values.get(v);
                out.put(element, Arrays.toString(v));
            }
        }
        int active = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        for (int unit = 0; unit <= 20; unit++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
            out.put("unit" + unit, Integer.toString(GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D)));
        }
        GL13C.glActiveTexture(active);
        out.put("activeUnit", Integer.toString(active));
        return out;
    }

    private static String diff(Map<String, String> a, Map<String, String> b) {
        List<String> d = new ArrayList<>();
        for (var e : a.entrySet()) {
            if (!e.getValue().equals(b.get(e.getKey()))) d.add(e.getKey() + " " + e.getValue() + " -> " + b.get(e.getKey()));
        }
        return d.toString();
    }

    private static void set(Class<?> owner, String field, int index, int value) throws Exception {
        Field f = owner.getDeclaredField(field);
        f.setAccessible(true);
        ((int[]) f.get(null))[index] = value;
    }

    private static Unsafe unsafe() throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (Unsafe) f.get(null);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
