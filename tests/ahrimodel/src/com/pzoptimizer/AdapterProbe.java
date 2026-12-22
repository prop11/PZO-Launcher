package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.KahluaTable;
import com.pzoptimizer.pzoe.PzoeExtension;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;

final class AdapterProbe {
    static void check(String[] args, AhriOpaqueMeshRenderer renderer, int verts, int idx,
                      Matrix4f left, Matrix4f right) throws Exception {
        var near = mesh(verts, idx, image(0,255,0,128), left, .3f, null);
        var far = mesh(verts, idx, image(0,0,255,255), left, .6f, null);
        var hole = mesh(verts, idx, image(255,0,0,2), right, .3f, null);
        var behind = mesh(verts, idx, image(0,0,255,255), right, .6f, null);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(near, far, hole, behind), new Matrix4f(), new float[30], 0,1f, null);
        require(OpaqueProbe.pixel(16,32) == 0x008000, "partial texture alpha blends and writes depth");
        require(OpaqueProbe.pixel(48,32) == 0x0000ff, "texture cutout leaves color and depth untouched");
        require(!GL11C.glIsEnabled(GL11C.GL_BLEND), "blend state not restored");
        var faded = mesh(verts,idx,image(255,0,0,255),left,.3f,null);
        var belowCutoff = mesh(verts,idx,image(255,0,0,64),right,.3f,null);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(faded),new Matrix4f(),new float[30],0,.4f,null);
        OpaqueProbe.draw(renderer, List.of(belowCutoff),new Matrix4f(),new float[30],0,.02f,null);
        OpaqueProbe.draw(renderer, List.of(far,behind),new Matrix4f(),new float[30],0,1f,null);
        require(OpaqueProbe.pixel(16,32)==0x290000,"faded surface color or depth mismatch");
        require(OpaqueProbe.pixel(48,32)==0x0000ff,"faded alpha cutoff wrote depth");


        Path lua = Path.of(args[1]);
        PzoeShaderCheck.shaders = Path.of("media/shaders");
        var platform = J2SEPlatform.getInstance();
        var env = platform.newEnvironment();
        var thread = new KahluaThread(platform, env);
        thread.debugOwnerThread = Thread.currentThread();
        PzoeShaderCheck.run(thread,env,"prelude",PzoeShaderCheck.PRELUDE);
        for (String path : List.of("shared/PZOE_Shaders.lua","shared/PZOE_ModelSnow.lua","shared/PZOE_Gore.lua",
                "client/PZOE_Settings.lua")) {
            if (path.contains("Gore")) PzoeShaderCheck.run(thread,env,"gore on","PZOE.GoreEnabled = function() return true end");
            PzoeShaderCheck.run(thread,env,path,Files.readString(lua.resolve(path)));
        }
        var patches = (KahluaTable)env.rawget("PATCHES");
        for (int i = 1; i <= patches.len(); i++) {
            var p = (KahluaTable) patches.rawget(i);
            String id = (String)p.rawget("id");
            ShaderPatchHost.add(id,(String)p.rawget("files"),(String)p.rawget("find"),(String)p.rawget("replace"));
            // These compare Ahri with the game's program, and the materials only show through Ahri (MaterialProbe)
            ShaderPatchHost.setOn(id,!id.equals("PZOE_MaterialsHead"));
        }
        PzoeShaderCheck.run(thread,env,"defines","OUT = {} for n, d in pairs(DEFINES) do OUT[n] = d.value(MPOptim.Config.Get(d.setting)) end");
        var out = (KahluaTable)env.rawget("OUT");
        for (var it = out.iterator(); it.advance();) ShaderPatchHost.define(it.getKey().toString(), PzoeShaderCheck.num(it.getValue()));
        ShaderPatchHost.define("PZOE_WET_CHARS_AMOUNT","1.0");
        ShaderPatchHost.commit();
        require(ShaderPatchHost.ahriModelMaterial() == ShaderPatchHost.AhriModelMaterial.PZOE, "PZOE cards rejected");
        ShaderPatchHost.add("foreign","basicEffect.frag","x","y");
        ShaderPatchHost.setOn("foreign",true);
        ShaderPatchHost.commit();
        require(ShaderPatchHost.ahriModelMaterial() == ShaderPatchHost.AhriModelMaterial.UNSUPPORTED, "foreign shader should fall back");
        ShaderPatchHost.setOn("foreign",false);
        ShaderPatchHost.commit();

        int source = GL20C.glCreateProgram();
        var ids = new ArrayList<String>();
        attach(source,"basicEffect_static.vert", GL20C.GL_VERTEX_SHADER,ids);
        attach(source,"basicEffect.frag", GL20C.GL_FRAGMENT_SHADER,ids);
        GL20C.glLinkProgram(source);
        require(GL20C.glGetProgrami(source,GL20C.GL_LINK_STATUS)!=0,GL20C.glGetProgramInfoLog(source));
        require(ids.containsAll(List.of("PZOE_WetChars","PZOE_SnowChars","PZOE_ModelLightHead","PZOE_GoreFBody")), ids.toString());
        var extension = new PzoeExtension();
        require(extension.supportsAhriModelMaterials(), "missing PZOE adapter");
        var program = new AhriPzoeModelProgram(source,extension);
        require(program.usesLightTexture,"missing PZOE model light sampler");
        GL20C.glDeleteProgram(source);
        var wanted = Class.forName("com.pzoptimizer.pzoe.ModelSnow").getDeclaredField("wanted");
        wanted.setAccessible(true);
        wanted.setBoolean(null,true);
        var dry = new ModelInstanceRenderData();
        var wet = new ModelInstanceRenderData();
        wet.properties.SetVector4("PZOWetModel",1f,0f,0f,0f);
        var tex = image(128,128,128,255);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        var previous = image(255,255,255,255);
        var lightMap = image(90,120,180,255);
        var pixelLight = Class.forName("com.pzoptimizer.pzoe.PixelLight");
        var texId = pixelLight.getDeclaredField("texId");
        texId.setAccessible(true);
        ((int[])texId.get(null))[0] = lightMap.id;
        var texRing = pixelLight.getDeclaredField("texRing");
        texRing.setAccessible(true);
        ((int[])texRing.get(null))[0] = 4;
        var atmos = pixelLight.getDeclaredField("atmos");
        atmos.setAccessible(true);
        atmos.setBoolean(null,true);
        zombie.characters.IsoPlayer.numPlayers = 1;
        GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
        previous.bind();
        GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
        OpaqueProbe.draw(renderer, List.of(mesh(verts,idx,tex,left,.3f,wet),mesh(verts,idx,tex,right,.3f,dry)),
            new Matrix4f(), new float[30], 0,1f, program);
        int wetPixel = OpaqueProbe.pixel(16,32), dryPixel = OpaqueProbe.pixel(48,32);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts,idx,tex,left,.3f,dry),mesh(verts,idx,tex,right,.3f,wet)),
            new Matrix4f(), new float[30], 0,1f, program);
        int dryLeft = OpaqueProbe.pixel(16,32), wetRight = OpaqueProbe.pixel(48,32);
        require(dryPixel > 0 && dryLeft == dryPixel && wetPixel == wetRight && wetPixel != dryPixel,
            "PZOE wet material or per-model reset failed " + Integer.toHexString(wetPixel) + " / " + Integer.toHexString(dryPixel));
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts,idx,tex,left,.3f,dry),mesh(verts,idx,tex,right,.3f,dry)),
            new Matrix4f(), new float[30], 0,1f, program);
        require(OpaqueProbe.pixel(16,32) == dryPixel && OpaqueProbe.pixel(48,32) == dryPixel,
            "PZOE wet value leaked to the next draw");
        require(GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE)==GL13C.GL_TEXTURE0, "PZOE left another unit active");
        checkWetLightSlotParity(renderer, program, tex, verts, idx, left, wet);
        packedMaterial(extension,renderer,program,tex,verts,idx,left,right,wetPixel,dryPixel);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        var fadedPzoe = mesh(verts,idx,tex,left,.3f,dry);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(fadedPzoe),new Matrix4f(),new float[30],0,.5f,program);
        int fadedPzoePixel = OpaqueProbe.pixel(16,32);
        int red = (dryPixel >> 16) & 255;
        int fadedRed = (fadedPzoePixel >> 16) & 255;
        require(Math.abs(fadedRed - red*.25f) <= 1f,"PZOE fade alpha mismatch");
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(fadedPzoe),new Matrix4f(),new float[30],0,1f,program);
        require(OpaqueProbe.pixel(16,32)==dryPixel,"faded alpha leaked into opaque draw");
        System.out.println("PASS: native and PZOE character fades preserve blending, cutoff and depth");
        verifyUniformChanges(renderer,program,tex,verts,idx,left,right,wet,dry);
        PzoeSkinProbe.check(renderer,extension,tex,idx,wet,dry);
        if (Boolean.getBoolean("pzo.variants")) VariantProbe.run();
        ChunkKeptProbe.check(extension);
        int goreA = modelProgram(), goreB = modelProgram();
        require(goreA != goreB, "gore check needs two programs");
        com.pzoptimizer.pzoe.GoreUploadProbe.check(goreA, goreB);
        GL20C.glDeleteProgram(goreA);
        GL20C.glDeleteProgram(goreB);
        com.pzoptimizer.pzoe.EyeProbe.check();
        com.pzoptimizer.pzoe.ShadowMaskProbe.check();
        ZombieProbe.check(renderer,extension,tex,idx);
        var everyPatch = new ArrayList<String>();
        for (int i = 1; i <= patches.len(); i++) everyPatch.add((String)((KahluaTable)patches.rawget(i)).rawget("id"));
        MaterialProbe.check(everyPatch);
        program.close();
        require(GL11C.glGetError()==GL11C.GL_NO_ERROR, "adapter OpenGL error");
        ShaderPatchHost.reset();
        ShaderPatchHost.add("worldOnly","worldshader.frag","x","y");
        ShaderPatchHost.setOn("worldOnly",true);
        ShaderPatchHost.commit();
        require(ShaderPatchHost.ahriModelMaterial()==ShaderPatchHost.AhriModelMaterial.STOCK, "unrelated shader blocked Ahri");
        System.out.println("PASS: texture blending, cutout depth, real PZOE shader linking and wet material, state restoration and shader gating (" + ids.size() + " applied patches)");
    }

    private static void verifyUniformChanges(AhriOpaqueMeshRenderer r, AhriPzoeModelProgram p,
            OpaqueProbe.Image tex,int v,int i,Matrix4f left,Matrix4f right, ModelInstanceRenderData wet,
            ModelInstanceRenderData dry) throws Exception {
        var hash = java.security.MessageDigest.getInstance("SHA-256");
        var first = new AhriOpaqueMeshRenderer.Draw(v,i,3,32,0,12,24,tex,left,.87f,.7f,0,1,1,.2f,.3f,.45f,.6f,.8f,.95f,wet,null);
        var second = new AhriOpaqueMeshRenderer.Draw(v,i,3,32,0,12,24,tex,right,1,.4f,0,.7f,.8f,.5f,.6f,.7f,1,.4f,.6f,dry,null);
        var lights = new float[30];
        lights[1] = 1f;
        lights[3] = .22f; lights[4] = .30f; lights[5] = .42f;
        var alternateCamera = new Matrix4f().translation(.08f,0f,0f);
        capture(r,p,first,second,lights,1,new Matrix4f(),hash);
        capture(r,p,first,second,lights,1,new Matrix4f(),hash);
        capture(r,p,second,first,lights,1,alternateCamera,hash);
        capture(r,null,first,second,lights,1,new Matrix4f(),hash);
        capture(r,p,first,second,lights,0,alternateCamera,hash);
        lights[1] = -1f;
        lights[3] = .8f; lights[4] = .3f; lights[5] = .1f;
        capture(r,p,first,second,lights,1,alternateCamera,hash);
        lights[1] = 1f;
        capture(r,p,first,second,lights,1,new Matrix4f(),hash);
        capture(r,p,second,first,lights,0,new Matrix4f(),hash);
        System.out.println("Uniform sequence pixels and depth " + java.util.HexFormat.of().formatHex(hash.digest()));
    }

    private static void capture(AhriOpaqueMeshRenderer r, AhriPzoeModelProgram p,
            AhriOpaqueMeshRenderer.Draw a, AhriOpaqueMeshRenderer.Draw b, float[] lights, int n,
            Matrix4f camera, java.security.MessageDigest hash) {
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(r, List.of(a,b),camera,lights,n,1f,p);
        var buffer = ByteBuffer.allocateDirect(64*64*4);
        GL11C.glReadPixels(0,0,64,64,GL11C.GL_RGBA,GL11C.GL_UNSIGNED_BYTE,buffer);
        hash.update(buffer);
        buffer.clear();
        GL11C.glReadPixels(0,0,64,64,GL11C.GL_DEPTH_COMPONENT,GL11C.GL_FLOAT,buffer);
        hash.update(buffer);
    }

    private static int modelProgram() throws Exception {
        int program = GL20C.glCreateProgram();
        attach(program,"basicEffect_static.vert", GL20C.GL_VERTEX_SHADER,new ArrayList<>());
        attach(program,"basicEffect.frag", GL20C.GL_FRAGMENT_SHADER,new ArrayList<>());
        GL20C.glLinkProgram(program);
        require(GL20C.glGetProgrami(program,GL20C.GL_LINK_STATUS)!=0,GL20C.glGetProgramInfoLog(program));
        return program;
    }

    static void attach(int program, String file, int stage, List<String> ids) throws Exception {
        var units = new ArrayList<String>();
        PzoeShaderCheck.units(file, units);
        for (String unit : units) {
            String source = PzoeShaderCheck.preprocess(unit,new ArrayList<>());
            int shader = PzoeShaderCheck.compile(stage,ShaderPatchHost.patchForTest(unit,source,ids),unit);
            require(shader!=0,unit);
            GL20C.glAttachShader(program,shader);
            GL20C.glDeleteShader(shader);
        }
    }

    // Regression for storm silhouette parity: PZOE_WetChars reads Light0Direction directly, so an empty or attenuated
    // slot 0 must stay at slot 0 rather than letting slot 3 compact into Light0Direction.
    private static void checkWetLightSlotParity(AhriOpaqueMeshRenderer renderer, AhriPzoeModelProgram program,
            OpaqueProbe.Image tex, int verts, int idx, Matrix4f left, ModelInstanceRenderData wet) {
        var slot = new zombie.core.skinnedmodel.model.ModelSlotRenderData();
        slot.animPlayerAngle = 0f;
        slot.x = 10f; slot.y = 10f; slot.z = 0f;
        // Slot 0 empty (stock sends Light0Direction = (0, 1, 0), colour = 0), slot 3 active sideways
        slot.effectLights[0].radius = 0;
        slot.effectLights[3].set(12f, 10f, 0f, 0.4f, 0.4f, 0.4f, 10);
        float[] collected = new float[30];
        int count = AhriModelLighting.collect(slot, collected);
        require(count == 4, "expected light span 4 with slot 3 active, got " + count);
        require(collected[0] == 0f && collected[1] == 1f && collected[2] == 0f
            && collected[3] == 0f && collected[4] == 0f && collected[5] == 0f,
            "slot 0 was compacted instead of keeping stock (0,1,0) direction");
        float[] stockLike = new float[30];
        for (int i = 0; i < 5; i++) stockLike[i * 6 + 1] = 1f;
        System.arraycopy(collected, 18, stockLike, 18, 6);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts, idx, tex, left, .3f, wet)), new Matrix4f(), collected, count, 1f, program);
        int ahriPixel = OpaqueProbe.pixel(16, 32);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts, idx, tex, left, .3f, wet)), new Matrix4f(), stockLike, 5, 1f, program);
        int stockPixel = OpaqueProbe.pixel(16, 32);
        require(ahriPixel == stockPixel, "wet character Light0Direction parity mismatch: ahri="
            + Integer.toHexString(ahriPixel) + " stock=" + Integer.toHexString(stockPixel));
    }

    // PZOE's packed copy of its model values: what the main thread writes must draw like the named entries, and the
    // render thread must read the pack (a named entry changed behind its back is ignored)
    private static void packedMaterial(Object extension, AhriOpaqueMeshRenderer renderer, AhriPzoeModelProgram program,
            OpaqueProbe.Image tex, int verts, int idx, Matrix4f left, Matrix4f right, int wetPixel, int dryPixel) throws Exception {
        Class<?> snow = Class.forName("com.pzoptimizer.pzoe.ModelSnow", true, extension.getClass().getClassLoader());
        var packOf = snow.getDeclaredMethod("packOf", zombie.core.skinnedmodel.advancedanimation.AnimatedModel.AnimatedModelInstanceRenderData.class, boolean.class);
        var vec = snow.getDeclaredMethod("vec", zombie.core.skinnedmodel.advancedanimation.AnimatedModel.AnimatedModelInstanceRenderData.class,
            float[].class, int.class, String.class, float.class, float.class, float.class, float.class);
        packOf.setAccessible(true);
        vec.setAccessible(true);
        var packedWet = new ModelInstanceRenderData();
        vec.invoke(null, packedWet, packOf.invoke(null, packedWet, true), 1, "PZOWetModel", 1f, 0f, 0f, 0f);
        var packedDry = new ModelInstanceRenderData();
        vec.invoke(null, packedDry, packOf.invoke(null, packedDry, true), 1, "PZOWetModel", 0f, 0f, 0f, 0f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts,idx,tex,left,.3f,packedWet),mesh(verts,idx,tex,right,.3f,packedDry)),
            new Matrix4f(), new float[30], 0,1f, program);
        require(OpaqueProbe.pixel(16,32) == wetPixel && OpaqueProbe.pixel(48,32) == dryPixel,
            "packed PZOE values draw differently from named ones");
        packedWet.properties.SetVector4("PZOWetModel", 0f, 0f, 0f, 0f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        OpaqueProbe.draw(renderer, List.of(mesh(verts,idx,tex,left,.3f,packedWet)), new Matrix4f(), new float[30], 0,1f, program);
        require(OpaqueProbe.pixel(16,32) == wetPixel, "render thread read the named entry, not the pack");
    }

    private static AhriOpaqueMeshRenderer.Draw mesh(int vertices,int indices,OpaqueProbe.Image tex,Matrix4f matrix,
                                                     float depth,ModelInstanceRenderData data) {
        return new AhriOpaqueMeshRenderer.Draw(vertices,indices,3,32,0,12,24,tex,matrix,1,depth,0,1,1,1,1,1,1,1,1,data,null);
    }

    private static OpaqueProbe.Image image(int r,int g,int b,int a) {
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int id = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D,id);
        var rgba=ByteBuffer.allocateDirect(4);
        rgba.put((byte)r).put((byte)g).put((byte)b).put((byte)a).flip();
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D,0,GL11C.GL_RGBA8,1,1,0,GL11C.GL_RGBA,GL11C.GL_UNSIGNED_BYTE,rgba);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D,GL11C.GL_TEXTURE_MIN_FILTER,GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D,GL11C.GL_TEXTURE_MAG_FILTER,GL11C.GL_NEAREST);
        return new OpaqueProbe.Image(id);
    }

    private static void require(boolean ok,String message) { OpaqueProbe.require(ok,message); }
}
