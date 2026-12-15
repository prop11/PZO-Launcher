package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

public class PrewarmPatchCheck {
    public static void main(String[] args) throws Exception {
        ClassLoader game = PrewarmPatchCheck.class.getClassLoader();
        byte[] stock;
        try (var stream = game.getResourceAsStream("zombie/GameWindow.class")) {
            stock = stream.readAllBytes();
        }
        byte[] patched = AsmSupport.transform(stock, game, "body atlas prewarm", BodyAtlasPrewarmPatch::patchWindow);
        if (patched == null) throw new AssertionError("GameWindow prewarm hook did not apply");

        var node = new ClassNode();
        new ClassReader(patched).accept(node, 0);
        var frame = AsmSupport.findMethod(node, "frameStep", "()V");
        int probeLocal = -1;
        boolean frameClosed = false;
        int prewarmCalls = 0;
        for (var instruction : frame.instructions) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/core/profiling/PerformanceProfileFrameProbe") && call.name.equals("profile")
                    && call.getNext() instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) {
                probeLocal = store.var;
            }
            if (call.owner.equals("zombie/core/profiling/AbstractPerformanceProfileProbe") && call.name.equals("close")
                    && call.getPrevious() instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD
                    && load.var == probeLocal) {
                frameClosed = true;
            }
            if (call.owner.equals("com/pzoptimizer/EngineThreadGovernor") && call.name.equals("prewarmBodyAtlas")) {
                if (probeLocal < 0 || frameClosed) throw new AssertionError("Prewarm is outside the stock frame scope");
                prewarmCalls++;
            }
        }
        if (prewarmCalls != 1 || !frameClosed) throw new AssertionError("Expected one prewarm call and a stock frame close");
        if (BodyAtlasPrewarmPatch.patchWindow(node)) throw new AssertionError("Prewarm hook applied twice");

        class Verifier extends ClassLoader {
            Verifier() { super(game); }

            Class<?> defineWindow() {
                return defineClass("zombie.GameWindow", patched, 0, patched.length);
            }
        }
        new Verifier().defineWindow().getDeclaredMethods();
        System.out.println("PASS prewarm runs inside the stock frame scope, GameWindow verifies");
    }
}
