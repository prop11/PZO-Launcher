package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import zombie.core.Core;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.iso.weather.fog.FogShader;
import zombie.iso.weather.fog.ImprovedFogDrawer;

/** Draws the stock fog strips at half resolution, with a downsampled copy of scene depth. */
public final class HalfResolutionFog {
    private static final String SELF = "com/pzoptimizer/HalfResolutionFog";
    private static final String SCALE = "PZO_FogPixelScale";
    private static GLCapabilities context;
    private static int framebuffer, color, depth, vao, composite, width, height;
    private static int scaleLocation;
    private static boolean failed, inside, logged;

    private HalfResolutionFog() {}

    static String shaderSource(String name, String source) {
        if (!LaunchOptimization.HALF_RESOLUTION_FOG.enabled() || LaunchOptimization.ONE_PASS_FOG.enabled() || name == null || source == null || !ShaderPatchHost.baseName(name).equals("fog.frag")
                || !source.contains("gl_FragCoord") || !source.contains("void main(") || source.contains(SCALE)) return source;
        return source.replace("void main(", "uniform float " + SCALE + ";\nvoid main(")
            .replace("gl_FragCoord.x", "(gl_FragCoord.x * max(1.0, " + SCALE + "))")
            .replace("gl_FragCoord.y", "(gl_FragCoord.y * max(1.0, " + SCALE + "))");
    }

