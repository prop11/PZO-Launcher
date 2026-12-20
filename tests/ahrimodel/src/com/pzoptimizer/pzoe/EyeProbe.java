package com.pzoptimizer.pzoe;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.*;

/** Eye adaptation's brightness readback through the mapped buffers: known images must read back as themselves. */
public final class EyeProbe {
    public static void check() throws Exception {
        int program = program();
        int location = GL20C.glGetUniformLocation(program, "PZOEye");
        GL20C.glUseProgram(program);
        int frame = 1000;
        // A resize in the middle: storage buffers can't grow, so the slots have to be replaced
        int[][] images = {{256, 200}, {256, 40}, {512, 120}, {256, 120}};
        float previous = Float.NaN;
        for (int[] image : images) {
            int texture = texture(image[0], image[1]);
            // Reads go out 20 times a second, so the frames are spread over a second
            for (int i = 0; i < 100; i++) {
                EyeAdapt.render(location, texture, frame++, 0, new float[] {0f, 0f, 1f, 1f});
                GL11C.glFinish();
                Thread.sleep(10L);
            }
            float expected = (float) Math.log(Math.pow(image[1] / 255.0, 2.2) + 0.002); // average() and accept() each add .001
            float[] sent = new float[4];
            GL20C.glGetUniformfv(program, location, sent);
            if (Math.abs(sent[0] - expected) > .01f) {
                throw new IllegalStateException("eye brightness " + sent[0] + ", expected " + expected + " for " + image[0] + "/" + image[1]);
            }
            if (sent[0] == previous && image[1] != 120) throw new IllegalStateException("eye brightness did not follow the image");
            previous = sent[0];
        }
        Field held = EyeAdapt.class.getDeclaredField("held");
        held.setAccessible(true);
        for (ByteBuffer buffer : (ByteBuffer[]) held.get(null)) {
            if (buffer == null) throw new IllegalStateException("eye readback is not using mapped buffers");
        }
        Field reads = EyeAdapt.class.getDeclaredField("reads");
        reads.setAccessible(true);
        long n = (long) reads.get(null);
        // 4 images over about 4.4 s at 20 a second; every frame would be 400
        if (n < 40 || n > 110) throw new IllegalStateException("eye readback ran " + n + " times, expected about 20 a second");
        if (GL11C.glGetInteger(GL21C.GL_PIXEL_PACK_BUFFER_BINDING) != 0) throw new IllegalStateException("pack buffer left bound");
        GL20C.glUseProgram(0);
        GL20C.glDeleteProgram(program);
        if (GL11C.glGetError() != GL11C.GL_NO_ERROR) throw new IllegalStateException("eye readback OpenGL error");
        System.out.println("PASS: eye adaptation reads known brightness from its mapped buffers across image and size changes, 20 times a second");
    }

    private static int texture(int size, int grey) {
        int texture = GL11C.glGenTextures();
        int old = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        var pixels = ByteBuffer.allocateDirect(size * size * 4);
        for (int i = 0; i < size * size; i++) pixels.put((byte) grey).put((byte) grey).put((byte) grey).put((byte) 255);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, size, size, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels.flip());
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, old);
        return texture;
    }

    private static int program() {
        int program = GL20C.glCreateProgram();
        String[] code = {"#version 330\nvoid main(){gl_Position=vec4(0);}",
            "#version 330\nuniform vec4 PZOEye;out vec4 c;void main(){c=PZOEye;}"};
        int[] types = {GL20C.GL_VERTEX_SHADER, GL20C.GL_FRAGMENT_SHADER};
        for (int i = 0; i < 2; i++) {
            int shader = GL20C.glCreateShader(types[i]);
            GL20C.glShaderSource(shader, code[i]);
            GL20C.glCompileShader(shader);
            GL20C.glAttachShader(program, shader);
            GL20C.glDeleteShader(shader);
        }
        GL20C.glLinkProgram(program);
        return program;
    }
}
