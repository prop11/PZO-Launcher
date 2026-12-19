package com.pzoptimizer;

import java.nio.FloatBuffer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;

/**
 * Ahri's linked copy of a live character program: the PZOE-patched one with its per-model hook, or with a null
 * extension the game's own program (used for zombies whose bones live in the frame palette).
 */
final class AhriPzoeModelProgram {

    private final Extension extension;
    private final int program;
    private final int viewProjection, transform, scale, depth, uv, ambient, tint;
    private final int alpha, palette, paletteBase, paletteBlend;
    // The copy carries the zombie palette rewrite and is bound to the frame palette pages
    final boolean framePalette;
    private final int[] directions = new int[AhriModelLighting.LIGHT_LIMIT];
    private final int[] colors = new int[AhriModelLighting.LIGHT_LIMIT];
    final boolean usesLightTexture;
    private float lastOpacity = 1f;
    // Last values sent; nothing but this class writes to the copy
    private int lastBase, lastSecond, lastLights = AhriModelLighting.LIGHT_LIMIT;
    private float lastFraction;
    // NaN never equals anything, so the first mesh sends them all
    private float lastScale = Float.NaN, lastU = Float.NaN, lastV, lastAmbientR = Float.NaN, lastAmbientG, lastAmbientB;
    private float lastTintR = Float.NaN, lastTintG, lastTintB;

    AhriPzoeModelProgram(int source, Extension extension) {
        this.extension = extension;
        program = link(source);
        viewProjection = uniform("ModelViewProjection");
        transform = uniform("transform");
        scale = uniform("FinalScale");
        depth = uniform("targetDepth");
        uv = uniform("UVScale");
        ambient = uniform("AmbientColour");
        tint = uniform("TintColour");
        alpha = uniform("Alpha");
        palette = uniform("MatrixPalette");
        paletteBase = ZombieFramePalette.baseLocation(program);
        paletteBlend = ZombieFramePalette.blendLocation(program);
        framePalette = palette >= 0 && paletteBase >= 0 && paletteBlend >= 0 && ZombieFramePalette.prepareAhriProgram(program);
        for (int i = 0; i < directions.length; i++) {
            directions[i] = uniform("Light" + i + "Direction");
            colors[i] = uniform("Light" + i + "Colour");
        }
        usesLightTexture = uniform("PZOModelLightTex") >= 0;
        GL45C.glProgramUniform1i(program, uniform("Texture"), 0);
        GL45C.glProgramUniform1f(program, alpha, lastOpacity);
    }

    void begin(Matrix4f camera, FloatBuffer matrix, float[] lights, int count, float opacity) {
        GL20C.glUseProgram(program);
        if (extension != null) extension.beginAhriModelBatch(program);
        GL20C.glUniformMatrix4fv(viewProjection, false, camera.get(matrix));
        if (lastOpacity != opacity) {
            GL20C.glUniform1f(alpha, opacity);
            lastOpacity = opacity;
        }
        for (int i = 0; i < directions.length; i++) {
            if (i < count) {
                int offset = i * AhriModelLighting.FLOATS_PER_LIGHT;
                GL20C.glUniform3f(directions[i], lights[offset], lights[offset + 1], lights[offset + 2]);
                GL20C.glUniform3f(colors[i], lights[offset + 3], lights[offset + 4], lights[offset + 5]);
            } else if (i < lastLights) {
                GL20C.glUniform3f(directions[i], 0f, 1f, 0f);
                GL20C.glUniform3f(colors[i], 0f, 0f, 0f);
            }
        }
        lastLights = count;
    }

    /** True for a copy of the skinned character program. Its zombie palette base stays 0, so bones come from MatrixPalette. */
    boolean skinned() {
        return palette >= 0;
    }

