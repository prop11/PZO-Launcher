package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * Loads LightingJNI and KahluaThread without running their static init, then retransforms them with the same patches
 * PZOptimAgent applies. A retransform verifies the new bytes, so bad bytecode fails here instead of in game.
 */
public final class LampAgent {
    public static volatile boolean lampPatched, breakpointPatched;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        ClassLoader app = ClassLoader.getSystemClassLoader();
        Class<?> lighting = Class.forName("zombie.iso.LightingJNI", false, app);
        Class<?> thread = Class.forName("se.krka.kahlua.vm.KahluaThread", false, app);
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                AsmSupport.REDEFINING.set(redefined);
                try {
                    if ("se/krka/kahlua/vm/Prototype".equals(name)) {
                        return AsmSupport.transform(bytes, loader, "test Prototype", LuaJitPatch::patchPrototype);
                    }
                    if ("se/krka/kahlua/j2se/KahluaTableImpl".equals(name)) {
                        return AsmSupport.transform(bytes, loader, "test KahluaTableImpl",
                            n -> GameThreadPatches.patchKahluaTable(n) & LuaLookupPatch.patchTable(n));
                    }
                    if ("zombie/iso/LightingJNI".equals(name)) {
                        byte[] out = AsmSupport.transform(bytes, loader, "test LightingJNI", LampLightCheck::patchLighting);
                        lampPatched = out != null;
                        return out;
                    }
                    if ("se/krka/kahlua/vm/KahluaThread".equals(name)) {
                        boolean[] done = new boolean[3];
                        byte[] out = AsmSupport.transform(bytes, loader, "test KahluaThread", n -> {
                            done[0] = LuaJitPatch.patchThread(n);
                            done[1] = LuaLookupPatch.patchThread(n);
                            done[2] = LuaBreakpointSkip.patchThread(n);
                            return done[0] || done[1] || done[2];
                        });
                        breakpointPatched = out != null && done[2];
                        return out;
                    }
                    return null;
                } catch (Throwable t) {
                    failure = t;
                    return null;
                } finally {
                    AsmSupport.REDEFINING.remove();
                }
            }
        }, true);
        for (String late : new String[] {"se.krka.kahlua.vm.Prototype", "se.krka.kahlua.integration.expose.LuaJavaInvoker",
                "se.krka.kahlua.integration.expose.MultiLuaJavaInvoker"}) {
            Class.forName(late, false, app);
        }
        inst.retransformClasses(lighting, thread);
    }
}
