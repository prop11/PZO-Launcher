package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import zombie.core.Core;
import org.lwjgl.opengl.GL20C;
import zombie.core.opengl.ShaderProgram;
import zombie.core.opengl.VBORenderer;

/*
 * Step 3.2. The tree hooks land where AhriTreeBatch expects them, the patched class verifies, and trees drawn the way
 * the patched renderTree does give the same pixels as one flush per tree. The run has more trees than the stock 4 KB
 * VBO holds (so the buffer fills inside a group), and a fading and a stencil tree in the middle that change the blend.
 */
final class TreeBatchProbe {
    private static final String TREES = AhriTreeBatchPatch.TREES;
    private static final int TREE_COUNT = 40, FADING = 17, STENCIL = 29;

    private TreeBatchProbe() {}

    static void check(String install) throws Exception {
        hooks(install);
        Class.forName(TREES.replace('/', '.'), true, TreeBatchProbe.class.getClassLoader());
        require(OpaqueProbeAgent.treesPatched, "FBORenderTrees loaded without the tree batching patch");
        pixels();
        restartCache();
        System.out.println("PASS: Ahri's VBO submission looks at primitive restart once a second per context, not every flush");
        System.out.println("PASS: plain trees share VBO flushes with each tree's own matrix (same pixels as a flush per tree, "
            + "across a full buffer and blend changes); hooks verify and install only on the supported build");
    }