    public static boolean draw(ImprovedFogDrawer drawer) {
        if (inside || Core.debug || !GameCompat.chunkRendererEnabled()
                || WorldRenderScale.getRenderThreadScale() < 1f || ViewpointStanddownGovernor.isOwnViewActive()) return false;
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL30) return false;
        if (context != caps) {
            context = caps;
            failed = false;
            framebuffer = color = depth = vao = composite = width = height = 0;
        }
        if (failed || GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB) || GL11.glGetInteger(GL13.GL_SAMPLES) != 0) return false;
        var world = Core.getInstance().getOffscreenBuffer();
        int draw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (world == null || draw == 0 || world.getBufferId() != draw) return false;
        var shader = FogShader.instance.getProgram();
        if (shader == null || !shader.isCompiled()) return false;
        int fogProgram = shader.getShaderID();
        scaleLocation = GL20.glGetUniformLocation(fogProgram, SCALE);
        if (scaleLocation < 0) return false;

        int w, h;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var viewport = stack.mallocInt(4);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            if (viewport.get(0) != 0 || viewport.get(1) != 0) return false;
            w = viewport.get(2);
            h = viewport.get(3);
        }
        if (w < 128 || h < 128 || ((w | h) & 1) != 0 || zombie.characters.IsoPlayer.numPlayers != 1) return false;
        int read = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int oldProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int oldVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int oldRenderbuffer = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if (!prepare(w / 2, h / 2)) return false;
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, draw);
            GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, width, height,
                GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_STENCIL_BUFFER_BIT, GL11.GL_NEAREST);
            if (GL11.glGetError() != GL11.GL_NO_ERROR) {
                failed = true;
                PZOLogger.warn("[HalfResolutionFog] Scene depth could not be copied");
                return false;
            }
            GL11.glViewport(0, 0, width, height);
            GL11.glColorMask(true, true, true, true);
            GL11.glClearColor(0f, 0f, 0f, 0f);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
            inside = true;
            try {
                drawer.render();
            } finally {
                inside = false;
                GL20.glUseProgram(fogProgram);
                GL20.glUniform1f(scaleLocation, 1f);
            }
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GL11.glViewport(0, 0, w, h);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glEnable(GL11.GL_BLEND);
            GL14.glBlendEquation(GL14.GL_FUNC_ADD);
            GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColorMask(true, true, true, false);
            GL20.glUseProgram(composite);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, color);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            if (!logged) {
                logged = true;
                PZOLogger.info("[HalfResolutionFog] Compositing half-resolution fog");
            }
            return true;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, oldRenderbuffer);
            GL30.glBindVertexArray(oldVao);
            GL11.glPopAttrib();
            GL20.glUseProgram(oldProgram);
            WorldRenderScale.notifyRawProgram(oldProgram);
            ShaderHelper.forgetCurrentlyBound();
            zombie.core.textures.Texture.lastTextureID = -1;
            SpriteRenderer.ringBuffer.restoreVbos = true;
            SpriteRenderer.ringBuffer.restoreBoundTextures = true;
        }
    }

    public static void program(int program) {
        ShaderHelper.glUseProgramObjectARB(program);
        if (inside && program != 0) GL20.glUniform1f(scaleLocation, 2f);
    }

    public static void blend(int src, int dst) {
        if (inside) GL14.glBlendFuncSeparate(src, dst, GL11.GL_ONE, dst);
        else GL11.glBlendFunc(src, dst);
    }

    private static boolean prepare(int w, int h) {
        if (composite == 0) {
            composite = makeComposite();
            if (composite == 0) {
                failed = true;
                return false;
            }
            vao = GL30.glGenVertexArrays();
            framebuffer = GL30.glGenFramebuffers();
            color = GL11.glGenTextures();
            depth = GL30.glGenRenderbuffers();
        }
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer);
        if (w == width && h == height) return true;
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, color);
        int unpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        try {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, w, h, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
        }
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, color, 0);
        GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depth);
        GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, w, h);
        GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_RENDERBUFFER, depth);
        if (GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
            failed = true;
            PZOLogger.warn("[HalfResolutionFog] Fog framebuffer is incomplete");
            return false;
        }
        width = w;
        height = h;
        return true;
    }

    private static int makeComposite() {
        int vert = compile(GL20.GL_VERTEX_SHADER, """
            #version 130
            out vec2 uv;
            void main() {
                uv = vec2(gl_VertexID == 1 ? 2.0 : 0.0, gl_VertexID == 2 ? 2.0 : 0.0);
                gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
            }
            """);
        int frag = compile(GL20.GL_FRAGMENT_SHADER, """
            #version 130
            in vec2 uv;
            uniform sampler2D fogColor;
            out vec4 result;
            void main() { result = texture(fogColor, uv); }
            """);
        int program = 0;
        if (vert != 0 && frag != 0) {
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, vert);
            GL20.glAttachShader(program, frag);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                PZOLogger.warn("[HalfResolutionFog] " + GL20.glGetProgramInfoLog(program));
                GL20.glDeleteProgram(program);
                program = 0;
            }
        }
        if (vert != 0) GL20.glDeleteShader(vert);
        if (frag != 0) GL20.glDeleteShader(frag);
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_FALSE) return shader;
        PZOLogger.warn("[HalfResolutionFog] " + GL20.glGetShaderInfoLog(shader));
        GL20.glDeleteShader(shader);
        return 0;
    }

    static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "render", "()V");
        if (method == null) return false;
        int program = replaceStatic(method, "zombie/core/ShaderHelper", "glUseProgramObjectARB", "program", "(I)V");
        int blend = replaceStatic(method, "org/lwjgl/opengl/GL11", "glBlendFunc", "blend", "(II)V");
        if (program != 2 || blend != 1) return false;
        AsmSupport.prependSkip(method, SELF, "draw", "(Lzombie/iso/weather/fog/ImprovedFogDrawer;)Z");
        return true;
    }

    private static int replaceStatic(com.pzoptimizer.shaded.asm.tree.MethodNode method, String owner, String from, String to, String desc) {
        int count = 0;
        for (var insn : method.instructions.toArray()) {
            if (insn instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode call
                    && call.owner.equals(owner) && call.name.equals(from) && call.desc.equals(desc)) {
                call.owner = SELF;
                call.name = to;
                count++;
            }
        }
        return count;
    }
}
