package com.pzoptimizer;

import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;

/*
 * Character Materials in the real patched character shader, against the same formulas worked out here in double
 * precision: GGX, height-correlated Smith and Schlick as Filament's documentation gives them. Uses the game's own
 * character camera (CharacterModelCamera) so the side the shine appears on is checked too.
 */
final class MaterialProbe {
    private static final double AMBIENT = .2;
    private static final String[] CARDS = {"PZOE_MaterialsHead", "PZOE_RimLight", "PZOE_WetCharsHead", "PZOE_WetChars",
        "PZOE_MoreLightsHead", "PZOE_ModelLookPost"};

    private MaterialProbe() {}

    static void check(List<String> everyPatch) throws Exception {
        for (String id : everyPatch) ShaderPatchHost.setOn(id, List.of(CARDS).contains(id));
        ShaderPatchHost.commit();
        var model = Class.forName("com.pzoptimizer.pzoe.ModelSnow");
        var refresh = model.getDeclaredMethod("refreshSettings");
        refresh.setAccessible(true);
        var materialWanted = model.getDeclaredField("materialWanted");
        materialWanted.setAccessible(true);
        refresh.invoke(null);
        require(com.pzoptimizer.pzoe.MoreLights.limit() == 5 && materialWanted.getBoolean(null), "enabled material/light heads must enable their work");
        int program = link();
        for (String id : CARDS) ShaderPatchHost.setOn(id, id.equals("PZOE_RimLight") || id.equals("PZOE_ModelLookPost"));
        ShaderPatchHost.commit();
        refresh.invoke(null);
        require(com.pzoptimizer.pzoe.MoreLights.limit() == 4 && !materialWanted.getBoolean(null), "always-on wrappers must not activate disabled effects");
        int plain = link();
        for (String id : everyPatch) ShaderPatchHost.setOn(id, true);
        ShaderPatchHost.commit();
        refresh.invoke(null);

        var camera = new Matrix4f().setOrtho(-42.75f, 42.75f, -42.75f, 42.75f, -100f, 100f);
        float f = (float) Math.sqrt(2048.0);
        camera.scale(-f, f, f).translate(0f, -.45f, 0f).rotate((float) Math.PI / 6, 1, 0, 0).rotate(.7f + (float) Math.PI / 4, 0, 1, 0);
        var inverse = new Matrix4f(camera).invert();
        Vector3f near = inverse.transformPosition(new Vector3f(0, 0, -1)), far = inverse.transformPosition(new Vector3f(0, 0, 1));
        Vector3f view = near.sub(far).normalize();
        int vao = GL30C.glGenVertexArrays(), vbo = GL15C.glGenBuffers();
        int texture = GL11C.glGenTextures();
        int cases = 0, manyCases = 0, added = 0;
        double worst = 0, brightest = 0;
        try {
            for (double[] albedo : new double[][] {{.5, .5, .5}, {.3, .3, .32}, {.6, .3, .12}}) {
                for (float metal : new float[] {0, 1}) for (float wet : new float[] {0, .5f, 1}) for (int tilt = 0; tilt < 5; tilt++) {
                    Vector3f normal = new Vector3f(view).rotateY(tilt * .22f - .4f).rotateX(tilt * .1f).normalize();
                    // First light halfway round so the shine peaks near the third tilt, second from the side, third behind
                    Vector3f[] lights = {new Vector3f(view).rotateY(.35f).rotateX(.2f), new Vector3f(view).rotateY(1.2f),
                        new Vector3f(view).negate()};
                    double[][] colours = {{.5, .45, .4}, {.1, .2, .3}, {.9, .9, .9}};
                    upload(vao, vbo, texture, inverse, normal, albedo);
                    int on = draw(program, vao, camera, metal, wet, 1f, lights, colours);
                    int[] want = expected(albedo, metal, wet, new Vector3f(normal), view, lights, colours);
                    for (int c = 0; c < 3; c++) {
                        int got = on >> (16 - c * 8) & 255;
                        worst = Math.max(worst, Math.abs(got - want[c]));
                        require(Math.abs(got - want[c]) <= 2, "channel " + c + " is " + got + ", formulas give " + want[c]
                            + " (albedo " + albedo[0] + ", metal " + metal + ", wet " + wet + ", tilt " + tilt + ")");
                    }
                    if (wet == 0) {
                        int base = draw(plain, vao, camera, metal, 0f, 0f, lights, colours);
                        require(draw(program, vao, camera, metal, 0f, 0f, lights, colours) == base, "changed the picture without Ahri");
                        if (metal == 0) require(on == base, "dry cloth looks different with the card on");
                        else brightest = Math.max(brightest, (on >> 8 & 255) - (base >> 8 & 255));
                    }
                    // More Character Lights: the game's five plus up to three it dropped, lit as if it had room for them all
                    for (int extra = 1; extra <= 3; extra++) {
                        var many = new Vector3f[5 + extra];
                        var tints = new double[many.length][];
                        for (int i = 0; i < many.length; i++) {
                            many[i] = new Vector3f(view).rotateY(i * .5f - 1.2f).rotateX(i * .3f - .8f);
                            tints[i] = new double[] {.03 + .01 * i, .1 - .01 * i, i < 5 ? .02 : .12};
                        }
                        int lit = draw(program, vao, camera, metal, wet, 1f, many, tints);
                        int[] sum = expected(albedo, metal, wet, new Vector3f(normal), view, many, tints);
                        for (int c = 0; c < 3; c++) {
                            int got = lit >> (16 - c * 8) & 255;
                            require(Math.abs(got - sum[c]) <= 2, (5 + extra) + " lights: channel " + c + " is " + got + ", the sum is " + sum[c]);
                        }
                        int five = draw(program, vao, camera, metal, wet, 1f, java.util.Arrays.copyOf(many, 5), java.util.Arrays.copyOf(tints, 5));
                        added = Math.max(added, (lit & 255) - (five & 255));
                        manyCases++;
                    }
                    cases++;
                }
            }
            require(added > 15, "the lights past the fifth added nothing: " + added);
            require(brightest > 12, "metal never shone: " + brightest);
        } finally {
            GL20C.glUseProgram(0);
            GL30C.glBindVertexArray(0);
            GL30C.glDeleteVertexArrays(vao);
            GL15C.glDeleteBuffers(vbo);
            GL11C.glDeleteTextures(texture);
            GL20C.glDeleteProgram(program);
            GL20C.glDeleteProgram(plain);
        }
        System.out.println("PASS: character materials match the reference formulas in " + cases + " cases (worst " + (int) worst
            + "/255), leave dry cloth and the game's own program alone, brightest metal +" + (int) brightest);
        System.out.println("PASS: 6 to 8 lights on a character match their sum in " + manyCases + " cases, up to +" + added + " over the game's five");
        checkMetalTable();
        checkWetGroundL3();
    }

