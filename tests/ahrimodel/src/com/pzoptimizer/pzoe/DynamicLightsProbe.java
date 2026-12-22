package com.pzoptimizer.pzoe;

import org.lwjgl.opengl.GL20C;

public final class DynamicLightsProbe {
    private DynamicLightsProbe() {}

    public static void check() throws Exception {
        int vert = shader(GL20C.GL_VERTEX_SHADER, "#version 330\nvoid main(){gl_Position=vec4(0,0,0,1);}");
        int frag = shader(GL20C.GL_FRAGMENT_SHADER, """
            #version 330
            uniform vec4 lights[24];
            uniform vec4 info;
            out vec4 color;
            void main() {
                color = info;
                for(int i=0;i<24;i++) color += lights[i];
            }
            """);
        int program = GL20C.glCreateProgram();
        try {
            GL20C.glAttachShader(program, vert);
            GL20C.glAttachShader(program, frag);
            GL20C.glLinkProgram(program);
            require(GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(program));
            GL20C.glUseProgram(program);
            int loc = GL20C.glGetUniformLocation(program, "lights[0]");
            int info = GL20C.glGetUniformLocation(program, "info");
            var publish = DynamicLights.class.getDeclaredMethod("publish", float[].class);
            publish.setAccessible(true);
            float[] snapshot = new float[1 + 4 * DynamicLights.FLOATS];
            snapshot[0] = 4;
            for (int i = 0; i < 4; i++) {
                int at = 1 + i * DynamicLights.FLOATS;
                snapshot[at] = new float[] {1f, 7f, 9f, 15f}[i];
                snapshot[at + 1] = 4f;
                snapshot[at + 3] = 20f;
            }
            publish.invoke(null, (Object) snapshot);
            DynamicLights.invalidate();
            DynamicLights.upload(loc, info, true, 4, 0f, 0f, 0f, 0f);
            checkOrder(program, 1f, 7f, 9f, 15f);
            DynamicLights.upload(loc, info, true, 4, 8f, 0f, 0f, 0f);
            checkOrder(program, 9f, 15f, 7f, 1f);
            DynamicLights.upload(loc, info, true, 4, 0f, 0f, 0f, 0f);
            checkOrder(program, 1f, 7f, 9f, 15f);
            float[] updated = snapshot.clone();
            updated[1] = 2f;
            publish.invoke(null, (Object) updated);
            DynamicLights.upload(loc, info, true, 4, 0f, 0f, 0f, 0f);
            checkOrder(program, 2f, 7f, 9f, 15f);
            publish.invoke(null, (Object) new float[] {0f});
            DynamicLights.invalidate();
            System.out.println("PASS: dynamic light uniforms update when the same lights reorder or their snapshot changes");
        } finally {
            GL20C.glUseProgram(0);
            GL20C.glDeleteProgram(program);
            GL20C.glDeleteShader(vert);
            GL20C.glDeleteShader(frag);
        }
    }

    private static void checkOrder(int program, float... expected) {
        float[] value = new float[4];
        for (int i = 0; i < expected.length; i++) {
            GL20C.glGetUniformfv(program, GL20C.glGetUniformLocation(program, "lights[" + (i * 3) + "]"), value);
            require(value[0] == expected[i], "dynamic light slot " + i + " expected " + expected[i] + ", got " + value[0]);
        }
    }

    private static int shader(int type, String source) {
        int shader = GL20C.glCreateShader(type);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        require(GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) != 0, GL20C.glGetShaderInfoLog(shader));
        return shader;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
