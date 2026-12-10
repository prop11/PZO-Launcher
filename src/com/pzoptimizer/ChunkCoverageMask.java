package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import zombie.core.opengl.ShaderProgram;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.viewCone.ChunkRenderShader;

/** Shares one render-thread atlas of conservative empty-block masks for the stock chunk composite. */
public final class ChunkCoverageMask {
    private static final String OWNER = "com/pzoptimizer/ChunkCoverageMask";
    private static final int GRID = 32, ATLAS = 512, SLOTS_PER_ROW = ATLAS / GRID;
    private static final int UNIT = 15;
    private static final WeakHashMap<Texture, Tile> tiles = new WeakHashMap<>();
    private static final Tile[] slots = new Tile[SLOTS_PER_ROW * SLOTS_PER_ROW];
    private static int atlas, compute, nextSlot, lastShader, offsetLocation = -1;
    private static ShaderProgram lastProgram;
    private static int masksThisWindow;
    private static long windowStart;
    private static boolean failed;

    private ChunkCoverageMask() {}

    static String shaderSource(String name, String source) {
        if (name == null || source == null || !name.toLowerCase(Locale.ROOT).replace('\\', '/').endsWith("chunkshader.frag")
                || !LaunchOptimization.CHUNK_COVERAGE_MASK.enabled()) return source;
        try {
            return GL.getCapabilities().OpenGL45 ? rewriteStockShader(source) : source;
        } catch (IllegalStateException noContext) {
            return source;
        }
    }

    static String rewriteStockShader(String source) {
        String first = "vec4 c = vec4(1,1,1,1);";
        String declaration = "uniform sampler2D DEPTH;";
        if (source.indexOf(first) < 0 || source.indexOf(first) != source.lastIndexOf(first)
                || !source.contains(declaration) || !source.contains("gl_FragDepth = chunkDepth + depthTexel;")) return source;
        return source.replace(declaration, declaration + "\nuniform sampler2D PZOChunkMask;"
                + "\nuniform vec2 PZOChunkMaskOffset = vec2(-1.0, 0.0);")
            .replace(first, """
                if (PZOChunkMaskOffset.x >= 0.0 && useTexture == 1
                        && all(greaterThanEqual(texCoord.st, vec2(0.0))) && all(lessThan(texCoord.st, vec2(1.0)))) {
                    vec2 cell = floor(texCoord.st * 32.0);
                    if (texture2D(PZOChunkMask, (PZOChunkMaskOffset + cell + 0.5) / 512.0).r < 0.5) {
                        gl_FragDepth = chunkDepth + 1.0;
                        gl_FragColor = vec4(0.0) * col;
                        return;
                    }
                }
                vec4 c = vec4(1,1,1,1);
                """);
    }

    public static void baked(FBORenderChunk chunk) {
        if (failed || chunk.depth == null || chunk.tex == null) return;
        Tile tile = tiles.get(chunk.depth);
        if (tile == null || tile.color.get() != chunk.tex) {
            tiles.put(chunk.depth, new Tile(chunk.tex));
        } else {
            tile.dirty = true;
        }
    }

    public static void bind(ChunkRenderShader shader, TextureDraw draw) {
        ShaderProgram shaderProgram = shader.getProgram();
        int program = shaderProgram.getShaderID();
        if (shaderProgram != lastProgram || program != lastShader) {
            lastProgram = shaderProgram;
            lastShader = program;
            offsetLocation = GL20.glGetUniformLocation(program, "PZOChunkMaskOffset");
            if (offsetLocation >= 0) shaderProgram.setSamplerUnit("PZOChunkMask", UNIT);
        }
        if (offsetLocation < 0) return;
        GL20.glUniform2f(offsetLocation, -1f, 0f);
        if (failed || draw.tex1 == null || ShaderPatchHost.anyLive()) return;
        Tile tile = tiles.get(draw.tex1);
        if (tile == null || tile.unsupported) return;
        try {
            if (tile.dirty || tile.slot < 0) {
                if (!reserveWork() || !build(program, tile, draw.tex1)) return;
            }
            GL45.glBindTextureUnit(UNIT, atlas);
            GL20.glUniform2f(offsetLocation, (tile.slot % SLOTS_PER_ROW) * GRID, (tile.slot / SLOTS_PER_ROW) * GRID);
        } catch (RuntimeException | LinkageError problem) {
            failed = true;
            PZOLogger.warn("[Chunk coverage mask] Disabled: " + problem);
        }
    }

