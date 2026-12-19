package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.joml.Matrix4f;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;

final class SkinProbe {
    static void check(AhriOpaqueMeshRenderer renderer, AhriOpaqueMeshRenderer.Draw rigid,
                      OpaqueProbe.Image image, int indices) throws Exception {
        verifyGates(image);
        int vertices = GL45C.glCreateBuffers();
        GL45C.glNamedBufferData(vertices, new float[] {
            -.32f,-.5f,0,0,1,0,0,0,.25f,.75f,0,0,0,1,0,0,
             .32f,-.5f,0,0,1,0,1,0,.25f,.75f,0,0,0,1,0,0,
               0,.55f,0,0,1,0,.5f,1,.25f,.75f,0,0,0,1,0,0
        }, GL15C.GL_STATIC_DRAW);
        try (var mem = MemoryStack.stackPush()) {
            var palette = mem.mallocFloat(32);
            new Matrix4f().translation(.2f,0,0).transpose().get(0,palette);
            new Matrix4f().translation(.6f,0,0).transpose().get(16,palette);
            var skin = new AhriOpaqueMeshRenderer.Skin().set(32,48,palette);
            var animated = new AhriOpaqueMeshRenderer.Draw(vertices,indices,3,64,0,12,24,image,
                new Matrix4f(),1f,.35f,0,1,1,1,1,1,1,1,1,null,skin);
            int initialArray = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            OpaqueProbe.draw(renderer, List.of(animated),new Matrix4f(),new float[30],0,1f,null);
            byte[] actual = pixels();
            float depth = depth(48,32,mem);
            OpaqueProbe.require(OpaqueProbe.pixel(48,32)==0xffffff && OpaqueProbe.pixel(16,32)==0,
                "weighted skinning did not move the triangle");
            OpaqueProbe.require(palette.position()==0 && palette.limit()==32,"skinned draw moved the palette cursor");
            try {
                compareStock(vertices,indices,image,palette,actual,depth,mem);
            } finally {
                GL30C.glBindVertexArray(initialArray);
            }
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            OpaqueProbe.draw(renderer, List.of(animated,rigid),new Matrix4f(),new float[30],0,1f,null);
            OpaqueProbe.require(OpaqueProbe.pixel(48,32)==0xffffff && OpaqueProbe.pixel(16,32)==0x804020,
                "rigid/skin mode or vertex attributes leaked between draws");
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            OpaqueProbe.draw(renderer, List.of(rigid),new Matrix4f(),new float[30],0,1f,null);
            OpaqueProbe.require(OpaqueProbe.pixel(48,32)==0 && OpaqueProbe.pixel(16,32)==0x804020,
                "skinning state leaked into next batch");
            OpaqueProbe.require(GL11C.glGetError()==GL11C.GL_NO_ERROR,"skinning OpenGL error");
        } finally {
            GL15C.glDeleteBuffers(vertices);
        }
        System.out.println("PASS: two-bone weighted skinning matches Build 42 color and depth and preserves adjacent rigid draws");
    }

    private static void verifyGates(OpaqueProbe.Image image) throws Exception {
        var resolve=AhriOpaqueModelPass.class.getDeclaredMethod("resolvedTexture", zombie.core.textures.Texture.class);
        resolve.setAccessible(true);
        var composite=new zombie.characterTextures.CharacterSmartTexture();
        var dirty=zombie.core.textures.SmartTexture.class.getDeclaredField("dirty");
        dirty.setAccessible(true);
        composite.result=image;
        dirty.setBoolean(composite,true);
        OpaqueProbe.require(resolve.invoke(null,composite)==null,"dirty composite accepted");
        dirty.setBoolean(composite,false);
        OpaqueProbe.require(resolve.invoke(null,composite)==image,"ready composite was not reused");
        composite.result=null;
        OpaqueProbe.require(resolve.invoke(null,composite)==null,"missing composite image accepted");
        ShaderPatchHost.reset();
        ShaderPatchHost.add("SkinOnlyTest","basicEffect.vert","x","y");
        ShaderPatchHost.setOn("SkinOnlyTest",true);
        ShaderPatchHost.commit();
        OpaqueProbe.require(ShaderPatchHost.ahriModelMaterial()==ShaderPatchHost.AhriModelMaterial.STOCK
            && ShaderPatchHost.ahriSkinnedVertexPatched()
            && ShaderPatchHost.ahriSkinnedMaterial()==ShaderPatchHost.AhriModelMaterial.UNSUPPORTED,"skinned shader override gate");
        ShaderPatchHost.reset();
        ShaderPatchHost.commit();
        OpaqueProbe.require(!ShaderPatchHost.ahriSkinnedVertexPatched()
            && ShaderPatchHost.ahriSkinnedMaterial()==ShaderPatchHost.AhriModelMaterial.STOCK,"skinned shader override was not cleared");
    }

