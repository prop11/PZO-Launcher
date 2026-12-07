package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * Loads KahluaThread before any transformer exists, the way ZombieBuddy and its mods do in game, then registers the
 * same Kahlua patches PZOptimAgent applies and retransforms KahluaThread like its EARLY_TARGETS loop.
 */
public final class EarlyAgent {
    public static volatile boolean threadPatched, threadEarly;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        Class<?> thread = Class.forName("se.krka.kahlua.vm.KahluaThread", false, ClassLoader.getSystemClassLoader());
        threadEarly = true;
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                AsmSupport.REDEFINING.set(redefined);
                try {
                    switch (name == null ? "" : name) {
                        case "se/krka/kahlua/vm/Prototype":
                            return AsmSupport.transform(bytes, loader, "test Prototype", LuaJitPatch::patchPrototype);
                        case "se/krka/kahlua/j2se/KahluaTableImpl":
                            return AsmSupport.transform(bytes, loader, "test KahluaTableImpl",
                                n -> GameThreadPatches.patchKahluaTable(n) & LuaLookupPatch.patchTable(n));
                        case "se/krka/kahlua/vm/KahluaThread": {
                            boolean[] done = new boolean[2];
                            byte[] out = AsmSupport.transform(bytes, loader, "test KahluaThread", n -> {
                                done[0] = LuaJitPatch.patchThread(n);
                                done[1] = LuaLookupPatch.patchThread(n);
                                LuaCostPatch.patchThread(n);
                                return done[0] || done[1];
                            });
                            threadPatched = out != null && done[0] && done[1];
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
        // As PZOptimAgent does before its retransforms
        for (String late : new String[] {"se.krka.kahlua.vm.Prototype", "se.krka.kahlua.integration.expose.LuaJavaInvoker",
                "se.krka.kahlua.integration.expose.MultiLuaJavaInvoker"}) {
            Class.forName(late, false, thread.getClassLoader());
        }
        inst.retransformClasses(thread);
    }
}
