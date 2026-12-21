package com.pzoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import zombie.core.Core;
import zombie.core.skinnedmodel.ModelCamera;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel;
import zombie.core.skinnedmodel.model.*;
import zombie.core.skinnedmodel.model.VertexBufferObject.VertexType;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.Texture;

/**
 * Vehicle parts and preview meshes through the game's own methods, with Ahri's submission off and then on. After every
 * part the shader values and bound textures have to match, and at the end the pixels. Uses the installed game shaders.
 */
final class SubmissionProbe {
    private static final sun.misc.Unsafe UNSAFE = unsafe();
    private static final int SIZE = 64, TILES = 4, BONES = 8;

    private static final class Camera extends ModelCamera {
        @Override public void Begin() {
            Core.getInstance().projectionMatrixStack.push(Core.getInstance().projectionMatrixStack.alloc().identity());
            Core.getInstance().modelViewMatrixStack.push(Core.getInstance().modelViewMatrixStack.alloc().identity());
        }
        @Override public void End() {
            Core.getInstance().projectionMatrixStack.pop();
            Core.getInstance().modelViewMatrixStack.pop();
        }
    }

    /** What the driver holds after one part. */
    private record State(int program, Map<String, float[]> values, int[] textures) {}
    private record Shots(List<State> parts, Map<Integer, Map<String, float[]>> end, int[] pixels, int bound) {}
    private interface Scene { void run(List<State> parts) throws Exception; }

