package com.pzoptimizer;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GLCapabilities;

final class AhriSpriteIndirect {
    static final int MAX_RUNS = 128;
    private static final String VERTEX = """
        layout(location = 0) in vec2 vPos;
        layout(location = 1) in vec2 vUV;
        layout(location = 2) in vec4 vCol;
        uniform mat4 ModelViewProjection;
        uniform vec2 Runs[128];
        out vec4 col;
        out vec2 texCoord;
        flat out int texSlot;
        void main() {
            vec2 run = Runs[DRAW_ID];
            vec4 pos = ModelViewProjection * vec4(vPos, 0.0, 1.0);
            pos.z = run.x;
            gl_Position = pos;
            texCoord = vUV;
            col = vCol;
            texSlot = int(run.y);
        }
        """;

    private static final String FRAGMENT = """
        uniform sampler2D uTextures[8];
        in vec4 col;
        in vec2 texCoord;
        flat in int texSlot;
        void main() {
            vec4 c;
            if (texSlot == 0) c = texture(uTextures[0], texCoord, 0.0);
            else if (texSlot == 1) c = texture(uTextures[1], texCoord, 0.0);
            else if (texSlot == 2) c = texture(uTextures[2], texCoord, 0.0);
            else if (texSlot == 3) c = texture(uTextures[3], texCoord, 0.0);
            else if (texSlot == 4) c = texture(uTextures[4], texCoord, 0.0);
            else if (texSlot == 5) c = texture(uTextures[5], texCoord, 0.0);
            else if (texSlot == 6) c = texture(uTextures[6], texCoord, 0.0);
            else c = texture(uTextures[7], texCoord, 0.0);
            c *= col;
            if (c.a == 0.0) discard;
            gl_FragColor = c;
        }
        """;

    private static final FloatBuffer runs = BufferUtils.createFloatBuffer(MAX_RUNS * 2);
    private static final IntBuffer commands = BufferUtils.createIntBuffer(MAX_RUNS * 5);
    private static final int[] textures = new int[AhriSpriteShader.MAX_SLOTS];
    private static final int[] samplers = new int[AhriSpriteShader.MAX_SLOTS];

    private static GLCapabilities context;
    private static long window;
    private static int program, indirect, mvpLoc, runsLoc;

    private AhriSpriteIndirect() {}

    static boolean available() {
        var caps = GL.getCapabilities();
        return caps.OpenGL43 && (caps.OpenGL46 || caps.GL_ARB_shader_draw_parameters);
    }

    static void begin() {
        runs.clear();
        commands.clear();
    }

    static void add(int first, int count, float depth, int slot) {
        runs.put(depth).put(slot);
        commands.put(count).put(1).put(first).put(0).put(0);
    }

    static boolean prepare() {
        var caps = GL.getCapabilities();
        long current = org.lwjgl.glfw.GLFW.glfwGetCurrentContext();
        if (current == 0 || !available()) return false;
        if (caps == context && program != 0 && current == window) return true;
        if (current == window) releaseWindow(window);
        else clear();
        String version = caps.OpenGL46 ? "#version 460 compatibility" : "#version 430 compatibility";
        String header = version + (caps.OpenGL46 ? "\n#define DRAW_ID gl_DrawID\n"
            : "\n#extension GL_ARB_shader_draw_parameters : require\n#define DRAW_ID gl_DrawIDARB\n");

        int vs = 0, fs = 0, linked = 0;
        try {
            vs = compile(GL20C.GL_VERTEX_SHADER, header + VERTEX);
            fs = compile(GL20C.GL_FRAGMENT_SHADER, version + "\n" + FRAGMENT);
            linked = GL20C.glCreateProgram();
            GL20C.glAttachShader(linked, vs);
            GL20C.glAttachShader(linked, fs);
            GL20C.glLinkProgram(linked);
            if (GL20C.glGetProgrami(linked, GL20C.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException(GL20C.glGetProgramInfoLog(linked));
            }
            int samplerLoc = GL20C.glGetUniformLocation(linked, "uTextures");
            org.lwjgl.opengl.GL41C.glProgramUniform1iv(linked, samplerLoc, new int[] {0, 1, 2, 3, 4, 5, 6, 7});
            context = caps;
            window = current;
            program = linked;
            linked = 0;
            mvpLoc = GL20C.glGetUniformLocation(program, "ModelViewProjection");
            runsLoc = GL20C.glGetUniformLocation(program, "Runs");
            indirect = GL15C.glGenBuffers();
            return true;
        } finally {
            if (linked != 0) GL20C.glDeleteProgram(linked);
            if (fs != 0) GL20C.glDeleteShader(fs);
            if (vs != 0) GL20C.glDeleteShader(vs);
        }
    }

    private static int compile(int type, String src) {
        int s = GL20C.glCreateShader(type);
        GL20C.glShaderSource(s, src);
        GL20C.glCompileShader(s);
        if (GL20C.glGetShaderi(s, GL20C.GL_COMPILE_STATUS) == 0) {
            String log = GL20C.glGetShaderInfoLog(s);
            GL20C.glDeleteShader(s);
            throw new IllegalStateException("AhriSpriteShader compile failed: " + log);
        }
        return s;
    }

    static void draw(FloatBuffer mvp, int[] textureIds, int slotCount, int count, int previousProgram) {
        int active = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        int previousIndirect = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int captured = 0;
        try {
            for (int unit = 0; unit < slotCount; unit++) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                textures[unit] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
                samplers[unit] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
                captured++;
                if (textures[unit] != textureIds[unit]) GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, textureIds[unit]);
                if (samplers[unit] != samplers[0]) GL33C.glBindSampler(unit, samplers[0]);
            }
            GL20C.glUseProgram(program);
            GL20C.glUniformMatrix4fv(mvpLoc, false, mvp);
            GL20C.glUniform2fv(runsLoc, runs.flip());
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
            GL15C.glBufferData(GL40C.GL_DRAW_INDIRECT_BUFFER, commands.flip(), GL15C.GL_STREAM_DRAW);
            GL43C.glMultiDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_SHORT, 0L, count, 0);
        } finally {
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, previousIndirect);
            GL20C.glUseProgram(previousProgram);
            for (int unit = captured - 1; unit >= 0; unit--) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                if (textures[unit] != textureIds[unit]) GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, textures[unit]);
                if (samplers[unit] != samplers[0]) GL33C.glBindSampler(unit, samplers[unit]);
            }
            GL13C.glActiveTexture(active);
        }
    }

    static void releaseWindow(long closed) {
        if (closed == 0 || closed != window) return;
        if (org.lwjgl.glfw.GLFW.glfwGetCurrentContext() == closed) {
            if (indirect != 0) GL15C.glDeleteBuffers(indirect);
            if (program != 0) GL20C.glDeleteProgram(program);
        }
        clear();
    }

    private static void clear() {
        window = 0;
        context = null;
        program = indirect = 0;
    }
}