    private static void compareStock(int vertices, int indices, OpaqueProbe.Image image, java.nio.FloatBuffer palette,
            byte[] actual,float expectedDepth,MemoryStack mem) throws Exception {
        int program = GL20C.glCreateProgram();
        int array = GL45C.glCreateVertexArrays();
        PzoeShaderCheck.shaders = Path.of("media/shaders");
        String[] names = {"basicEffect.vert","basicEffect.frag"};
        for (int i=0; i<names.length; i++) {
            var files = new ArrayList<String>();
            PzoeShaderCheck.units(names[i],files);
            for (String name : files) {
                int stage = PzoeShaderCheck.compile(i==0 ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER,
                    PzoeShaderCheck.preprocess(name,new ArrayList<>()),name);
                OpaqueProbe.require(stage!=0,"stock shader stage failed");
                GL20C.glAttachShader(program,stage);
                GL20C.glDeleteShader(stage);
            }
        }
        GL20C.glLinkProgram(program);
        OpaqueProbe.require(GL20C.glGetProgrami(program,GL20C.GL_LINK_STATUS)==1,GL20C.glGetProgramInfoLog(program));
        for (int i=0; i<5; i++) {
            GL45C.glVertexArrayAttribFormat(array,i,new int[]{3,3,4,4,2}[i],GL11C.GL_FLOAT,false,
                new int[]{0,12,32,48,24}[i]);
            GL45C.glVertexArrayAttribBinding(array,i,0);
            GL45C.glEnableVertexArrayAttrib(array,i);
        }
        GL45C.glVertexArrayVertexBuffer(array,0,vertices,0,64);
        GL45C.glVertexArrayElementBuffer(array,indices);
        int previousUnit=GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int previousTex=GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11.glPushAttrib(GL11.GL_COLOR_BUFFER_BIT|GL11.GL_POLYGON_BIT|GL11.GL_ENABLE_BIT|GL11.GL_DEPTH_BUFFER_BIT);
        try {
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LESS);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL20C.glUseProgram(program);
            GL30C.glBindVertexArray(array);
            image.bind();
            GL20C.glUniform1i(u(program,"Texture"),0);
            GL20C.glUniformMatrix4fv(u(program,"ModelViewProjection"),false,new Matrix4f().get(mem.mallocFloat(16)));
            GL20C.glUniformMatrix4fv(u(program,"MatrixPalette[0]"),true,palette);
            GL20C.glUniform1f(u(program,"Alpha"),1);
            GL20C.glUniform1f(u(program,"FinalScale"),1);
            GL20C.glUniform1f(u(program,"targetDepth"),.35f);
            GL20C.glUniform2f(u(program,"UVScale"),1,1);
            GL20C.glUniform3f(u(program,"AmbientColour"),1,1,1);
            GL20C.glUniform3f(u(program,"TintColour"),1,1,1);
            for (int i=0;i<5;i++) {
                GL20C.glUniform3f(u(program,"Light"+i+"Direction"),0,1,0);
                GL20C.glUniform3f(u(program,"Light"+i+"Colour"),0,0,0);
            }
            GL11C.glDrawElements(GL11C.GL_TRIANGLES,3,GL11C.GL_UNSIGNED_INT,0L);
            OpaqueProbe.require(Arrays.equals(actual,pixels()),"Ahri color differs from stock skinning");
            OpaqueProbe.require(Math.abs(depth(48,32,mem)-expectedDepth)<1e-6f,"Ahri depth differs from stock skinning");
        } finally {
            GL20C.glUseProgram(0);
            GL20C.glDeleteProgram(program);
            GL30C.glDeleteVertexArrays(array);
            GL11.glPopAttrib();
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D,previousTex);
            GL13C.glActiveTexture(previousUnit);
        }
    }

    private static int u(int program,String name) { return GL20C.glGetUniformLocation(program,name); }
    private static byte[] pixels() {
        var scratch=ByteBuffer.allocateDirect(64*64*4);
        GL11C.glReadPixels(0,0,64,64,GL11C.GL_RGBA,GL11C.GL_UNSIGNED_BYTE,scratch);
        byte[] bytes=new byte[scratch.remaining()];
        scratch.get(bytes);
        return bytes;
    }
    private static float depth(int x,int y,MemoryStack mem) {
        var b=mem.mallocFloat(1);
        GL11C.glReadPixels(x,y,1,1,GL11C.GL_DEPTH_COMPONENT,GL11C.GL_FLOAT,b);
        return b.get(0);
    }
}