    static void check() throws Exception {
        mapShaders();
        while (GL11C.glGetError() != GL11C.GL_NO_ERROR) { }
        GL30C.glBindVertexArray(0);
        VertexBufferObject.funcs = new zombie.core.VBO.GLBufferObject15();
        // Made on first use, on whatever texture unit is active then
        // and blended by the clock, so both get the same picture
        var sky = zombie.iso.sprite.SkyBox.getInstance();
        for (var image : List.of((Texture) sky.getTextureCurrent(), (Texture) sky.getTexturePrev())) {
            int[] colours = new int[image.getWidthHW() * image.getHeightHW()];
            for (int i = 0; i < colours.length; i++) colours[i] = 0xff000000 | i * 2654435;
            image.bind();
            GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, image.getWidthHW(), image.getHeightHW(), GL11C.GL_RGBA,
                GL11C.GL_UNSIGNED_BYTE, colours);
        }
        var random = new Random(2212);
        int vehicleParts = vehicles(random);
        int previewParts = previews(random);
        System.out.println("PASS: " + vehicleParts + " vehicle parts and " + previewParts
            + " preview meshes match the game's drawing in shader values, textures and pixels");
    }

    private static int vehicles(Random random) throws Exception {
        String[] names = {"vehicle", "vehicle_multiuv", "vehicle_norandom_multiuv", "vehicle_noreflect", "vehiclewheel", "basicEffect"};
        var shaders = new ArrayList<Shader>();
        for (String name : names) shaders.add(compiled(name, true));
        var plain = mesh(random, VertexType.TextureCoordArray);
        var twoUv = mesh(random, VertexType.TextureCoordArray, VertexType.TextureCoordArray);
        var tangent = mesh(random, VertexType.TangentArray, VertexType.TextureCoordArray);
        ModelMesh[] meshes = {plain, twoUv, tangent};
        var textures = textures(random, 24);
        ModelCamera.instance = new Camera();
        int parts = 0, own = 0;
        for (int round = 0; round < 60; round++) {
            var scene = new ArrayList<Object[]>();
            for (int car = 0; car < 2; car++) {
                var body = vehicle(random, textures);
                var slot = slot(random);
                for (int i = 0; i < 7; i++) {
                    // Body, wheels in a row and glass, like a car, then anything
                    int shader = i == 0 || i == 5 ? random.nextInt(4) : i < 5 && round % 2 == 0 ? 4 : random.nextInt(shaders.size());
                    ModelInstance instance = i == 0 ? body : new VehicleSubModelInstance();
                    if (i != 0) {
                        instance.parent = body;
                        instance.tex = textures[random.nextInt(textures.length)];
                    }
                    // The first fills every input, so a part that lacks one has the same leftovers in both pictures
                    instance.model = model(shaders.get(shader), scene.isEmpty() ? twoUv : shader == 4 ? tangent : meshes[random.nextInt(3)]);
                    scene.add(new Object[] {slot, part(random, instance, scene.size()), i == 0});
                }
            }
            Scene draw = states -> {
                for (Object[] p : scene) {
                    if ((boolean) p[2]) {
                        AhriModelSubmission.end();
                        AhriModelSubmission.beginVehicle();
                    }
                    var item = (ModelInstanceRenderData) p[1];
                    item.model.DrawVehicle((ModelSlotRenderData) p[0], item);
                    states.add(state(item.model.effect.getID()));
                }
                AhriModelSubmission.end();
            };
            compare("vehicle round " + round, draw, List.of());
            parts += scene.size();
        }
        String counters = AhriModelSubmission.diagnosticJson();
        OpaqueProbe.require(counters.contains("\"vehicle_parts\":" + parts),
            "Ahri did not draw every vehicle part: " + counters);
        return parts;
    }

    private static int previews(Random random) throws Exception {
        var rigid = compiled("basicEffect", true);
        var skinned = compiled("basicEffect", false);
        var mesh = mesh(random, VertexType.TextureCoordArray);
        var body = mesh(random, VertexType.BlendWeightArray, VertexType.BlendIndexArray, VertexType.TextureCoordArray);
        var twoUvBody = mesh(random, VertexType.BlendWeightArray, VertexType.BlendIndexArray, VertexType.TextureCoordArray,
            VertexType.TextureCoordArray);
        var textures = textures(random, 6);
        Method singular = null;
        for (Method m : AnimatedModel.class.getDeclaredMethods()) if (m.getName().equals("DrawCharSingular")) singular = m;
        singular.setAccessible(true);
        Method draw = singular;
        int parts = 0;
        Core core = Core.getInstance();
        for (int round = 0; round < 60; round++) {
            var figure = figure(random, round);
            var items = new ArrayList<AnimatedModel.AnimatedModelInstanceRenderData>();
            for (int i = 0; i < 8; i++) {
                var instance = new ModelInstance();
                boolean bones = (i + round) % 2 == 0;
                instance.model = model(bones ? skinned : rigid, !bones ? mesh : random.nextBoolean() ? body : twoUvBody);
                instance.model.isStatic = !bones;
                instance.tex = textures[random.nextInt(textures.length)];
                instance.hue = random.nextInt(3) == 0 ? random.nextFloat() : 0f;
                instance.depthBias = random.nextInt(3);
                instance.targetDepth = .4f + random.nextInt(3) * .05f;
                instance.tintR = random.nextFloat();
                instance.tintG = random.nextFloat();
                var item = new AnimatedModel.AnimatedModelInstanceRenderData();
                item.modelInstance = instance;
                item.model = instance.model;
                item.xfrm.set(place(i)).transpose();
                if (bones) set(AnimatedModel.AnimatedModelInstanceRenderData.class, item, "matrixPalette", palette(random, place(i)));
                // A held item has no skeleton of its own, and with it no angle
                set(AnimatedModel.AnimatedModelInstanceRenderData.class, item, "animPlayerAngle", i % 4 == 3 ? Float.NaN : 1.2f);
                items.add(item);
            }
            Scene scene = states -> {
                // The game doesn't send a camera equal to the identity a program starts with
                core.projectionMatrixStack.push(core.projectionMatrixStack.alloc().scaling(.95f));
                core.modelViewMatrixStack.push(core.modelViewMatrixStack.alloc().identity());
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                AhriModelSubmission.beginPreview();
                for (var item : items) {
                    draw.invoke(figure, item);
                    states.add(state(item.model.effect.getID()));
                }
                AhriModelSubmission.end();
                core.projectionMatrixStack.pop();
                core.modelViewMatrixStack.pop();
            };
            // The game puts these two back after every part, Ahri after the last
            compare("preview round " + round, scene, List.of("FinalScale", "HighResDepthMultiplier"));
            parts += items.size();
        }
        OpaqueProbe.require(AhriModelSubmission.diagnosticJson().contains("\"preview_parts\":" + parts),
            "Ahri did not draw every preview mesh: " + AhriModelSubmission.diagnosticJson());
        return parts;
    }

    private static void compare(String what, Scene scene, List<String> settledLater) throws Exception {
        Shots game = shoot(scene, true), ahri = shoot(scene, false);
        for (int i = 0; i < game.parts.size(); i++) {
            State a = game.parts.get(i), b = ahri.parts.get(i);
            differ(what + " part " + i, a.values, b.values, settledLater);
            OpaqueProbe.require(Arrays.equals(a.textures, b.textures), what + " part " + i + " textures: game "
                + Arrays.toString(a.textures) + ", Ahri " + Arrays.toString(b.textures));
        }
        for (var program : game.end.entrySet()) {
            differ(what + " at the end", program.getValue(), ahri.end.get(program.getKey()), List.of());
        }
        OpaqueProbe.require(game.bound == ahri.bound, what + " leaves program " + ahri.bound + ", the game " + game.bound);
        int wrong = 0, drawn = 0, most = 0;
        var tiles = new java.util.TreeSet<Integer>();
        for (int i = 0; i < game.pixels.length; i++) {
            if (game.pixels[i] != ahri.pixels[i]) {
                wrong++;
                tiles.add(i / SIZE / (SIZE / TILES) * TILES + i % SIZE / (SIZE / TILES));
                for (int c = 0; c < 32; c += 8) most = Math.max(most, Math.abs((game.pixels[i] >>> c & 255) - (ahri.pixels[i] >>> c & 255)));
            }
            if (game.pixels[i] != game.pixels[0]) drawn++;
        }
        OpaqueProbe.require(wrong == 0, what + ": " + wrong + " pixels differ by up to " + most + " in parts " + tiles);
        OpaqueProbe.require(drawn > 20, what + " drew nothing to compare");
        OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == 0, what + " left a vertex array bound");
    }

    private static Shots shoot(Scene scene, boolean stock) throws Exception {
        AhriBenchSwitches.stockModels = stock;
        // Attributes left enabled by the pictures before would reach the game's draws
        for (int i = 0; i < 8; i++) GL20C.glDisableVertexAttribArray(i);
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11C.glDepthMask(true);
        GL11C.glClearColor(.1f, .2f, .3f, 1f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        GL11C.glEnable(GL11C.GL_BLEND);
        GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        for (int i = 0; i < 10; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + i);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        }
        Texture.lastTextureID = -1;
        var parts = new ArrayList<State>();
        try {
            scene.run(parts);
        } finally {
            AhriBenchSwitches.stockModels = false;
            GL11.glPopAttrib();
        }
        int bound = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int[] pixels = new int[SIZE * SIZE];
        GL11C.glReadPixels(0, 0, SIZE, SIZE, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        var end = new LinkedHashMap<Integer, Map<String, float[]>>();
        for (State part : parts) end.computeIfAbsent(part.program, SubmissionProbe::values);
        int error = GL11C.glGetError();
        OpaqueProbe.require(error == GL11C.GL_NO_ERROR, "OpenGL error " + error + (stock ? " in the game's drawing" : " in Ahri's drawing"));
        return new Shots(parts, end, pixels, bound);
    }

    private static void differ(String what, Map<String, float[]> game, Map<String, float[]> ahri, List<String> except) {
        for (var value : game.entrySet()) {
            if (except.contains(value.getKey())) continue;
            OpaqueProbe.require(Arrays.equals(value.getValue(), ahri.get(value.getKey())), what + " " + value.getKey() + ": game "
                + Arrays.toString(value.getValue()) + ", Ahri " + Arrays.toString(ahri.get(value.getKey())));
        }
    }

    private static State state(int program) {
        int unit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        int[] textures = new int[10];
        for (int i = 0; i < textures.length; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + i);
            textures[i] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        }
        GL13C.glActiveTexture(unit);
        return new State(program, values(program), textures);
    }

    private static Map<String, float[]> values(int program) {
        var values = new LinkedHashMap<String, float[]>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            for (int i = 0, n = GL20C.glGetProgrami(program, GL20C.GL_ACTIVE_UNIFORMS); i < n; i++) {
                String name = GL20C.glGetActiveUniform(program, i, size, type);
                int location = GL20C.glGetUniformLocation(program, name);
                if (location < 0 || size.get(0) > 1) continue;
                float[] value = new float[16];
                GL20C.glGetUniformfv(program, location, value);
                // Its first number is the sky's clock
                if (name.equals("ReflectionParam")) value[0] = 0f;
                values.put(name, value);
            }
        }
        return values;
    }

    private static Shader compiled(String name, boolean rigid) {
        var shader = new Shader(name, rigid, false);
        OpaqueProbe.require(shader.getShaderProgram().isCompiled(), "the game's " + name + " shader did not compile");
        return shader;
    }

    private static Matrix4f place(int part) {
        float tile = 2f / TILES;
        int at = part % (TILES * TILES);
        return new Matrix4f().translation(-1f + (at % TILES + .5f) * tile, -1f + (at / TILES + .5f) * tile, 0f).scale(tile * .45f).rotateX(.7f).rotateY(.4f);
    }

    private static ModelInstanceRenderData part(Random random, ModelInstance instance, int index) {
        instance.tintR = random.nextFloat();
        instance.tintG = random.nextFloat();
        instance.tintB = random.nextFloat();
        var item = new ModelInstanceRenderData();
        item.modelInstance = instance;
        item.model = instance.model;
        item.tex = instance.tex;
        item.tintR = instance.tintR;
        item.tintG = instance.tintG;
        item.tintB = instance.tintB;
        item.xfrm.set(place(index));
        return item;
    }

    private static VehicleModelInstance vehicle(Random random, Texture[] textures) {
        var v = new VehicleModelInstance();
        v.tex = any(random, textures);
        // Some scripts leave these out, and the texture of the car before stays bound
        v.textureRust = random.nextInt(4) == 0 ? null : any(random, textures);
        v.textureMask = any(random, textures);
        v.textureLights = random.nextInt(4) == 0 ? null : any(random, textures);
        v.textureDamage1Overlay = any(random, textures);
        v.textureDamage1Shell = any(random, textures);
        v.textureDamage2Overlay = any(random, textures);
        v.textureDamage2Shell = any(random, textures);
        for (float[] m : new float[][] {v.textureUninstall1, v.textureUninstall2, v.textureLightsEnables1, v.textureLightsEnables2,
                v.textureDamage1Enables1, v.textureDamage1Enables2, v.textureDamage2Enables1, v.textureDamage2Enables2,
                v.matrixBlood1Enables1, v.matrixBlood1Enables2, v.matrixBlood2Enables1, v.matrixBlood2Enables2}) {
            for (int i = 0; i < 16; i++) m[i] = random.nextInt(2);
        }
        v.textureRustA = random.nextFloat();
        v.refWindows = random.nextFloat();
        v.refBody = random.nextFloat();
        v.painColor.set(random.nextFloat(), random.nextFloat(), random.nextFloat());
        return v;
    }

    private static ModelSlotRenderData slot(Random random) {
        var slot = new ModelSlotRenderData();
        slot.animPlayerAngle = Float.NaN;
        slot.alpha = random.nextInt(3) == 0 ? .5f : 1f;
        slot.ambientR = .2f + random.nextFloat() * .5f;
        slot.ambientG = .2f + random.nextFloat() * .5f;
        slot.ambientB = .2f + random.nextFloat() * .5f;
        slot.squareDepth = .3f + random.nextFloat() * .3f;
        for (int i = 0; i < 3; i++) {
            slot.effectLights[i].set(random.nextFloat() * 4 - 2, random.nextFloat() * 4 - 2, random.nextFloat() * 2,
                random.nextFloat(), random.nextFloat(), random.nextFloat(), i == 2 ? 0 : 8);
        }
        return slot;
    }

    private static AnimatedModel figure(Random random, int round) throws Exception {
        var figure = (AnimatedModel) UNSAFE.allocateInstance(AnimatedModel.class);
        var lights = new zombie.iso.IsoGridSquare.ResultLight[5];
        for (int i = 0; i < 5; i++) {
            lights[i] = new zombie.iso.IsoGridSquare.ResultLight();
            if (i > 2) continue;
            lights[i].x = random.nextInt(5);
            lights[i].y = random.nextInt(5);
            lights[i].r = random.nextFloat();
            lights[i].g = random.nextFloat();
            lights[i].b = random.nextFloat();
            lights[i].radius = random.nextInt(2) * 9;
        }
        set(AnimatedModel.class, figure, "lights", lights);
        set(AnimatedModel.class, figure, "ambient", new zombie.core.textures.ColorInfo(random.nextFloat(), random.nextFloat(), .5f, 1f));
        set(AnimatedModel.class, figure, "alpha", round % 3 == 0 ? .6f : 1f);
        set(AnimatedModel.class, figure, "finalScale", round % 2 == 0 ? 1f : 1.3f);
        set(AnimatedModel.class, figure, "highResDepthMultiplier", round % 5 == 0 ? .5f : 0f);
        set(AnimatedModel.class, figure, "outside", round % 3 == 0);
        set(AnimatedModel.class, figure, "room", round % 3 == 1);
        var states = new AnimatedModel.StateInfo[3];
        for (int i = 0; i < 3; i++) states[i] = new AnimatedModel.StateInfo();
        set(AnimatedModel.class, figure, "stateInfos", states);
        return figure;
    }

    private static Model model(Shader shader, ModelMesh mesh) throws Exception {
        var model = (Model) UNSAFE.allocateInstance(Model.class);
        model.effect = shader;
        model.isStatic = true;
        set(Model.class, model, "mesh", mesh);
        return model;
    }

    // Four triangles with their own normals, so every light shows
    private static ModelMesh mesh(Random random, VertexType... after) throws Exception {
        var format = new VertexBufferObject.VertexFormat(2 + after.length);
        format.setElement(0, VertexType.VertexArray, 12);
        format.setElement(1, VertexType.NormalArray, 12);
        for (int i = 0; i < after.length; i++) format.setElement(2 + i, after[i], bytes(after[i]));
        format.calculate();
        var vertices = new VertexBufferObject.VertexArray(format, 12);
        float[][] corners = {{0, 0}, {-1, -1}, {1, -1}, {0, 0}, {1, -1}, {1, 1}, {0, 0}, {1, 1}, {-1, 1}, {0, 0}, {-1, 1}, {-1, -1}};
        int[] order = new int[12];
        for (int i = 0; i < 12; i++) {
            order[i] = i % 3 == 0 ? i : i % 3 == 1 ? i + 1 : i - 1;
            vertices.setElement(i, 0, corners[i][0], corners[i][1], i % 3 == 0 ? .8f : -.3f);
            vertices.setElement(i, 1, random.nextFloat() - .5f, random.nextFloat(), random.nextFloat() - .5f);
            for (int e = 0; e < after.length; e++) {
                if (after[e] == VertexType.BlendWeightArray) vertices.setElement(i, 2 + e, .4f, .3f, .2f, .1f);
                else if (after[e] == VertexType.BlendIndexArray) vertices.setElement(i, 2 + e, i % BONES, (i + 3) % BONES, (i + 5) % BONES, (i + 6) % BONES);
                else if (after[e] == VertexType.TangentArray) vertices.setElement(i, 2 + e, 1f, 0f, 0f);
                else vertices.setElement(i, 2 + e, random.nextFloat(), random.nextFloat());
            }
        }
        var buffer = (VertexBufferObject) UNSAFE.allocateInstance(VertexBufferObject.class);
        buffer.isStatic = true;
        var load = VertexBufferObject.class.getDeclaredMethod("LoadVBO", VertexBufferObject.VertexArray.class, int[].class);
        load.setAccessible(true);
        set(VertexBufferObject.class, buffer, "vertexFormat", format);
        set(VertexBufferObject.class, buffer, "handle", load.invoke(buffer, vertices, order));
        var mesh = (ModelMesh) UNSAFE.allocateInstance(ModelMesh.class);
        mesh.vb = buffer;
        return mesh;
    }

    private static int bytes(VertexType type) {
        return switch (type) {
            case TangentArray -> 12;
            case BlendWeightArray, BlendIndexArray -> 16;
            default -> 8;
        };
    }

    // Every bone a little apart from the others, so a wrong weight or index moves the picture
    private static java.nio.FloatBuffer palette(Random random, Matrix4f place) {
        var palette = org.lwjgl.BufferUtils.createFloatBuffer(BONES * 16);
        for (int i = 0; i < BONES; i++) {
            new Matrix4f(place).translate(random.nextFloat() - .5f, random.nextFloat() - .5f, random.nextFloat() - .5f)
                .rotateZ(random.nextFloat()).transpose().get(i * 16, palette);
        }
        return palette;
    }

    private static Texture any(Random random, Texture[] from) {
        return from[random.nextInt(from.length)];
    }

    private static Texture[] textures(Random random, int count) {
        var made = new Texture[count];
        for (int i = 0; i < count; i++) {
            int id = GL11C.glGenTextures();
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, id);
            var pixels = ByteBuffer.allocateDirect(4 * 16);
            for (int p = 0; p < 64; p++) pixels.put((byte) (p % 4 == 3 ? 255 : random.nextInt(256)));
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 4, 4, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels.flip());
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            made[i] = new OpaqueProbe.Image(id);
        }
        return made;
    }

    @SuppressWarnings("unchecked")
    private static void mapShaders() throws Exception {
        var relative = zombie.ZomboidFileSystem.class.getDeclaredField("relativeMap");
        relative.setAccessible(true);
        var map = (Map<String, String>) relative.get(zombie.ZomboidFileSystem.instance);
        try (var files = Files.walk(Path.of("media/shaders"))) {
            files.filter(Files::isRegularFile).forEach(f -> {
                String name = f.toString().replace('\\', '/');
                map.put(name.toLowerCase(Locale.ROOT), name);
            });
        }
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        long at = UNSAFE.objectFieldOffset(field);
        if (value instanceof Float f) UNSAFE.putFloat(target, at, f);
        else if (value instanceof Boolean b) UNSAFE.putBoolean(target, at, b);
        else UNSAFE.putObject(target, at, value);
    }

    private static sun.misc.Unsafe unsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