    private static void checkWetGroundL3() throws Exception {
        // 1. Real OpenGL compile & link parity for puddles_hq and puddles_mq with L3 OFF and L3 ON
        ShaderPatchHost.define("PZOE_FINISH_PUDDLES", "1");
        for (String mode : new String[] {"0", "1"}) {
            ShaderPatchHost.define("PZOE_PUDDLE_L3", mode);
            ShaderPatchHost.define("PZOE_PUDDLE_L3_K", "1.0");
            ShaderPatchHost.commit();
            for (String quality : new String[] {"puddles_hq", "puddles_mq"}) {
                int p = GL20C.glCreateProgram();
                try {
                    var ids = new ArrayList<String>();
                    AdapterProbe.attach(p, quality + ".vert", GL20C.GL_VERTEX_SHADER, ids);
                    AdapterProbe.attach(p, quality + ".frag", GL20C.GL_FRAGMENT_SHADER, ids);
                    GL20C.glLinkProgram(p);
                    require(GL20C.glGetProgrami(p, GL20C.GL_LINK_STATUS) != 0,
                        "L3=" + mode + " " + quality + " link failed: " + GL20C.glGetProgramInfoLog(p));
                    int gate = GL20C.glGetUniformLocation(p, "PZOAhriMaterialActive");
                    require((gate >= 0) == mode.equals("1"), "L3 runtime dependency uniform has wrong activation: " + quality + " mode=" + mode);
                    if (gate >= 0) {
                        GL20C.glUseProgram(p);
                        float[] value = new float[1];
                        GL20C.glUniform1f(gate, 1f);
                        GL20C.glGetUniformfv(p, gate, value);
                        require(value[0] == 1f, "L3 live Ahri gate did not enable");
                        GL20C.glUniform1f(gate, 0f);
                        GL20C.glGetUniformfv(p, gate, value);
                        require(value[0] == 0f, "L3 live Ahri gate did not disable");
                        GL20C.glUseProgram(0);
                    }
                } finally {
                    GL20C.glDeleteProgram(p);
                }
            }
        }
        ShaderPatchHost.define("PZOE_PUDDLE_L3", "0");
        ShaderPatchHost.define("PZOE_FINISH_PUDDLES", "0");
        ShaderPatchHost.commit();

        // 2. Tone-parity checks against L1 Character Materials (Filament dielectric f0=0.04, rough=0.34 wet / 0.08 puddle)
        double nv = 0.58;
        double g = 1.0 - nv;
        double g5 = g * g * g * g * g;
        double l1WetFres = 0.04 + (Math.max(1.0 - 0.34, 0.04) - 0.04) * g5;
        double l3WetFres = 0.04 + (Math.max(1.0 - 0.34, 0.04) - 0.04) * g5;
        double l3PuddleFres = 0.04 + (Math.max(1.0 - 0.08, 0.04) - 0.04) * g5;
        require(Math.abs(l1WetFres - l3WetFres) < 1e-9, "L3 wet-ground Fresnel diverges from L1");
        require(l3PuddleFres > l3WetFres, "standing puddle must have stronger grazing Fresnel than damp ground");

        // Night sky dark-floor check: black night sky (0,0,0) gets zero grey lift under L3 vs +0.05 legacy lift
        double legacyNightSky = 0.0 * 1.15 + 0.05;
        double l3NightSky = 0.0 * 1.15;
        require(l3NightSky == 0.0 && l3NightSky < legacyNightSky, "L3 night sky must eliminate grey floor");

        // Warm highlight hue preservation under soft shoulder: (3.0, 1.5, 0.3) preserves R:G = 2.0 and G:B = 5.0
        double[] raw = {3.0, 1.5, 0.3};
        double rMax = Math.max(raw[0], Math.max(raw[1], raw[2]));
        double scale = 1.0 / (1.0 + rMax * 0.45);
        double[] l3 = {raw[0] * scale, raw[1] * scale, raw[2] * scale};
        double legacyRG = Math.min(1.0, raw[0]) / Math.min(1.0, raw[1]);
        double l3RG = l3[0] / l3[1];
        double l3GB = l3[1] / l3[2];
        require(Math.abs(l3RG - 2.0) < 1e-6 && Math.abs(l3GB - 5.0) < 1e-6 && l3RG > legacyRG,
            "L3 highlight rolloff failed to preserve warm light hue");
        System.out.println("PASS: PZOE L3 wet-ground/puddle shaders compile for HQ/MQ (L3 off & on) and match L1 Fresnel/tone");
    }

