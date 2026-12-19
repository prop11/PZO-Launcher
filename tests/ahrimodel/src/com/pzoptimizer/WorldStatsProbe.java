package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import zombie.core.Styles.AdditiveStyle;
import zombie.core.Styles.TransparentStyle;
import zombie.core.opengl.Shader;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.iso.fboRenderChunk.FBORenderTrees;
import zombie.viewCone.ChunkRenderShader;

/** Step 3.0 counters: run reasons, chunk rebinds and tree flushes on a known run list, and the ring patch itself. */
final class WorldStatsProbe {
    private static final sun.misc.Unsafe UNSAFE = unsafe();
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";

    static void check(String install) throws Exception {
        patch(install);
        counters();
        System.out.println("PASS: world counters classify run starts, chunk rebinds and tree flushes, skip UI, "
            + "and install only on the supported sprite ring, after the other ring patches");
    }

    private static void patch(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install); var in = jar.getInputStream(jar.getJarEntry(RING + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = WorldStatsProbe.class.getClassLoader();
        require(hasCall(AhriWorldStatsPatch.transform(stock, null, loader)), "counter call missing on the stock ring");
        byte[] backend = SpriteOpenGLBackendPatch.transform(stock, loader);
        require(backend != null, "sprite backend didn't patch the stock ring");
        byte[] chained = AhriWorldStatsPatch.transform(stock, backend, loader);
        require(hasCall(chained), "counter call missing after the backend patch");
        verifies(AhriWorldStatsPatch.transform(stock, null, loader));
        verifies(chained);

        var node = new ClassNode();
        new ClassReader(stock).accept(node, 0);
        AsmSupport.findMethod(node, "render", "()V").instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        node.accept(out);
        require(AhriWorldStatsPatch.transform(out.toByteArray(), null, loader) == null, "modified ring accepted");
    }

    // Loading and initializing in a throwaway loader runs the bytecode verifier on the patched ring
    static void verifies(byte[] bytes) throws Exception {
        verifies(RING, bytes);
    }

    static void verifies(String owner, byte[] bytes) throws Exception {
        String name = owner.replace('/', '.');
        var isolated = new ClassLoader(WorldStatsProbe.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (n.equals(name)) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        return c != null ? c : defineClass(n, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(n, resolve);
            }
        };
        Class<?> ring = Class.forName(name, true, isolated);
        require(ring.getClassLoader() == isolated, "patched ring not loaded from its own bytes");
        ring.getDeclaredMethods();
    }

    private static boolean hasCall(byte[] bytes) {
        if (bytes == null) return false;
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        var first = AsmSupport.findMethod(node, "render", "()V").instructions.getFirst();
        while (first != null && first.getOpcode() < 0) first = first.getNext();
        // The call goes first, before the stock code (or the backend's) can clear the runs
        for (var insn = first; insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) return call.owner.equals("com/pzoptimizer/AhriWorldStats") && call.name.equals("runs");
        }
        return false;
    }

    private static void counters() throws Exception {
        Class<?> runClass = Class.forName(RING.replace('/', '.') + "$StateRun");
        Texture a = (Texture) UNSAFE.allocateInstance(Texture.class);
        Texture b = (Texture) UNSAFE.allocateInstance(Texture.class);
        Texture c = (Texture) UNSAFE.allocateInstance(Texture.class);
        int chunk = 900_001, other = 900_002;
        Shader.ShaderMap.put(chunk, (Shader) UNSAFE.allocateInstance(ChunkRenderShader.class));
        try {
            List<TextureDraw> commands = new ArrayList<>();
            commands.add(shader(chunk));
            commands.add(shader(0));
            commands.add(shader(chunk));
            commands.add(shader(other));
            commands.add(shader(chunk));
            commands.add(trees(new boolean[][]{{false, false}, {false, false}, {true, false}, {false, false}, {false, true}}));

            Object[] runs = {
                run(runClass, a, null, 0, TransparentStyle.instance, null),
                run(runClass, b, null, 0, TransparentStyle.instance, null),
                run(runClass, b, c, 0, TransparentStyle.instance, null),
                run(runClass, b, c, 1, TransparentStyle.instance, null),
                run(runClass, b, c, 1, AdditiveStyle.instance, null),
                run(runClass, null, null, 1, AdditiveStyle.instance, commands),
                run(runClass, b, c, 1, AdditiveStyle.instance, null),
                run(runClass, b, c, 1, AdditiveStyle.instance, null),
            };
            Object frame1 = new Object(), frame2 = new Object();
            AhriWorldStats.record(runs, runs.length, frame1, false);
            AhriWorldStats.record(runs, 4, frame1, true);
            AhriWorldStats.record(runs, runs.length, frame2, false);
            String json = AhriWorldStats.diagnosticJson();
            for (String expect : new String[]{
                    "\"frames\":2,", "\"batches\":2,", "\"ui_batches\":1,", "\"ui_runs_per_frame\":2.0",
                    "\"runs_per_frame\":8.0", "\"sprite_quads_per_frame\":14.0",
                    "\"batch_start\":1.0", "\"commands\":1.0", "\"after_commands\":1.0", "\"texture\":1.0",
                    "\"texture_extra\":1.0", "\"attrib\":1.0", "\"style\":1.0", "\"other\":1.0",
                    "\"StartShader\":5.0", "\"zombie.iso.fboRenderChunk.FBORenderTrees\":1.0",
                    "\"chunk_draws_per_frame\":3.0", "\"chunk_program_switches_per_frame\":1.0",
                    "\"chunk_draws_after_other_commands_per_frame\":1.0",
                    "\"trees_per_frame\":5.0", "\"stencil_trees_per_frame\":1.0", "\"transparent_trees_per_frame\":1.0",
                    "\"tree_flushes_per_frame\":7.0", "\"tree_flushes_if_batched_per_frame\":6.0", "\"failed\":false"}) {
                require(json.contains(expect), "counter JSON lacks " + expect + ": " + json);
            }
        } finally {
            Shader.ShaderMap.remove(chunk);
        }
    }

    private static TextureDraw shader(int program) {
        var draw = new TextureDraw();
        draw.type = TextureDraw.Type.StartShader;
        draw.a = program;
        return draw;
    }

    private static TextureDraw trees(boolean[][] stencilTransparent) throws Exception {
        var drawer = (FBORenderTrees) UNSAFE.allocateInstance(FBORenderTrees.class);
        var list = new ArrayList<Object>();
        Class<?> treeClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderTrees$Tree");
        for (boolean[] flags : stencilTransparent) {
            Object tree = UNSAFE.allocateInstance(treeClass);
            set(treeClass, tree, "useStencil", flags[0]);
            set(treeClass, tree, "transparent", flags[1]);
            list.add(tree);
        }
        set(FBORenderTrees.class, drawer, "trees", list);
        var draw = new TextureDraw();
        draw.type = TextureDraw.Type.DrawQueued;
        draw.drawer = drawer;
        return draw;
    }

    private static Object run(Class<?> runClass, Texture t0, Texture t1, int attrib, Object style, List<TextureDraw> ops)
            throws Exception {
        Object run = UNSAFE.allocateInstance(runClass);
        set(runClass, run, "texture0", t0);
        set(runClass, run, "texture1", t1);
        set(runClass, run, "useAttribArray", (byte) attrib);
        set(runClass, run, "style", style);
        set(runClass, run, "length", ops == null ? 8 : 0);
        set(runClass, run, "ops", ops == null ? new ArrayList<TextureDraw>() : ops);
        return run;
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static sun.misc.Unsafe unsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