    void material(AhriOpaqueMeshRenderer.Draw draw, FloatBuffer matrix) {
        var skin = draw.skin();
        if (skin != null) {
            if (framePalette && draw.zombie && ZombieFramePalette.selectAhri(paletteBase, paletteBlend, skin.palette(),
                    draw.slot, draw.renderData(), skin.pose)) {
                int second = ZombieFramePalette.ahriSecond;
                float fraction = ZombieFramePalette.ahriFraction;
                if (second != lastSecond || fraction != lastFraction) {
                    GL20C.glUniform2f(paletteBlend, second, fraction);
                    lastSecond = second;
                    lastFraction = fraction;
                }
                base(ZombieFramePalette.ahriBase);
            } else {
                base(0);
                GL20C.glUniformMatrix4fv(palette, true, skin.cpuPalette());
            }
        } else {
            GL20C.glUniformMatrix4fv(transform, true, draw.transform().get(matrix));
        }
        if (draw.scale != lastScale) {
            GL20C.glUniform1f(scale, draw.scale);
            lastScale = draw.scale;
        }
        GL20C.glUniform1f(depth, draw.depth());
        if (draw.uScale != lastU || draw.vScale != lastV) {
            GL20C.glUniform2f(uv, draw.uScale, draw.vScale);
            lastU = draw.uScale;
            lastV = draw.vScale;
        }
        if (draw.ambientR != lastAmbientR || draw.ambientG != lastAmbientG || draw.ambientB != lastAmbientB) {
            GL20C.glUniform3f(ambient, draw.ambientR, draw.ambientG, draw.ambientB);
            lastAmbientR = draw.ambientR;
            lastAmbientG = draw.ambientG;
            lastAmbientB = draw.ambientB;
        }
        if (draw.tintR != lastTintR || draw.tintG != lastTintG || draw.tintB != lastTintB) {
            GL20C.glUniform3f(tint, draw.tintR, draw.tintG, draw.tintB);
            lastTintR = draw.tintR;
            lastTintG = draw.tintG;
            lastTintB = draw.tintB;
        }
        if (extension != null) extension.bindAhriModelMaterial(program, draw.renderData());
    }

    // 0 reads MatrixPalette, anything else the bound palette page
    private void base(int value) {
        if (value == lastBase || paletteBase < 0) return;
        GL20C.glUniform1i(paletteBase, value);
        lastBase = value;
    }

    boolean pzoe() {
        return extension != null;
    }

    void close() {
        if (extension != null) extension.forgetAhriModelProgram(program);
        GL20C.glDeleteProgram(program);
    }

    private int uniform(String name) {
        return GL20C.glGetUniformLocation(program, name);
    }

    private static int link(int source) {
        int size = GL20C.glGetProgrami(source, GL20C.GL_ATTACHED_SHADERS);
        if (size < 2) throw new IllegalStateException("PZOE model stages are unavailable");
        int linked = GL20C.glCreateProgram();
        if (linked == 0) throw new IllegalStateException("Could not allocate the Ahri PZOE model program");
        boolean success = false;
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            var stages = stack.mallocInt(size);
            GL20C.glGetAttachedShaders(source, count, stages);
            for (int i = 0; i < count.get(0); i++) {
                int original = stages.get(i);
                String code = GL20C.glGetShaderSource(original);
                if (code.isEmpty()) throw new IllegalStateException("PZOE model shader source is unavailable");
                int shader = GL20C.glCreateShader(GL20C.glGetShaderi(original, GL20C.GL_SHADER_TYPE));
                if (shader == 0) throw new IllegalStateException("Could not allocate an Ahri PZOE shader stage");
                try {
                    GL20C.glShaderSource(shader, code);
                    GL20C.glCompileShader(shader);
                    if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == 0) {
                        throw new IllegalStateException(GL20C.glGetShaderInfoLog(shader));
                    }
                    GL20C.glAttachShader(linked, shader);
                    stages.put(i, shader);
                } finally {
                    GL20C.glDeleteShader(shader);
                }
            }
            GL20C.glLinkProgram(linked);
            if (GL20C.glGetProgrami(linked, GL20C.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException(GL20C.glGetProgramInfoLog(linked));
            }
            for (int i = 0; i < count.get(0); i++) GL20C.glDetachShader(linked, stages.get(i));
            success = true;
            return linked;
        } finally {
            if (!success) GL20C.glDeleteProgram(linked);
        }
    }
}