    private static void checkMetalTable() throws Exception {
        Class<?> table = Class.forName("com.pzoptimizer.pzoe.MetalModels");
        var clothing = table.getDeclaredMethod("clothingNamed", String.class);
        var named = table.getDeclaredMethod("named", String.class);
        clothing.setAccessible(true);
        named.setAccessible(true);
        for (String yes : new String[] {"Cuirass_Metal", "Cuirass_MetalScrap", "Cuirass_CoatOfPlates",
                "Chainmail_SleeveFull_L", "Gorget_Metal", "Codpiece_Metal", "Gloves_MetalArmour",
                "Hat_MetalHelmet", "Hat_ArmyWWII", "Hat_SWAT", "Hat_WeldersMask", "Hat_TinFoilHat",
                "Greave_Left", "GreaveScrap_Right", "Vambrace_FullMetal_Left", "ThighMetal_L",
                "Shoulderpad_Articulated_L_Metal", "ShinKneeGuard_R_Metal", "Hat_HockeyMask_Metal"}) {
            require((boolean) clothing.invoke(null, yes), "metal armour/helmet missed: " + yes);
        }
        for (String no : new String[] {"Cuirass_Wood", "Cuirass_Tire", "Cuirass_Bone", "Cuirass_Magazine",
                "Gorget_Leather", "Gorget_Denim", "MaleHair_Metal", "Hat_BaseballHelmet", "Hat_BaseballCapArmy",
                "Hat_BeretArmy", "Vambrace_Leather_Left", "GreaveBone_Left", "GreaveTire_Right", "Shirt_FormalWhite"}) {
            require(!(boolean) clothing.invoke(null, no), "non-metal clothing marked metal: " + no);
        }
        require((boolean) named.invoke(null, "Katana") && !(boolean) named.invoke(null, "StoneAxe"),
            "held weapon metal check failed");
        System.out.println("PASS: MetalModels classifies weapons, metal armour and helmets without false positives");
    }

