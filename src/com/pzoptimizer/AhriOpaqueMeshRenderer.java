package com.pzoptimizer;

import java.nio.FloatBuffer;
import java.util.List;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.textures.Texture;

final class AhriOpaqueMeshRenderer {
    private static final String VERTEX = """
        #version 330
        // The game's layouts: static meshes keep UVs at 2, skinned ones weights at 2, indices at 3 and UVs at 4.
        layout(location = 0) in vec3 meshPosition;
        layout(location = 1) in vec3 meshNormal;
        layout(location = 2) in vec4 uvOrWeights;
        layout(location = 3) in vec4 boneIndices;
        layout(location = 4) in vec2 skinnedUv;
        uniform mat4 viewProjection;
        uniform mat4 meshToWorld;
        uniform mat4 bonePalette[60];
        uniform bool skinned;
        uniform vec2 uvScale;
        uniform float modelScale;
        uniform float surfaceDepth;
        out vec2 uv;
        out vec3 worldNormal;
        void main() {
            mat4 pose = meshToWorld;
            vec2 meshUv = uvOrWeights.xy;
            if (skinned) {
                pose = mat4(0.0);
                for (int i = 0; i < 4; i++) {
                    if (uvOrWeights[i] > 0.0) {
                        pose += bonePalette[int(boneIndices[i])] * uvOrWeights[i];
                    }
                }
                meshUv = skinnedUv;
            }
            vec4 world = pose * vec4(meshPosition, 1.0);
            world.xyz *= modelScale;
            vec4 clip = viewProjection * world;
            clip.z = 2.0 * ((clip.z + 1.0) * 0.5 + (surfaceDepth - 0.5)) - 1.0;
            gl_Position = clip;
            uv = meshUv * uvScale;
            worldNormal = mat3(pose) * meshNormal;
        }
        """;
    private static final String FRAGMENT = """
        #version 330
        in vec2 uv;
        in vec3 worldNormal;
        uniform sampler2D baseColor;
        uniform vec3 ambient;
        uniform vec3 tint;
        uniform float opacity;
        uniform int lightCount;
        uniform vec3 lights[10];
        out vec4 pixel;
        void main() {
            vec4 sampleColor = texture(baseColor, uv);
            if (sampleColor.a < 0.01) discard;
            vec3 lighting = vec3(0.0);
            if (lightCount > 0 && dot(worldNormal, worldNormal) > 0.0) {
                vec3 normal = normalize(worldNormal);
                for (int i = 0; i < lightCount * 2; i += 2) {
                    lighting += lights[i + 1] * max(dot(normal, normalize(lights[i])), 0.0);
                }
            }
            lighting = min(lighting + ambient, vec3(1.0));
            pixel = vec4(sampleColor.rgb * tint * lighting, sampleColor.a) * opacity;
        }
        """;

    static final class Skin {
        int weights, bones;
        FloatBuffer palette;
        // A zombie on a baked clip; its matrixPalette was never filled for this frame
        ZombieBakedPose.Pose pose;

        Skin set(int weights, int bones, FloatBuffer palette) {
            this.weights = weights;
            this.bones = bones;
            this.palette = palette;
            this.pose = null;
            return this;
        }

        Skin pose(ZombieBakedPose.Pose pose) {
            this.pose = pose;
            return this;
        }

        /** The bones as matrices for MatrixPalette. */
        FloatBuffer cpuPalette() {
            return pose != null ? ZombieBakedPose.materialize(pose) : palette;
        }

        int weights() { return weights; }
        int bones() { return bones; }
        FloatBuffer palette() { return palette; }
    }

    /** Reused between slots; the model pass fills one per queued mesh, so nothing is allocated per draw. */
    static final class Draw {
        int vertices, indices, count, stride, position, normal, texCoord, cull;
        Texture texture;
        Matrix4f transform;
        float scale, depth, uScale, vScale, ambientR, ambientG, ambientB, tintR, tintG, tintB;
        ModelInstanceRenderData renderData;
        ModelSlotRenderData slot;
        boolean zombie;
        Skin skin;
        AhriPzoeModelProgram program;
        private final Skin skinStorage = new Skin();

