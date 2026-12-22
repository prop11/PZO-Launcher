package com.pzoptimizer;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.jar.JarFile;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.*;
import zombie.core.textures.Texture;
import com.pzoptimizer.shaded.asm.*;
import com.pzoptimizer.shaded.asm.tree.*;
public final class OpaqueProbe {
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static final class Image extends Texture {
        final int id;
        Image(int id) { this.id=id; }
        public void bind() { GL11.glBindTexture(GL11.GL_TEXTURE_2D,id); }
    }
    // What the game's character slot does around a batch: attributes saved and put back, the batch closed
    static void draw(AhriOpaqueMeshRenderer renderer, List<AhriOpaqueMeshRenderer.Draw> draws, Matrix4f camera,
                     float[] lights, int count, float opacity, AhriPzoeModelProgram program) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        renderer.draw(draws, camera, lights, count, opacity, program);
        renderer.close();
        GL11.glPopAttrib();
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
    }
    static int pixel(int x, int y) {
        var buf = ByteBuffer.allocateDirect(4);
        GL11.glReadPixels(x,y,1,1,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,buf);
        return Byte.toUnsignedInt(buf.get(0)) << 16 | Byte.toUnsignedInt(buf.get(1)) << 8 | Byte.toUnsignedInt(buf.get(2));
    }
    static void rejectedPin(String install) throws Exception {
        String name=AhriOpaqueModelPatch.OWNER + ".class";
        try (var jar=new JarFile(install); var bytes=jar.getInputStream(jar.getJarEntry(name))) {
            byte[] stock=bytes.readAllBytes();
            byte[] hooked=AhriOpaqueModelPatch.transform(stock,stock,OpaqueProbe.class.getClassLoader());
            require(hooked!=null, "supported queue refused");
            var patched=new ClassNode();
            new ClassReader(hooked).accept(patched,0);
            int saves=0;
            for (var i : AsmSupport.findMethod(patched,"performRenderCharacter","()V").instructions) {
                if (!(i instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode call)) continue;
                require(!call.name.contains("ClientAttrib"), "slot still saves the client state itself");
                if (call.name.equals("pushClient") || call.name.equals("popClient")) saves++;
            }
            require(saves==2, "client state hooks missing");
            var node=new ClassNode();
            new ClassReader(stock).accept(node,0);
            AsmSupport.findMethod(node,"performRenderCharacter","()V").instructions.insert(new InsnNode(Opcodes.NOP));
            var out=new ClassWriter(0);
            node.accept(out);
            byte[] modified=out.toByteArray();
            require(AhriOpaqueModelPatch.transform(modified,modified,OpaqueProbe.class.getClassLoader())==null, "modified queue accepted");
        }
    }
    static int linkStockShader() throws Exception {
        var shaders = java.nio.file.Path.of("media/shaders");
        String vertex = java.nio.file.Files.readString(shaders.resolve("basicEffect_static.vert"));
        String fragment = java.nio.file.Files.readString(shaders.resolve("basicEffect.frag"));
        String math = java.nio.file.Files.readString(shaders.resolve("util/math.glsl")).replaceFirst("#version [0-9]+", "");
        String hue = java.nio.file.Files.readString(shaders.resolve("util/hueShift.glsl"))
            .replaceFirst("#version [0-9]+", "").replace("#include \"math\"", "");
        fragment = fragment.replace("#include \"util/math\"", math).replace("#include \"util/hueShift\"", hue);
        int program = GL20C.glCreateProgram();
        for (int type : new int[]{GL20C.GL_VERTEX_SHADER,GL20C.GL_FRAGMENT_SHADER}) {
            int shader = GL20C.glCreateShader(type);
            GL20C.glShaderSource(shader, type == GL20C.GL_VERTEX_SHADER ? vertex : fragment);
            GL20C.glCompileShader(shader);
            require(GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) != 0, GL20C.glGetShaderInfoLog(shader));
            GL20C.glAttachShader(program, shader);
        }
        GL20C.glLinkProgram(program);
        require(GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(program));
        return program;
    }
    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Throwable t) {
            // The engine logger takes over uncaught exceptions and keeps the trace to itself
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Throwable {
        Class.forName(AhriOpaqueModelPatch.OWNER.replace('/','.'),false,OpaqueProbe.class.getClassLoader());
        require(GLFW.glfwInit(),"GLFW init");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        long window=GLFW.glfwCreateWindow(64,64,"Ahri opaque model correctness",0,0);
        require(window!=0,"hidden GL context");
        try {
            GLFW.glfwMakeContextCurrent(window);
            // PZOE asks the game's window what the driver can do
            org.lwjglx.opengl.Display.capabilities = GL.createCapabilities();
            require(GL.getCapabilities().OpenGL45,"OpenGL 4.5");
            GL11.glViewport(0,0,64,64);
            GL11.glClearColor(0,0,0,1);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT|GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glEnable(GL11.GL_CULL_FACE);
            GL11.glCullFace(GL11.GL_FRONT);
            int previousArray=GL45C.glCreateVertexArrays();
            GL30C.glBindVertexArray(previousArray);
            int white=GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D,white);
            var rgba=ByteBuffer.allocateDirect(4);
            rgba.put((byte)255).put((byte)255).put((byte)255).put((byte)255).flip();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL11.GL_RGBA8,1,1,0,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,rgba);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_MIN_FILTER,GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D,GL11.GL_TEXTURE_MAG_FILTER,GL11.GL_NEAREST);
            int previousTexture=GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D,previousTexture);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            int verts=GL45C.glCreateBuffers(), idx=GL45C.glCreateBuffers();
            GL45C.glNamedBufferData(verts,new float[]{-.32f,-.5f,0,0,1,0,0,0, .32f,-.5f,0,0,1,0,1,0, 0,.55f,0,0,1,0,.5f,1},GL15.GL_STATIC_DRAW);
            GL45C.glNamedBufferData(idx,new int[]{0,1,2},GL15.GL_STATIC_DRAW);
            var renderer=new AhriOpaqueMeshRenderer();
            require(renderer.ownsContext(),"wrong owner context");
            var image=new Image(white);
            Matrix4f left=new Matrix4f().translation(-.49f,0,0).transpose();
            Matrix4f right=new Matrix4f().translation(.49f,0,0).transpose();
            var a=new AhriOpaqueMeshRenderer.Draw(verts,idx,3,32,0,12,24,image,left,1,.35f,0,1,1,.5f,.25f,.125f,1,1,1,null,null);
            var b=new AhriOpaqueMeshRenderer.Draw(verts,idx,3,32,0,12,24,image,right,1,.4f,0,1,1,.125f,.5f,.25f,1,1,1,null,null);
            var farther=new AhriOpaqueMeshRenderer.Draw(verts,idx,3,32,0,12,24,image,left,1,.8f,0,1,1,1,0,0,1,1,1,null,null);
            OpaqueProbe.draw(renderer, List.of(a,b,farther),new Matrix4f(),new float[30],0,1f,null);
            require(pixel(16,32)==0x804020,"left material or depth mismatch " + Integer.toHexString(pixel(16,32)));
            require(pixel(48,32)==0x208040,"right material mismatch " + Integer.toHexString(pixel(48,32)));
            require(pixel(32,32)==0,"draw escaped bounds");
            // A batch ends like the stock character draw: no vertex array, the default program, unit 0, cache reset
            require(GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING)==0, "vertex array left bound");
            require(GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM)==zombie.core.SceneShaderStore.defaultShaderId, "default program not bound");
            require(GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE)==GL13.GL_TEXTURE0,"unit 0 not active");
            require(zombie.core.textures.Texture.lastTextureID==-1,"game texture cache not reset");
            require(GL11.glIsEnabled(GL11.GL_CULL_FACE) && !GL11.glIsEnabled(GL11.GL_DEPTH_TEST)
                && GL11.glGetInteger(GL11.GL_CULL_FACE_MODE)==GL11.GL_FRONT,"enable/cull state not restored");
            require(GL11.glGetError()==GL11.GL_NO_ERROR,"OpenGL error");
            var zfs = zombie.ZomboidFileSystem.instance;
            var relative = zombie.ZomboidFileSystem.class.getDeclaredField("relativeMap");
            relative.setAccessible(true);
            @SuppressWarnings("unchecked")
            var map = (java.util.Map<String,String>) relative.get(zfs);
            String shaderPath = "media/shaders/basicEffect_static.vert";
            map.put(shaderPath.toLowerCase(java.util.Locale.ROOT), shaderPath.toLowerCase(java.util.Locale.ROOT));
            var stock = AhriOpaqueModelPass.class.getDeclaredMethod("stockSource", String.class, String.class);
            stock.setAccessible(true);
            require(Boolean.TRUE.equals(stock.invoke(null,"basicEffect_static.vert",
                "18bf18fb879ad7357de3c67fe5d099fd9e34c5eb205bed4da7171f77eb0a2f82")), "installed shader source check");
            zfs.activeFileMap.put(shaderPath.toLowerCase(java.util.Locale.ROOT), "media/shaders/basicEffect.frag");
            require(Boolean.FALSE.equals(stock.invoke(null,"basicEffect_static.vert","18bf18fb879ad7357de3c67fe5d099fd9e34c5eb205bed4da7171f77eb0a2f82")), "mod shader override accepted");

            zfs.activeFileMap.remove(shaderPath.toLowerCase(java.util.Locale.ROOT));
            for (String asset : List.of(shaderPath, "media/shaders/basicEffect.vert", "media/shaders/basicEffect.frag",
                    "media/shaders/util/math.glsl", "media/shaders/util/hueShift.glsl")) {
                map.put(asset.toLowerCase(java.util.Locale.ROOT), asset);
            }
            var stockShader = new zombie.core.skinnedmodel.shader.Shader("basicEffect", true, false);
            int stockProgram = linkStockShader();
            GL20C.glUseProgram(stockProgram);
            for (int i = 0; i < 5; i++) {
                for (String type : List.of("Direction", "Colour")) {
                    var location = stockShader.getClass().getDeclaredField("light" + i + type);
                    location.setAccessible(true);
                    location.setInt(stockShader, GL20C.glGetUniformLocation(stockProgram, "Light" + i + type));
                }
            }
            var slot = new zombie.core.skinnedmodel.model.ModelSlotRenderData();
            float[] lighting = new float[30];
            java.util.Random random = new java.util.Random(83);
            for (int scenario = 0; scenario < 40; scenario++) {
                slot.animPlayerAngle = scenario % 4 == 1 ? Float.NaN : random.nextFloat(-3.14f, 3.14f);
                slot.x = 101.25f;
                slot.y = 51.5f;
                slot.z = 1.25f;
                for (int i = 0; i < 5; i++) {
                    var light = slot.effectLights[i];
                    light.x = (Float.isNaN(slot.animPlayerAngle) ? 0 : slot.x) + random.nextFloat(-3, 3);
                    light.y = (Float.isNaN(slot.animPlayerAngle) ? 0 : slot.y) + random.nextFloat(-3, 3);
                    light.z = (Float.isNaN(slot.animPlayerAngle) ? 0 : slot.z) + random.nextFloat(-3, 3);
                    if (scenario % 4 == 2 && i == 4) {
                        light.x = slot.x; light.y = slot.y; light.z = slot.z;
                    }
                    if (i == 1) light.x = Float.isNaN(slot.animPlayerAngle) ? 2 : slot.x + 2;
                    light.radius = i == 0 ? 0 : i == 1 ? 1 : 10;
                    light.r = .8f; light.g = .3f; light.b = 1.5f;
                    stockShader.setLight(i, light.x, light.y, light.z, light.r, light.g, light.b,
                        light.radius, slot.animPlayerAngle, slot.x, slot.y, slot.z, null);
                }
                require(AhriModelLighting.collect(slot, lighting) == 5, "wrong light slot span");
                for (int i = 0; i < 5; i++) {
                    for (int type = 0; type < 2; type++) {
                        float[] stockValues = new float[3];
                        String name = "Light" + i + (type == 0 ? "Direction" : "Colour");
                        int uniform = GL20C.glGetUniformLocation(stockProgram, name);
                        require(uniform >= 0, "missing stock uniform " + name);
                        GL20C.glGetUniformfv(stockProgram, uniform, stockValues);
                        for (int c = 0; c < 3; c++) {
                            require(Math.abs(stockValues[c] - lighting[i * 6 + type * 3 + c]) < 0.00001f,
                                name + " mismatch for input case " + scenario);
                        }
                    }
                }
            }
            slot.effectLights[4].x = Float.POSITIVE_INFINITY;
            require(AhriModelLighting.collect(slot, lighting) == AhriModelLighting.UNSUPPORTED, "accepted invalid light");
            GL20C.glUseProgram(0);
            float[] colorLights = {0,1,0,.5f,.25f,.125f, 0,-1,0,1,1,1, 0,1,0,.25f,.25f,1};
            var tinted = new AhriOpaqueMeshRenderer.Draw(verts,idx,3,32,0,12,24,image,left,
                1,.35f,0,1,1,.5f,.25f,.125f,.5f,.5f,.5f,null,null);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT|GL11.GL_DEPTH_BUFFER_BIT);
            OpaqueProbe.draw(renderer, List.of(tinted),new Matrix4f(),colorLights,3,1f,null);
            require(pixel(16,32)==0x806080,"lit tint, directional rejection or clamp mismatch: " + Integer.toHexString(pixel(16,32)));
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT|GL11.GL_DEPTH_BUFFER_BIT);
            OpaqueProbe.draw(renderer, List.of(tinted),new Matrix4f(),colorLights,0,1f,null);
            require(pixel(16,32)==0x402010,"light uniform leaked into ambient-only slot");
            require(GL11.glGetError()==GL11.GL_NO_ERROR,"OpenGL error after light pass");
            SubmissionProbe.check();
            SkinProbe.check(renderer, a, image, idx);
            AdapterProbe.check(args, renderer, verts, idx, left, right);
            rejectedPin(args[0]);
            HeldProbe.check(args[0]);
            PassProbe.check(renderer, verts, idx, image, left);
            WorldStatsProbe.check(args[0]);
            LayoutProbe.check();
            TreeBatchProbe.check(args[0]);
            ShadowBatchProbe.check(args[0]);
            VisPolyProbe.check(args[0]);
            com.pzoptimizer.pzoe.DynamicLightsProbe.check();
            SpriteShaderProbe.check(args[0]);
            FastPathProbe.check();
            ProfilerAhriProbe.check();
            FilterRedirectProbe.check();
            System.out.println("PASS: stock light uniform parity, multilight GLSL pixels, clamping, tint, and ambient reset");
            System.out.println("PASS: Ahri shader, ordered mesh queue, depth and tint, GL state restoration, modified-build fallback");
        } finally {
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }
}



