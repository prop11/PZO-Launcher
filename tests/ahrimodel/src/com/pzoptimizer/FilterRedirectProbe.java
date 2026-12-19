package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import java.lang.reflect.Method;

/*
 * The texture filter cache now stays on with PZOE loaded, because PZOE's own filter writes (its bloom changes the game
 * world texture's filter) go through TextureFilterCache too. Run PZOE's real ScreenPass through the redirect.
 */
final class FilterRedirectProbe {
    private FilterRedirectProbe() {}

    static void check() throws Exception {
        byte[] original;
        try (var in = FilterRedirectProbe.class.getClassLoader().getResourceAsStream("com/pzoptimizer/pzoe/ScreenPass.class")) {
            original = in.readAllBytes();
        }
        Class<?> type = Class.forName("com.pzoptimizer.PZOptimAgent$EngineTransformer");
        var unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Object transformer = unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
        Method redirect = type.getDeclaredMethod("redirectTextureFilterWrites", byte[].class);
        redirect.setAccessible(true);
        byte[] patched = (byte[]) redirect.invoke(transformer, (Object) original);
        require(patched != null, "ScreenPass was not changed");
        require(count(original, "org/lwjgl/opengl/GL11", "glTexParameteri") > 0, "ScreenPass has no filter writes to test");
        require(count(patched, "org/lwjgl/opengl/GL11", "glTexParameteri") == 0, "a ScreenPass filter write skipped the cache");
        require(count(patched, "com/pzoptimizer/TextureFilterCache", "glTexParameteri")
            == count(original, "org/lwjgl/opengl/GL11", "glTexParameteri"), "redirect count mismatch");
        System.out.println("PASS: PZOE's texture filter writes go through the filter cache");
    }

    private static int count(byte[] bytes, String owner, String name) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int n = 0;
        for (var m : node.methods) {
            for (var insn : m.instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) n++;
            }
        }
        return n;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