        Draw() {}

        Draw(int vertices, int indices, int count, int stride, int position, int normal, int texCoord,
             Texture texture, Matrix4f transform, float scale, float depth, int cull,
             float uScale, float vScale, float ambientR, float ambientG, float ambientB,
             float tintR, float tintG, float tintB, ModelInstanceRenderData renderData, Skin skin) {
            set(vertices, indices, count, stride, position, normal, texCoord, texture, transform, scale, depth, cull,
                uScale, vScale, ambientR, ambientG, ambientB, tintR, tintG, tintB, renderData);
            this.skin = skin;
        }

        Draw set(int vertices, int indices, int count, int stride, int position, int normal, int texCoord,
                 Texture texture, Matrix4f transform, float scale, float depth, int cull,
                 float uScale, float vScale, float ambientR, float ambientG, float ambientB,
                 float tintR, float tintG, float tintB, ModelInstanceRenderData renderData) {
            this.vertices = vertices;
            this.indices = indices;
            this.count = count;
            this.stride = stride;
            this.position = position;
            this.normal = normal;
            this.texCoord = texCoord;
            this.texture = texture;
            this.transform = transform;
            this.scale = scale;
            this.depth = depth;
            this.cull = cull;
            this.uScale = uScale;
            this.vScale = vScale;
            this.ambientR = ambientR;
            this.ambientG = ambientG;
            this.ambientB = ambientB;
            this.tintR = tintR;
            this.tintG = tintG;
            this.tintB = tintB;
            this.renderData = renderData;
            this.slot = null;
            this.zombie = false;
            this.skin = null;
            return this;
        }

        Draw owner(ModelSlotRenderData slot, boolean zombie) {
            this.slot = slot;
            this.zombie = zombie;
            return this;
        }

        /** The skin slot owned by this draw, for the pass to fill before set(); null it with clear(). */
        Skin skinStorage() { return skinStorage; }

        void skin(Skin skin) { this.skin = skin; }

        /** Drops game references so a pooled draw keeps no texture, mesh data or palette alive. */
        void clear() {
            texture = null;
            transform = null;
            renderData = null;
            slot = null;
            skin = null;
            program = null;
            skinStorage.palette = null;
            skinStorage.pose = null;
        }

        Texture texture() { return texture; }
        Matrix4f transform() { return transform; }
        float scale() { return scale; }
        float depth() { return depth; }
        float uScale() { return uScale; }
        float vScale() { return vScale; }
        float ambientR() { return ambientR; }
        float ambientG() { return ambientG; }
        float ambientB() { return ambientB; }
        float tintR() { return tintR; }
        float tintG() { return tintG; }
        float tintB() { return tintB; }
        ModelInstanceRenderData renderData() { return renderData; }
        Skin skin() { return skin; }
    }

    /** One vertex array per mesh kind, so the attribute set never changes inside a batch. */
    private static final class Layout {
        final int vao;
        int position = -1, normal = -1, texCoord = -1, weights = -1, bones = -1;
        int vertices, stride, indices;

        Layout(int attributes) {
            vao = GL45C.glCreateVertexArrays();
            if (vao == 0) throw new IllegalStateException("Could not allocate the opaque model vertex array");
            for (int i = 0; i < attributes; i++) {
                GL45C.glEnableVertexArrayAttrib(vao, i);
                GL45C.glVertexArrayAttribBinding(vao, i, 0);
            }
        }