    private static boolean reserveWork() {
        long now = System.nanoTime();
        if (now - windowStart >= 12_000_000L) {
            windowStart = now;
            masksThisWindow = 0;
        }
        return ++masksThisWindow <= 3;
    }

    private static boolean build(int program, Tile tile, Texture depth) {
        Texture color = tile.color.get();
        if (color == null) return false;
        int colorId = color.getID(), depthId = depth.getID();
        if (colorId <= 0 || depthId <= 0) return false;
        if (!baseLevelOnly(colorId) || !baseLevelOnly(depthId)
                || GL30.glGetIntegeri(GL33.GL_SAMPLER_BINDING, 0) != 0
                || GL30.glGetIntegeri(GL33.GL_SAMPLER_BINDING, 1) != 0
                || GL30.glGetIntegeri(GL33.GL_SAMPLER_BINDING, UNIT) != 0) {
            tile.unsupported = true;
            return false;
        }
        if (compute == 0) initialize();
        if (tile.slot < 0) {
            Tile old = slots[nextSlot];
            if (old != null) old.slot = -1;
            slots[nextSlot] = tile;
            tile.slot = nextSlot;
            nextSlot = (nextSlot + 1) % slots.length;
        }
        int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int previousColor = textureBinding(GL13.GL_TEXTURE0);
        int previousDepth = textureBinding(GL13.GL_TEXTURE1);
        int image = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_NAME, 0);
        int level = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LEVEL, 0);
        boolean layered = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYERED, 0) != 0;
        int layer = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYER, 0);
        int access = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_ACCESS, 0);
        int format = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_FORMAT, 0);
        try {
            GL45.glBindTextureUnit(0, colorId);
            GL45.glBindTextureUnit(1, depthId);
            GL42.glBindImageTexture(0, atlas, 0, false, 0, GL15.GL_WRITE_ONLY, GL30.GL_R8);
            GL20.glUseProgram(compute);
            GL20.glUniform2i(0, (tile.slot % SLOTS_PER_ROW) * GRID, (tile.slot / SLOTS_PER_ROW) * GRID);
            GL43.glDispatchCompute(GRID, GRID, 1);
            GL42.glMemoryBarrier(GL42.GL_TEXTURE_FETCH_BARRIER_BIT | GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            tile.dirty = false;
            return true;
        } finally {
            GL42.glBindImageTexture(0, image, level, layered, layer, image == 0 ? GL15.GL_WRITE_ONLY : access,
                image == 0 ? GL30.GL_R8 : format);
            GL45.glBindTextureUnit(0, previousColor);
            GL45.glBindTextureUnit(1, previousDepth);
            GL13.glActiveTexture(active);
            GL20.glUseProgram(program);
        }
    }

    private static int textureBinding(int unit) {
        GL13.glActiveTexture(unit);
        return GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
    }

    private static boolean baseLevelOnly(int texture) {
        int filter = GL45.glGetTextureParameteri(texture, GL11.GL_TEXTURE_MIN_FILTER);
        var caps = GL.getCapabilities();
        return (filter == GL11.GL_NEAREST || filter == GL11.GL_LINEAR)
            && GL45.glGetTextureParameteri(texture, GL12.GL_TEXTURE_BASE_LEVEL) == 0
            && (!(caps.GL_EXT_texture_filter_anisotropic || caps.GL_ARB_texture_filter_anisotropic)
                || GL45.glGetTextureParameterf(texture, EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT) <= 1f);
    }

    private static void initialize() {
        int stage = GL20.glCreateShader(GL43.GL_COMPUTE_SHADER);
        int program = GL20.glCreateProgram();
        try {
            GL20.glShaderSource(stage, COMPUTE_SOURCE);
            GL20.glCompileShader(stage);
            if (GL20.glGetShaderi(stage, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetShaderInfoLog(stage));
            }
            GL20.glAttachShader(program, stage);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(program));
            }
            atlas = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
            GL45.glTextureStorage2D(atlas, 1, GL30.GL_R8, ATLAS, ATLAS);
            GL45.glTextureParameteri(atlas, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL45.glTextureParameteri(atlas, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            compute = program;
            PZOLogger.info("[Chunk coverage mask] OpenGL coverage atlas ready");
        } finally {
            GL20.glDeleteShader(stage);
            if (compute != program) GL20.glDeleteProgram(program);
        }
    }

    private static final String COMPUTE_SOURCE = """
        #version 430
        layout(local_size_x=64) in;
        layout(binding=0) uniform sampler2D colorTex;
        layout(binding=1) uniform sampler2D depthTex;
        layout(r8, binding=0) writeonly uniform image2D maskTex;
        layout(location=0) uniform ivec2 offset;
        shared uint occupied;

        bool emptyBlock(sampler2D tex, ivec2 block, bool depth) {
            ivec2 size = textureSize(tex, 0);
            ivec2 lo = max((block * size) / 32 - 1, ivec2(0));
            ivec2 hi = min(((block + 1) * size + 31) / 32 + 1, size);
            ivec2 span = hi - lo;
            for (uint i = gl_LocalInvocationIndex; i < uint(span.x * span.y); i += 64u) {
                vec4 v = texelFetch(tex, lo + ivec2(int(i) % span.x, int(i) / span.x), 0);
                if (depth ? v.r != 1.0 : any(notEqual(v, vec4(0.0)))) return false;
            }
            return true;
        }

        void main() {
            ivec2 block = ivec2(gl_WorkGroupID.xy);
            if (gl_LocalInvocationIndex == 0u) occupied = 0u;
            barrier();
            // Filter footprints on the outermost blocks may wrap or hit a border color.
            if (any(equal(block, ivec2(0))) || any(equal(block, ivec2(31)))
                    || !emptyBlock(colorTex, block, false) || !emptyBlock(depthTex, block, true)) {
                atomicOr(occupied, 1u);
            }
            barrier();
            if (gl_LocalInvocationIndex == 0u) imageStore(maskTex, offset + block, vec4(float(occupied)));
        }
        """;

    private static final class Tile {
        final WeakReference<Texture> color;
        int slot = -1;
        boolean dirty = true, unsupported;

        Tile(Texture color) {
            this.color = new WeakReference<>(color);
        }
    }

    static boolean patchBake(ClassNode node) {
        return append(node, "endRenderThread", "()V", "baked", "(Lzombie/iso/fboRenderChunk/FBORenderChunk;)V", false);
    }

    static boolean patchDraw(ClassNode node) {
        return append(node, "startRenderThread", "(Lzombie/core/textures/TextureDraw;)V", "bind",
            "(Lzombie/viewCone/ChunkRenderShader;Lzombie/core/textures/TextureDraw;)V", true);
    }

    private static boolean append(ClassNode node, String name, String desc, String helper, String helperDesc, boolean draw) {
        var method = AsmSupport.findMethod(node, name, desc);
        if (method == null) return false;
        boolean patched = false;
        for (var instruction : method.instructions.toArray()) {
            if (instruction.getOpcode() != Opcodes.RETURN) continue;
            var hook = new InsnList();
            hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
            if (draw) hook.add(new VarInsnNode(Opcodes.ALOAD, 1));
            hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, helper, helperDesc, false));
            method.instructions.insertBefore(instruction, hook);
            patched = true;
        }
        return patched;
    }
}
