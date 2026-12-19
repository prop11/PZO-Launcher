package com.pzoptimizer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;

/**
 * Offline check of PZO Enhancements: runs its Lua against stub APIs, patches the game's shaders the way PZO would
 * (after the game's own line-trimming and #include expansion), then compiles and links vanilla and patched programs
 * in a hidden GL window. Args: <game media/shaders dir> <mod 42/media/lua dir> [required GL vendor]
 */
public final class PzoeShaderCheck {

    static Path shaders;
    private static final List<String> WATER = List.of("PZOE_FasterWaves", "PZOE_WaterDetail", "PZOE_WaterRainSkip",
        "PZOE_BetterWater", "PZOE_LivingWaterShore", "PZOE_WaterLightReflections", "PZOE_WaterSceneReflections",
        "PZOE_WaterCaustics", "PZOE_WaterInteraction", "PZOE_SeasonalWater", "PZOE_UnderwaterView");

    public static void main(String[] args) throws Exception {
        shaders = Path.of(args[0]);
        Path lua = Path.of(args[1]);

        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread t = new KahluaThread(platform, env);
        t.debugOwnerThread = Thread.currentThread();
        run(t, env, "prelude", PRELUDE);
        run(t, env, "PZOE_Shaders.lua", Files.readString(lua.resolve("shared/PZOE_Shaders.lua")));
        run(t, env, "PZOE_ModelSnow.lua", Files.readString(lua.resolve("shared/PZOE_ModelSnow.lua")));
        run(t, env, "enable Gore for tests", "PZOE.GoreEnabled = function() return true end");
        run(t, env, "PZOE_Gore.lua", Files.readString(lua.resolve("shared/PZOE_Gore.lua")));
        run(t, env, "PZOE_Settings.lua", Files.readString(lua.resolve("client/PZOE_Settings.lua")));
        KahluaTable patches = (KahluaTable) env.rawget("PATCHES");
        KahluaTable cards = (KahluaTable) env.rawget("CARDS");
        System.out.println("Lua ok: " + patches.len() + " patches, " + (cards == null ? 0 : cards.len()) + " cards, tabs " + ((KahluaTable) env.rawget("TABS")).len());

        for (int i = 1; i <= patches.len(); i++) {
            KahluaTable p = (KahluaTable) patches.rawget(i);
            String id = (String) p.rawget("id");
            ShaderPatchHost.add(id, (String) p.rawget("files"), (String) p.rawget("find"), (String) p.rawget("replace"));
            ShaderPatchHost.setOn(id, true);
        }

        GLFW.glfwInit();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        long win = GLFW.glfwCreateWindow(64, 64, "pzoe", 0, 0);
        if (win == 0) throw new IllegalStateException("no GL window");
        GLFW.glfwMakeContextCurrent(win);
        GL.createCapabilities();
        String vendor = GL11.glGetString(GL11.GL_VENDOR);
        System.out.println("GL " + GL11.glGetString(GL11.GL_VERSION) + " / " + GL11.glGetString(GL11.GL_RENDERER)
            + " / " + vendor);
        String actualVendor = vendor.toLowerCase(Locale.ROOT).replace("ati technologies inc.", "amd");
        if (args.length > 2 && !actualVendor.contains(args[2].toLowerCase(Locale.ROOT))) {
            GLFW.glfwDestroyWindow(win);
            GLFW.glfwTerminate();
            throw new IllegalStateException("Required GL vendor " + args[2] + ", found " + vendor);
        }

        int failures = 0;
        // Defaults, then every value at the far end of its range
        for (String pass : new String[] {"defaults", "extremes", "gsnowlow", "gsnowmed", "hazeoff", "igpu", "beamsfog"}) {
            if (pass.equals("igpu")) run(t, env, "igpu", "MPOptim.Settings.Hardware = function() return {} end MPOptim.Settings.IsIntegratedGpu = function() return true end DEFAULTS.PZOE_GroundSnowQuality = 1");
            if (pass.equals("extremes")) run(t, env, "extremes", "for k, v in pairs(EXTREMES) do DEFAULTS[k] = v end");
            if (pass.equals("beamsfog")) run(t, env, "beamsfog", "DEFAULTS.PZOE_LightBeams = true DEFAULTS.PZOE_GroundFog = true DEFAULTS.PZOE_FogSim = 1 DEFAULTS.PZOE_WindowGlow = true DEFAULTS.PZOE_Trails = true");
            if (pass.equals("hazeoff")) run(t, env, "hazeoff", "DEFAULTS.PZOE_HeatHaze = 0 DEFAULTS.PZOE_GroundSnowQuality = 3");
            if (pass.equals("gsnowlow")) run(t, env, "gsnowlow", "DEFAULTS.PZOE_GroundSnowQuality = 1");
            if (pass.equals("gsnowmed")) run(t, env, "gsnowmed", "DEFAULTS.PZOE_GroundSnowQuality = 2");
            run(t, env, "defines", "OUT = {} for n, d in pairs(DEFINES) do OUT[n] = d.value(MPOptim.Config.Get(d.setting)) end");
            KahluaTable out = (KahluaTable) env.rawget("OUT");
            for (var it = out.iterator(); it.advance(); ) {
                ShaderPatchHost.define(it.getKey().toString(), num(it.getValue()));
            }
            ShaderPatchHost.commit();
            System.out.println("-- " + pass + ": " + ShaderPatchHost.summary());
            failures += checkProgram("water_hq", "water_hq.frag", null);
            failures += checkProgram("water", "water.frag", null);
            failures += checkProgram("puddles_hq", "puddles_hq.frag", "puddles_common.frag.glsl");
            failures += checkProgram("puddles_mq", "puddles_mq.frag", "puddles_common.frag.glsl");
            failures += checkProgram("puddles_lq", "puddles_lq.frag", "puddles_common.frag.glsl");
            failures += checkProgram("screen", "screen.frag", null);
            failures += checkProgram("visibilityBlur", "visibilityBlur.frag", null);
            failures += checkProgram("chunkShader", "chunkShader.frag", null);
            failures += checkProgram("tileWithDepth", "tileWithDepth.frag", null);
            failures += checkProgram("seamFix2", "seamFix2.frag", null);
            failures += checkProgram("basicEffect", "basicEffect.frag", "basicEffect.vert");
            failures += checkProgram("basicEffect_static", "basicEffect.frag", "basicEffect_static.vert");
            failures += checkProgram("animalEffect", "animalEffect.frag", null);
            failures += checkProgram("opaqueWithDepth", "opaqueWithDepth.frag", null);
            failures += vehicles();
        }
        failures += water(patches);
        // Each chunk shader card on its own as well (they share a guarded header and an #ifdef)
        // PZOE_ChunkPost is always on in game
        String[][] subsets = {{"PZOE_ChunkPost"},
            {"PZOE_ChunkPost", "PZOE_PixelLightHead", "PZOE_PixelLight"}, {"PZOE_ChunkPost", "PZOE_FoliageSwayHead", "PZOE_FoliageSway"},
            {"PZOE_ChunkPost", "PZOE_AmbientOcclusion"}, {"PZOE_ChunkPost", "PZOE_GroundFog"},
            {"PZOE_ChunkPost", "PZOE_GroundFog", "PZOE_AmbientOcclusion"},
            {"PZOE_ChunkPost", "PZOE_GroundFog", "PZOE_PixelLightHead", "PZOE_PixelLight"},
            {"PZOE_ChunkPost", "PZOE_CloudShadows"}, {"PZOE_ChunkPost", "PZOE_SnowCover"},
            {"PZOE_ChunkPost", "PZOE_GroundFog", "PZOE_SnowCover"}, {"PZOE_ChunkPost", "PZOE_PixelLightHead", "PZOE_PixelLight", "PZOE_CloudShadows"},
            {"PZOE_ChunkPost", "PZOE_PixelLightHead", "PZOE_PixelLight", "PZOE_SnowCover"},
            {"PZOE_ChunkPost", "PZOE_CloudShadows", "PZOE_SnowCover", "PZOE_GroundFog", "PZOE_PixelLightHead", "PZOE_PixelLight",
                "PZOE_FoliageSwayHead", "PZOE_FoliageSway", "PZOE_AmbientOcclusion"}};
        for (String[] on : subsets) {
            for (int i = 1; i <= patches.len(); i++) {
                String id = (String) ((KahluaTable) patches.rawget(i)).rawget("id");
                ShaderPatchHost.setOn(id, java.util.Arrays.asList(on).contains(id));
            }
            ShaderPatchHost.commit();
            System.out.println("-- only " + String.join(", ", on));
            failures += checkProgram("chunkShader", "chunkShader.frag", null);
        }
        // Natural Ground: every row combination, and without the texture LOD extension line
        String[] ngCombos = {"0,0,0", "1,0,0", "0,1,0", "0,0,100", "1,1,0", "1,1,150"};
        for (String combo : ngCombos) {
            String[] v = combo.split(",");
            for (int i = 1; i <= patches.len(); i++) {
                String id = (String) ((KahluaTable) patches.rawget(i)).rawget("id");
                ShaderPatchHost.setOn(id, id.startsWith("PZOE_NaturalGround"));
            }
            run(t, env, "ng", "DEFAULTS.PZOE_NaturalTiling = " + v[0] + " DEFAULTS.PZOE_NaturalEdges = " + v[1]
                + " DEFAULTS.PZOE_NaturalDrift = " + v[2]);
            run(t, env, "defines", "OUT = {} for n, d in pairs(DEFINES) do OUT[n] = d.value(MPOptim.Config.Get(d.setting)) end");
            KahluaTable out = (KahluaTable) env.rawget("OUT");
            for (var it = out.iterator(); it.advance(); ) ShaderPatchHost.define(it.getKey().toString(), num(it.getValue()));
            for (boolean ext : new boolean[] {true, false}) {
                ShaderPatchHost.setOn("PZOE_NaturalGroundExt", ext);
                ShaderPatchHost.commit();
                System.out.println("-- natural ground tiling,edges,drift " + combo + (ext ? "" : " without the LOD extension"));
                failures += checkProgram("tileWithDepth", "tileWithDepth.frag", null);
                failures += checkProgram("seamFix2", "seamFix2.frag", null);
            }
        }
        String[][] vsubsets = {{"PZOE_ModelPost"}, {"PZOE_ModelPost", "PZOE_SnowVehiclesHead"}, {"PZOE_ModelPost", "PZOE_VehicleWearHead"},
            {"PZOE_ModelPost", "PZOE_SnowVehiclesHead", "PZOE_VehicleWearHead"}};
        for (String[] on : vsubsets) {
            for (int i = 1; i <= patches.len(); i++) {
                String id = (String) ((KahluaTable) patches.rawget(i)).rawget("id");
                boolean post = id.startsWith("PZOE_VehiclePost");
                ShaderPatchHost.setOn(id, post || java.util.Arrays.asList(on).contains(id));
            }
            ShaderPatchHost.commit();
            System.out.println("-- vehicles only " + String.join(", ", on));
            failures += vehicles();
        }
        // Bake passes: the attribute-less vertex shader PZO uses, plus each pass with the last committed defines
        KahluaTable bakes = (KahluaTable) env.rawget("BAKES");
        String vert = "#version 130\nvoid main()\n{\n    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
            + "    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n}\n";
        for (int i = 1; bakes != null && i <= bakes.len(); i++) {
            KahluaTable b = (KahluaTable) bakes.rawget(i);
            String id = (String) b.rawget("id");
            String frag = ShaderPatchHost.fillCommitted((String) b.rawget("frag"));
            int vs = compile(GL20.GL_VERTEX_SHADER, vert, "bake vertex"), fs = compile(GL20.GL_FRAGMENT_SHADER, frag, id);
            boolean ok = vs != 0 && fs != 0;
            if (ok) {
                int prog = GL20.glCreateProgram();
                GL20.glAttachShader(prog, vs);
                GL20.glAttachShader(prog, fs);
                GL20.glLinkProgram(prog);
                ok = GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) != 0;
                if (!ok) System.out.println("   LINK FAIL " + id + ": " + GL20.glGetProgramInfoLog(prog, 8192));
                GL20.glDeleteProgram(prog);
            }
            System.out.println("   bake pass " + id + ": " + (ok ? "ok" : "FAILED"));
            if (!ok) failures++;
        }
        GLFW.glfwDestroyWindow(win);
        GLFW.glfwTerminate();
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILURE(S)");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static int water(KahluaTable patches) throws Exception {
        int failures = waterCase(patches, null, true) + waterCase(patches, null, false);
        for (String setting : WATER) {
            failures += waterCase(patches, setting, true);
            failures += waterCase(patches, setting, false);
        }
        return failures;
    }

    private static int waterCase(KahluaTable patches, String setting, boolean everythingElse) throws Exception {
        for (int i = 1; i <= patches.len(); i++) {
            KahluaTable p = (KahluaTable) patches.rawget(i);
            boolean selected = setting != null && setting.equals(p.rawget("setting"));
            Object owner = p.rawget("setting");
            boolean shared = "PZOE_ChunkPost".equals(owner) || "PZOE_ModelPost".equals(owner);
            ShaderPatchHost.setOn((String) p.rawget("id"), shared || everythingElse != selected);
        }
        ShaderPatchHost.commit();
        System.out.println("-- water integration " + (everythingElse ? "all other cards on" : "all other cards off")
            + (setting == null ? "" : ", toggle " + setting));
        int failures = checkProgram("water_hq", "water_hq.frag", null) + checkProgram("water", "water.frag", null);
        if (setting == null || setting.equals("PZOE_WaterInteraction")) {
            failures += checkProgram("basicEffect", "basicEffect.frag", "basicEffect.vert");
            failures += checkProgram("basicEffect_static", "basicEffect.frag", "basicEffect_static.vert");
        }
        if (setting == null || setting.equals("PZOE_UnderwaterView")) {
            failures += checkProgram("screen", "screen.frag", null);
        }
        return failures;
    }

    static int vehicles() throws Exception {
        String[][] veh = {{"vehicle.vert", "vehicle.frag"}, {"vehicle_static.vert", "vehicle.frag"},
            {"vehicle_noreflect.vert", "vehicle_noreflect.frag"}, {"vehicle_noreflect_static.vert", "vehicle_noreflect.frag"},
            {"vehicle_multiuv.vert", "vehicle_multiuv.frag"}, {"vehicle_multiuv_static.vert", "vehicle_multiuv.frag"},
            {"vehicle_multiuv_noreflect.vert", "vehicle_multiuv_noreflect.frag"},
            {"vehicle_multiuv_noreflect_static.vert", "vehicle_multiuv_noreflect.frag"},
            {"vehicle_norandom_multiuv_static.vert", "vehicle_norandom_multiuv.frag"},
            {"vehicle_norandom_multiuv_noreflect.vert", "vehicle_norandom_multiuv_noreflect.frag"},
            {"vehicle_norandom_multiuv_noreflect_static.vert", "vehicle_norandom_multiuv_noreflect.frag"},
            {"vehicle_multiuv_vva.vert", "vehicle_multiuv_vva.frag"}, {"vehicle_multiuv_vva_static.vert", "vehicle_multiuv_vva.frag"},
            {"vva_fixetex_static.vert", "vva_fixetex.frag"}, {"vva_armor.vert", "vva_armor.frag"}, {"vva_armor_static.vert", "vva_armor.frag"},
            {"damn_vehicle_shader.vert", "damn_vehicle_shader.frag"}, {"damn_vehicle_shader_static.vert", "damn_vehicle_shader.frag"},
            {"damn_vehicle_noreflect_shader.vert", "damn_vehicle_noreflect_shader.frag"},
            {"damn_vehicle_noreflect_shader_static.vert", "damn_vehicle_noreflect_shader.frag"},
            {"damn_vehicle_tinted_shader.vert", "damn_vehicle_tinted_shader.frag"},
            {"damn_vehicle_tinted_shader_static.vert", "damn_vehicle_tinted_shader.frag"},
            {"damn_vehicle_solid_shader.vert", "damn_vehicle_solid_shader.frag"},
            {"damn_vehicle_solid_shader_static.vert", "damn_vehicle_solid_shader.frag"}};
        int f = 0;
        for (String[] v : veh) {
            if (!Files.exists(shaders.resolve(v[0])) || !Files.exists(shaders.resolve(v[1]))) continue;
            f += checkProgram(v[0].replace(".vert", ""), v[1], v[0]);
        }
        return f;
    }

    static String num(Object v) {
        if (v instanceof Double d) return Double.toString(d);
        return String.valueOf(v);
    }

    static void run(KahluaThread t, KahluaTable env, String name, String src) throws Exception {
        LuaClosure c = LuaCompiler.loadstring(src, name, env);
        Object[] r = t.pcall(c, new Object[0]);
        if (r.length == 0 || r[0] != Boolean.TRUE) {
            StringBuilder sb = new StringBuilder();
            for (Object o : r) sb.append(o).append(' ');
            throw new IllegalStateException(name + " failed: " + sb);
        }
    }

    // ShaderUnit.preProcessShaderFile: every line trimmed, #include "x" expands x.h, joined with the OS separator
    static String preprocess(String file, List<String> includes) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String line : Files.readAllLines(shaders.resolve(file), StandardCharsets.UTF_8)) {
            String l = line.trim();
            if (l.startsWith("#include \"") && l.endsWith("\"")) {
                String inc = l.substring(10, l.length() - 1).trim().toLowerCase();
                String parent = file.contains("/") ? file.substring(0, file.lastIndexOf('/')) + "/" : "";
                String full = parent + inc;
                if (!includes.contains(full)) {
                    includes.add(full);
                    sb.append("\r\n// Include begin\r\n").append(preprocess(full + ".h", includes)).append("\r\n// Include end\r\n\r\n");
                }
                continue;
            }
            sb.append(l).append("\r\n");
        }
        String s = sb.toString();
        int v = s.indexOf("#version");
        return v > 0 ? s.substring(v) : s;
    }

    static int compile(int type, String src, String what) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
            System.out.println("   COMPILE FAIL " + what + ":\n" + GL20.glGetShaderInfoLog(s, 8192));
            GL20.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    // A root file plus one extra unit per #include that has a .glsl, recursively, as ShaderUnit.compile does
    static void units(String file, List<String> out) throws Exception {
        if (out.contains(file)) return;
        out.add(file);
        List<String> inc = new ArrayList<>();
        preprocess(file, inc);
        for (String i : inc) {
            if (Files.exists(shaders.resolve(i + ".glsl"))) units(i + ".glsl", out);
        }
    }

    // Vanilla first: a failure there is the test rig, not the patch
    static int dumpN;

    static int checkProgram(String name, String frag, String vertFile) throws Exception {
        String vert = vertFile != null && vertFile.endsWith(".vert") ? vertFile : name + ".vert";
        int fails = 0;
        for (boolean patched : new boolean[] {false, true}) {
            List<String> ids = new ArrayList<>();
            int prog = GL20.glCreateProgram();
            boolean ok = true;
            List<Integer> compiled = new ArrayList<>();
            List<String> vs = new ArrayList<>(), fs = new ArrayList<>();
            units(vert, vs);
            units(frag, fs);
            for (int pass = 0; pass < 2; pass++) {
                int type = pass == 0 ? GL20.GL_VERTEX_SHADER : GL20.GL_FRAGMENT_SHADER;
                for (String f : pass == 0 ? vs : fs) {
                    String src = preprocess(f, new ArrayList<>());
                    if (patched) src = ShaderPatchHost.patchForTest(f, src, ids);
                    String dump = System.getProperty("pzoe.dump");
                    if (dump != null) {
                        java.nio.file.Files.createDirectories(Path.of(dump));
                        Files.writeString(Path.of(dump, String.format("%03d_%s_%s.%s", dumpN++, name, patched ? "patched" : "vanilla",
                            type == GL20.GL_VERTEX_SHADER ? "vert" : "frag")), src);
                    }
                    int s = compile(type, src, f + (patched ? " (patched)" : ""));
                    if (s == 0) ok = false;
                    else {
                        GL20.glAttachShader(prog, s);
                        compiled.add(s);
                    }
                }
            }
            if (ok) {
                GL20.glLinkProgram(prog);
                if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
                    System.out.println("   LINK FAIL " + name + ": " + GL20.glGetProgramInfoLog(prog, 8192));
                    ok = false;
                } else {
                    // The game validates right after linking with every sampler still on unit 0
                    // (ShaderProgram.compile); a failure there drops the shader for the session
                    GL20.glValidateProgram(prog);
                    if (GL20.glGetProgrami(prog, GL20.GL_VALIDATE_STATUS) == 0) {
                        System.out.println("   VALIDATE FAIL " + name + ": " + GL20.glGetProgramInfoLog(prog, 8192));
                        ok = false;
                    }
                }
            }
            GL20.glDeleteProgram(prog);
            for (int s : compiled) GL20.glDeleteShader(s);
            System.out.println("   " + name + (patched ? " patched " + ids : " vanilla") + ": " + (ok ? "ok" : "FAILED"));
            if (!ok && patched) fails++;
            if (!ok && !patched) {
                System.out.println("   (vanilla doesn't build in this rig; patched result for " + name + " not meaningful)");
                return 1;
            }
        }
        return fails;
    }

    static final String PRELUDE = String.join("\n",
        "PATCHES, DEFINES, TABS, CARDS, DEFAULTS, BAKES = {}, {}, {}, nil, {}, {}",
        "function require() end",
        "function print() end",
        "MPOptim = { Config = { AddDefaults = function(d) for k, v in pairs(d) do DEFAULTS[k] = v end end,",
        "  Get = function(k) return DEFAULTS[k] end },",
        "  GetText = function(k, e) return e end, Settings = { IsWeakGpu = function() return false end } }",
        "PZOApi = { addShaderPatch = function(m, p) PATCHES[#PATCHES + 1] = p return true end,",
        "  addBakePass = function(m, p) BAKES[#BAKES + 1] = p return true end,",
        "  addShaderDefine = function(n, d) DEFINES[n] = d return true end,",
        "  addEnhancementTab = function(t) TABS[#TABS + 1] = t return true end,",
        "  addSettings = function(e) CARDS = e return true end,",
        "  getShaderPatchStatus = function() return 'applied' end }",
        "EXTREMES = { PZOE_WaterLayers = 1, PZOE_SharpenAmount = 100, PZOE_Saturation = 130, PZOE_Contrast = 120, PZOE_Warmth = -10, PZOE_FilterMode = 2, PZOE_FilmicCurve = 100, PZOE_Vignette = 75, PZOE_Grain = 60, PZOE_WetStrength = 100, PZOE_AOStrength = 100, PZOE_AORadius = 6, PZOE_PuddleRipples = 200, PZOE_PuddleShine = 100, PZOE_PuddleSplash = true, PZOE_SwayStrength = 200, PZOE_FogDensity = 200, PZOE_FogHeight = 200, PZOE_LightGlow = 100, PZOE_FogQuality = 8, PZOE_AgXExposure = 120, PZOE_AgXLocal = true, PZOE_AgXLocalStrength = 100, PZOE_CloudStrength = 100, PZOE_SnowAmount = 200, PZOE_Trails = true, PZOE_VehicleSplash = true, PZOE_WindowGlow = true, PZOE_WindowGlowStrength = 200, PZOE_HeatHaze = 200, PZOE_WetGround = true, PZOE_CloudShadows = true, PZOE_GroundFog = true, PZOE_SnowCharsAmount = 200, PZOE_SnowVehiclesAmount = 200, PZOE_GroundSnow = true, PZOE_GroundSnowQuality = 3, PZOE_NaturalDrift = 150 }");
}