        void mesh(Draw draw) {
            if (draw.vertices != vertices || draw.stride != stride) {
                GL45C.glVertexArrayVertexBuffer(vao, 0, draw.vertices, 0, draw.stride);
                vertices = draw.vertices;
                stride = draw.stride;
            }
            if (draw.indices != indices) {
                GL45C.glVertexArrayElementBuffer(vao, draw.indices);
                indices = draw.indices;
            }
            if (draw.position != position) {
                GL45C.glVertexArrayAttribFormat(vao, 0, 3, GL11C.GL_FLOAT, false, draw.position);
                position = draw.position;
            }
            if (draw.normal != normal) {
                GL45C.glVertexArrayAttribFormat(vao, 1, 3, GL11C.GL_FLOAT, false, draw.normal);
                normal = draw.normal;
            }
            Skin skin = draw.skin;
            if (draw.texCoord != texCoord) {
                GL45C.glVertexArrayAttribFormat(vao, skin == null ? 2 : 4, 2, GL11C.GL_FLOAT, false, draw.texCoord);
                texCoord = draw.texCoord;
            }
            if (skin == null) return;
            if (skin.weights != weights) {
                GL45C.glVertexArrayAttribFormat(vao, 2, 4, GL11C.GL_FLOAT, false, skin.weights);
                weights = skin.weights;
            }
            if (skin.bones != bones) {
                GL45C.glVertexArrayAttribFormat(vao, 3, 4, GL11C.GL_FLOAT, false, skin.bones);
                bones = skin.bones;
            }
        }

        // Mesh objects can unload between slots. Leave no references to their buffers here.
        void release() {
            if (indices != 0) GL45C.glVertexArrayElementBuffer(vao, 0);
            if (vertices != 0) GL45C.glVertexArrayVertexBuffer(vao, 0, 0, 0, 0);
            vertices = stride = indices = 0;
        }
    }

    private final GLCapabilities context = GL.getCapabilities();
    private final int program;
    private final Layout rigid, skinnedMesh;
    private final int viewProjection, meshToWorld, uvScale, modelScale, surfaceDepth, ambient, tint, lightCount, lights;
    private final int opacity;
    private final int skinned, bonePalette;
    private boolean open;
    private Layout layout;
    private Texture texture;
    private int cull;

    AhriOpaqueMeshRenderer() {
        program = link();
        try {
            rigid = new Layout(3);
            skinnedMesh = new Layout(5);
        } catch (IllegalStateException unavailable) {
            GL20C.glDeleteProgram(program);
            throw unavailable;
        }
        viewProjection = uniform("viewProjection");
        meshToWorld = uniform("meshToWorld");
        uvScale = uniform("uvScale");
        modelScale = uniform("modelScale");
        surfaceDepth = uniform("surfaceDepth");
        ambient = uniform("ambient");
        tint = uniform("tint");
        opacity = uniform("opacity");
        skinned = uniform("skinned");
        bonePalette = uniform("bonePalette[0]");
        lightCount = uniform("lightCount");
        lights = uniform("lights[0]");
        GL45C.glProgramUniform1i(program, uniform("baseColor"), 0);
    }

    boolean ownsContext() {
        return GL.getCapabilities() == context;
    }

    // No state queries: a glGet can make a threaded driver wait for the GPU. The slot's own glPushAttrib puts back what
    // the game doesn't track, like after a stock character draw.
    private void open() {
        open = true;
        layout = null;
        texture = null;
        cull = -1;
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        GL11C.glDepthFunc(GL11C.GL_LESS);
        GL11C.glEnable(GL11C.GL_BLEND);
        GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glEnable(GL11.GL_ALPHA_TEST);
        GL11.glAlphaFunc(GL11.GL_GREATER, .01f);
        Texture.lastTextureID = -1;
    }

