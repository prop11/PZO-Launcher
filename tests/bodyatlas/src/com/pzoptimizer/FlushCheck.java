package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.*;

/** Runs against the real game jar: RenderJob.render flushes once, after the done check and before startDrawing. */
public class FlushCheck {
    public static void main(String[] a) throws Exception {
        byte[] stock;
        try (var in = ClassLoader.getSystemResourceAsStream("zombie/core/skinnedmodel/DeadBodyAtlas$RenderJob.class")) { stock = in.readAllBytes(); }
        byte[] out = AsmSupport.transform(stock, FlushCheck.class.getClassLoader(), "body sprite flush", BodySpriteFlush::patch);
        if (out == null) throw new AssertionError("not patched");
        ClassNode node = new ClassNode();
        new ClassReader(out).accept(node, 0);
        int flush = -1, start = -1, flushes = 0, i = 0, done = -1;
        for (AbstractInsnNode n : AsmSupport.findMethod(node, "render", "()V").instructions) {
            if (n instanceof FieldInsnNode f && f.name.equals("done") && done < 0) done = i;
            if (n instanceof MethodInsnNode m && m.name.equals("beforeBody")) { flush = i; flushes++; }
            if (n instanceof MethodInsnNode m && m.name.equals("startDrawing")) start = i;
            i++;
        }
        if (flushes != 1 || done < 0 || flush < done || start != flush + 1) throw new AssertionError("done " + done + " flush " + flush + " start " + start);
        // Full verification of the rewritten class, without running its static init
        ClassLoader game = FlushCheck.class.getClassLoader();
        ClassLoader own = new ClassLoader(game) {
            @Override protected Class<?> loadClass(String n, boolean r) throws ClassNotFoundException {
                if (!n.equals("zombie.core.skinnedmodel.DeadBodyAtlas$RenderJob")) return super.loadClass(n, r);
                Class<?> c = findLoadedClass(n);
                return c != null ? c : defineClass(n, out, 0, out.length);
            }
        };
        Class<?> c = own.loadClass("zombie.core.skinnedmodel.DeadBodyAtlas$RenderJob");
        java.lang.invoke.MethodHandles.privateLookupIn(c, java.lang.invoke.MethodHandles.lookup()).ensureInitialized(c);
        System.out.println("PASS flush sits right before startDrawing, class verifies");
    }
}