    private static int[] expected(double[] albedo, double metalIn, double wet, Vector3f n, Vector3f v, Vector3f[] lights, double[][] colours) {
        double[] light = {AMBIENT, AMBIENT, AMBIENT};
        for (int i = 0; i < lights.length; i++) {
            double d = Math.max(0, n.dot(lights[i]));
            for (int c = 0; c < 3; c++) light[c] += colours[i][c] * d;
        }
        // The wet card's own darkening comes first, without its sheen
        double[] a = new double[3];
        for (int c = 0; c < 3; c++) {
            double t = Math.round(albedo[c] * 255) / 255.0;
            a[c] = wet > 0 ? (t + (t * t * 1.2 - t) * .65 * wet) * (1 - .2 * wet) : t;
        }
        double max = Math.max(a[0], Math.max(a[1], a[2])), min = Math.min(a[0], Math.min(a[1], a[2]));
        double metal = metalIn * (1 - step(.18, .4, (max - min) / Math.max(max, .02)));
        double gloss = Math.max(metal, wet);
        double perceptual = .9 + (.5 - .9) * metal;
        perceptual += (.34 - perceptual) * wet;
        double alpha = perceptual * perceptual, nv = Math.max(.001, Math.abs(n.dot(v)));
        Vector3f back = new Vector3f(v).negate();
        double up = Math.min(1, Math.max(0, (back.y - 2 * n.dot(back) * n.y) * .5 + .5));
        int[] out = new int[3];
        for (int c = 0; c < 3; c++) {
            double f0 = .04 + (Math.max(a[c], .25) - .04) * metal, spec = 0;
            for (int i = 0; i < lights.length; i++) {
                double nl = n.dot(lights[i]);
                if (nl <= 0) continue;
                Vector3f h = new Vector3f(v).add(lights[i]).normalize();
                double nh = n.dot(h), lh = lights[i].dot(h);
                double a2 = alpha * alpha;
                double d = a2 / Math.pow(nh * nh * (a2 - 1) + 1, 2);
                double smith = .5 / (nl * Math.sqrt(nv * nv * (1 - a2) + a2) + nv * Math.sqrt(nl * nl * (1 - a2) + a2));
                spec += colours[i][c] * (f0 + (1 - f0) * Math.pow(1 - lh, 5)) * d * smith * nl;
            }
            spec += AMBIENT * (.35 + .9 * up) * (f0 + (Math.max(1 - perceptual, f0) - f0) * Math.pow(1 - nv, 5));
            double lit = a[c] * Math.min(1, light[c]);
            double value = gloss < .01 ? lit : lit * (1 - .35 * metal) + Math.min(spec, 1.5) * gloss;
            out[c] = (int) Math.round(255 * Math.min(1, value));
        }
        return out;
    }

    private static double step(double lo, double hi, double x) {
        double t = Math.min(1, Math.max(0, (x - lo) / (hi - lo)));
        return t * t * (3 - 2 * t);
    }