    /**
     * Draws in order. The batch stays open, so the caller can follow with draws for another program; close() has to run
     * before anything else draws.
     */
    void draw(List<Draw> commands, Matrix4f camera, float[] lighting, int count, float slotOpacity,
              AhriPzoeModelProgram compatibility) {
        if (!open) open();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var matrix = stack.mallocFloat(16);
            if (compatibility == null) {
                GL20C.glUseProgram(program);
                GL20C.glUniformMatrix4fv(viewProjection, false, camera.get(matrix));
                GL20C.glUniform1f(opacity, slotOpacity);
                GL20C.glUniform1i(lightCount, count);
                if (count > 0) {
                    int length = count * AhriModelLighting.FLOATS_PER_LIGHT;
                    GL20C.glUniform3fv(lights, stack.mallocFloat(length).put(lighting, 0, length).flip());
                }
            } else {
                compatibility.begin(camera, matrix, lighting, count, slotOpacity);
            }
            Boolean skinnedMode = null;
            for (int i = 0, n = commands.size(); i < n; i++) {
                Draw draw = commands.get(i);
                Skin skin = draw.skin;
                if (draw.texture != texture) {
                    draw.texture.bind();
                    texture = draw.texture;
                }
                Layout mesh = skin == null ? rigid : skinnedMesh;
                if (mesh != layout) {
                    GL30C.glBindVertexArray(mesh.vao);
                    layout = mesh;
                }
                mesh.mesh(draw);
                if (draw.cull != cull) {
                    if (draw.cull == 0) {
                        GL11C.glDisable(GL11C.GL_CULL_FACE);
                    } else {
                        if (cull <= 0) GL11C.glEnable(GL11C.GL_CULL_FACE);
                        GL11C.glCullFace(draw.cull);
                    }
                    cull = draw.cull;
                }
                if (compatibility == null) {
                    if (skinnedMode == null || skinnedMode != (skin != null)) {
                        skinnedMode = skin != null;
                        GL20C.glUniform1i(skinned, skin == null ? 0 : 1);
                    }
                    if (skin == null) {
                        GL20C.glUniformMatrix4fv(meshToWorld, true, draw.transform.get(matrix));
                    } else {
                        GL20C.glUniformMatrix4fv(bonePalette, true, skin.cpuPalette());
                    }
                    GL20C.glUniform2f(uvScale, draw.uScale, draw.vScale);
                    GL20C.glUniform1f(modelScale, draw.scale);
                    GL20C.glUniform1f(surfaceDepth, draw.depth);
                    GL20C.glUniform3f(ambient, draw.ambientR, draw.ambientG, draw.ambientB);
                    GL20C.glUniform3f(tint, draw.tintR, draw.tintG, draw.tintB);
                } else {
                    compatibility.material(draw, matrix);
                }
                GL11C.glDrawElements(GL11C.GL_TRIANGLES, draw.count, GL11C.GL_UNSIGNED_INT, 0L);
            }
        }
    }

    /** Ends the batch the way a stock character draw ends: default program, unit 0, the game's texture cache reset. */
    void close() {
        if (!open) return;
        open = false;
        texture = null;
        layout = null;
        // Nothing in the game uses vertex arrays, and PZO's own passes put back 0
        GL30C.glBindVertexArray(0);
        rigid.release();
        skinnedMesh.release();
        ZombieFramePalette.endAhri();
        zombie.core.ShaderHelper.forgetCurrentlyBound();
        zombie.core.ShaderHelper.glUseProgramObjectARB(0);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        // Unit 0 keeps the last mesh texture, as after a stock draw; the next game bind must not skip it
        Texture.lastTextureID = -1;
    }

    private int uniform(String name) {
        return GL20C.glGetUniformLocation(program, name);
    }

    private static int link() {
        int vertex = compile(GL20C.GL_VERTEX_SHADER, VERTEX);
        int fragment = 0;
        int linked = 0;
        boolean success = false;
        try {
            fragment = compile(GL20C.GL_FRAGMENT_SHADER, FRAGMENT);
            linked = GL20C.glCreateProgram();
            GL20C.glAttachShader(linked, vertex);
            GL20C.glAttachShader(linked, fragment);
            GL20C.glLinkProgram(linked);
            if (GL20C.glGetProgrami(linked, GL20C.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException(GL20C.glGetProgramInfoLog(linked));
            }
            GL20C.glDetachShader(linked, vertex);
            GL20C.glDetachShader(linked, fragment);
            success = true;
            return linked;
        } finally {
            if (fragment != 0) GL20C.glDeleteShader(fragment);
            GL20C.glDeleteShader(vertex);
            if (!success && linked != 0) GL20C.glDeleteProgram(linked);
        }
    }

    private static int compile(int type, String source) {
        int shader = GL20C.glCreateShader(type);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) != 0) return shader;
        String log = GL20C.glGetShaderInfoLog(shader);
        GL20C.glDeleteShader(shader);
        throw new IllegalStateException(log);
    }
}
