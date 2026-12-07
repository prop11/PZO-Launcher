package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * Loads KahluaThread before any transformer (as ZombieBuddy does in game), then applies every KahluaThread patch PZO
 * applies, LuaCostPatch included, through a retransform like PZOptimAgent's EARLY_TARGETS loop.
 */
public final class CostAgent {
    public static volatile boolean patched;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        Class<?> thread = Class.forName("se.krka.kahlua.vm.KahluaThread", false, ClassLoader.getSystemClassLoader());
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                AsmSupport.REDEFINING.set(redefined);
                try {
                    switch (name == null ? "" : name) {
                        case "se/krka/kahlua/vm/Prototype":
                            return AsmSupport.transform(bytes, loader, "test Prototype", LuaJitPatch::patchPrototype);
                        case "se/krka/kahlua/vm/KahluaThread": {
                            boolean[] done = new boolean[1];
                            byte[] out = AsmSupport.transform(bytes, loader, "test KahluaThread", n -> {
                                LuaJitPatch.patchThread(n);
                                LuaLookupPatch.patchThread(n);
                                LuaBreakpointSkip.patchThread(n);
                                done[0] = LuaCostPatch.patchThread(n);
                                return done[0];
                            });
                            patched = out != null && done[0];
                            return out;
                        }
                        default:
                            return null;
                    }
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
            Class.forName(late, false, thread.getClassLoader());
        }
        inst.retransformClasses(thread);
    }
}