    private static void hooks(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install); var in = jar.getInputStream(jar.getJarEntry(TREES + ".class"))) {
            stock = in.readAllBytes();
        }
        var node = new ClassNode();
        new ClassReader(AhriTreeBatchPatch.transform(stock, TreeBatchProbe.class.getClassLoader())).accept(node, 0);
        List<String> tree = calls(AsmSupport.findMethod(node, "renderTree", "(L" + TREES + "$Tree;)V"));
        int ready = tree.indexOf("AhriTreeBatch.treeReady"), mask = tree.indexOf("GL11.glDepthMask");
        int stencil = tree.indexOf("GL11.glEnable"), done = tree.indexOf("AhriTreeBatch.treeDone");
        int push = tree.lastIndexOf("FBORenderTrees.pushModelViewMatrix");
        require(push >= 0 && push < ready && ready < mask && mask < stencil, "treeReady not between the matrix push and the first state change: " + tree);
        require(done > stencil && tree.stream().filter("VBORenderer.flush"::equals).count() == 2,
            "only the first flush should become treeDone: " + tree);
        List<String> render = calls(AsmSupport.findMethod(node, "render", "()V"));
        int end = render.indexOf("AhriTreeBatch.endTrees"), pop = render.lastIndexOf("MatrixStack.pop");
        require(end >= 0 && end < pop && render.indexOf("GLStateRenderThread.restore") > pop,
            "endTrees must run before the projection pop: " + render);

        var modified = new ClassNode();
        new ClassReader(stock).accept(modified, 0);
        AsmSupport.findMethod(modified, "renderTree", "(L" + TREES + "$Tree;)V").instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        modified.accept(out);
        require(AhriTreeBatchPatch.transform(out.toByteArray(), TreeBatchProbe.class.getClassLoader()) == null,
            "modified FBORenderTrees accepted");
    }

    private static void restartCache() throws Exception {
        var can = AhriVboSubmission.class.getDeclaredMethod("canDrawArrays");
        var checked = AhriVboSubmission.class.getDeclaredField("restartCheckedNs");
        can.setAccessible(true);
        checked.setAccessible(true);
        checked.setLong(null, 0L);
        require((boolean) can.invoke(null), "array draws refused with primitive restart off");
        GL11C.glEnable(org.lwjgl.opengl.GL31.GL_PRIMITIVE_RESTART);
        try {
            require((boolean) can.invoke(null), "primitive restart queried again inside the second");
            checked.setLong(null, System.nanoTime() - 2_000_000_000L);
            require(!(boolean) can.invoke(null), "primitive restart turned on by another mod never noticed");
        } finally {
            GL11C.glDisable(org.lwjgl.opengl.GL31.GL_PRIMITIVE_RESTART);
            checked.setLong(null, 0L);
        }
        require((boolean) can.invoke(null), "array draws not back after primitive restart went off");
    }

    private static List<String> calls(MethodNode method) {
        List<String> out = new ArrayList<>();
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode m) out.add(m.owner.substring(m.owner.lastIndexOf('/') + 1) + "." + m.name);
        }
        return out;
    }

    private static void pixels() throws Exception {
        // The VBO line shaders register a file watcher relative to the game folder (the test runs from it)
        if (zombie.ZomboidFileSystem.instance.base.lowercaseUri == null) zombie.ZomboidFileSystem.instance.base.set(new java.io.File("."));
        if (zombie.core.VBO.GLVertexBufferObject.funcs == null) zombie.core.VBO.GLVertexBufferObject.init();
        Core core = Core.getInstance();
        VBORenderer vbor = VBORenderer.getInstance();
        org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glColorMask(true, true, true, true);
        GL11C.glViewport(0, 0, 64, 64);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        GL11C.glDepthMask(false);
        GL11C.glEnable(GL11C.GL_BLEND);
        core.projectionMatrixStack.push(core.projectionMatrixStack.alloc().identity());
        try {
            ShaderProgram program = lineShader();
            byte[] stock = draw(core, vbor, program, false);
            long saved = AhriTreeBatch.flushesSaved, batched = AhriTreeBatch.batched;
            byte[] grouped = draw(core, vbor, program, true);
            int lit = 0, x0 = 64, y0 = 64, x1 = -1, y1 = -1;
            for (int i = 0; i < stock.length; i += 4) {
                if (stock[i] == 0 && stock[i + 1] == 0 && stock[i + 2] == 0) continue;
                lit++;
                int x = (i / 4) % 64, y = (i / 4) / 64;
                x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x); y1 = Math.max(y1, y);
            }
            require(lit > 1000, "the test trees drew almost nothing: " + lit + " of 4096 pixels, in " + x0 + "," + y0 + " to " + x1 + "," + y1);
            require(java.util.Arrays.equals(stock, grouped), "batched trees differ from a flush per tree");
            require(AhriTreeBatch.batched - batched == TREE_COUNT - 2, "plain trees not batched: " + (AhriTreeBatch.batched - batched));
            require(AhriTreeBatch.flushesSaved - saved > TREE_COUNT / 2, "too few flushes saved: " + (AhriTreeBatch.flushesSaved - saved));
            require(core.modelViewMatrixStack.isEmpty(), "model-view stack left unbalanced");
        } finally {
            core.projectionMatrixStack.pop();
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            GL11C.glDepthMask(true);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        }
    }

    // What the patched renderTree does per tree, with a colored quad instead of the tree textures
    private static byte[] draw(Core core, VBORenderer vbor, ShaderProgram program, boolean batched) {
        GL11C.glClearColor(0f, 0f, 0f, 1f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
        GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        for (int i = 0; i < TREE_COUNT; i++) {
            Matrix4f modelView = core.modelViewMatrixStack.alloc().identity()
                .translate(-0.8f + i * 0.04f, -0.6f + (i % 5) * 0.3f, 0f).rotateZ(i * 0.3f).scale(0.5f + (i % 3) * 0.2f);
            core.modelViewMatrixStack.push(modelView);
            boolean fading = i == FADING, stencil = i == STENCIL;
            if (batched) AhriTreeBatch.treeReady(stencil, fading);
            if (fading) GL11C.glBlendFunc(GL11C.GL_ONE, GL11C.GL_ONE);
            if (stencil) GL11C.glBlendFunc(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            vbor.startRun(vbor.formatPositionColor);
            vbor.setMode(7);
            vbor.setDepthTest(false);
            vbor.setShaderProgram(program);
            vbor.addQuad(-0.3f, -0.3f, 0.3f, 0.3f, 0f, (i * 37 % 255) / 255f, (i * 91 % 255) / 255f, (i * 53 % 255) / 255f, 0.6f);
            vbor.endRun();
            if (batched) AhriTreeBatch.treeDone(vbor);
            else vbor.flush();
            core.modelViewMatrixStack.pop();
        }
        if (batched) AhriTreeBatch.endTrees();
        GL11C.glFinish();
        ByteBuffer pixels = BufferUtils.createByteBuffer(64 * 64 * 4);
        GL11C.glReadPixels(0, 0, 64, 64, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
        byte[] out = new byte[pixels.remaining()];
        pixels.get(out);
        return out;
    }

    // The game's own VBO line shader, built here because the game's shader loader needs more of the game than the
    // test has. It reads ModelViewProjection, which VBORenderer sets from the matrix stack top when each run starts.
    private static ShaderProgram lineShader() throws Exception {
        int id = GL20C.glCreateProgram();
        for (String stage : new String[] {"vert", "frag"}) {
            int shader = GL20C.glCreateShader(stage.equals("vert") ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER);
            GL20C.glShaderSource(shader, java.nio.file.Files.readString(java.nio.file.Path.of("media/shaders/vboRenderer_PositionColor." + stage)));
            GL20C.glCompileShader(shader);
            require(GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) != 0, GL20C.glGetShaderInfoLog(shader));
            GL20C.glAttachShader(id, shader);
            GL20C.glDeleteShader(shader);
        }
        GL20C.glLinkProgram(id);
        require(GL20C.glGetProgrami(id, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(id));
        ShaderProgram program = ShaderProgram.createShaderProgram("vboRenderer_PositionColor", false, false, false);
        var field = ShaderProgram.class.getDeclaredField("shaderId");
        field.setAccessible(true);
        field.setInt(program, id);
        var registered = ShaderProgram.class.getDeclaredMethod("onCompileSuccess");
        registered.setAccessible(true);
        registered.invoke(program);
        require(program.getUniform("ModelViewProjection", 35676) != null, "line shader has no ModelViewProjection");
        return program;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