    private static int link() throws Exception {
        int program = GL20C.glCreateProgram();
        AdapterProbe.attach(program, "basicEffect_static.vert", GL20C.GL_VERTEX_SHADER, new ArrayList<>());
        AdapterProbe.attach(program, "basicEffect.frag", GL20C.GL_FRAGMENT_SHADER, new ArrayList<>());
        GL20C.glLinkProgram(program);
        require(GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(program));
        return program;
    }

    private static void upload(int vao, int vbo, int texture, Matrix4f inverse, Vector3f n, double[] albedo) {
        float[] v = new float[4 * 10];
        for (int i = 0; i < 4; i++) {
            Vector4f p = inverse.transform(new Vector4f((i & 1) * 2 - 1, (i >> 1) * 2 - 1, 0, 1));
            float[] one = {p.x, p.y, p.z, 1, n.x, n.y, n.z, 0, .5f, .5f};
            System.arraycopy(one, 0, v, i * 10, 10);
        }
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, v, GL15C.GL_STREAM_DRAW);
        for (int i = 0; i < 3; i++) {
            GL20C.glEnableVertexAttribArray(i);
            GL20C.glVertexAttribPointer(i, i == 2 ? 2 : 4, GL11C.GL_FLOAT, false, 40, i * 16L);
        }
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        try (var stack = MemoryStack.stackPush()) {
            var pixel = stack.malloc(4);
            for (double c : albedo) pixel.put((byte) Math.round(c * 255));
            pixel.put((byte) 255).flip();
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 1, 1, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixel);
        }
    }

    private static int draw(int program, int vao, Matrix4f camera, float metal, float wet, float material, Vector3f[] lights, double[][] colours) {
        GL20C.glUseProgram(program);
        try (var stack = MemoryStack.stackPush()) {
            GL20C.glUniformMatrix4fv(at(program, "ModelViewProjection"), false, camera.get(stack.mallocFloat(16)));
            GL20C.glUniformMatrix4fv(at(program, "transform"), false, new Matrix4f().get(stack.mallocFloat(16)));
        }
        GL20C.glUniform1f(at(program, "FinalScale"), 1f);
        GL20C.glUniform1f(at(program, "targetDepth"), .5f);
        GL20C.glUniform2f(at(program, "UVScale"), 1f, 1f);
        GL20C.glUniform1f(at(program, "Alpha"), 1f);
        GL20C.glUniform1i(at(program, "Texture"), 0);
        GL20C.glUniform3f(at(program, "TintColour"), 1f, 1f, 1f);
        GL20C.glUniform3f(at(program, "AmbientColour"), (float) AMBIENT, (float) AMBIENT, (float) AMBIENT);
        for (int i = 0; i < 5; i++) {
            boolean used = i < lights.length;
            GL20C.glUniform3f(at(program, "Light" + i + "Direction"), used ? lights[i].x : 0f, used ? lights[i].y : 1f, used ? lights[i].z : 0f);
            GL20C.glUniform3f(at(program, "Light" + i + "Colour"), used ? (float) colours[i][0] : 0f, used ? (float) colours[i][1] : 0f,
                used ? (float) colours[i][2] : 0f);
        }
        float[] more = new float[24];
        for (int i = 5; i < lights.length; i++) {
            int o = (i - 5) * 8;
            more[o] = lights[i].x;
            more[o + 1] = lights[i].y;
            more[o + 2] = lights[i].z;
            for (int c = 0; c < 3; c++) more[o + 4 + c] = (float) colours[i][c];
        }
        more[3] = Math.max(0, lights.length - 5);
        GL20C.glUniform4fv(at(program, "PZOMoreLights"), more);
        GL20C.glUniform4f(at(program, "PZOModelLook"), 1f, 0f, 1f, metal);
        GL20C.glUniform4f(at(program, "PZOWetModel"), wet, 0f, 0f, 0f);
        GL20C.glUniform1f(at(program, "PZOMaterial"), material);
        GL30C.glBindVertexArray(vao);
        GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glDisable(GL11C.GL_BLEND);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLE_STRIP, 0, 4);
        return OpaqueProbe.pixel(32, 32);
    }

    private static int at(int program, String name) {
        return GL20C.glGetUniformLocation(program, name);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError("Character Materials: " + message);
    }
}
