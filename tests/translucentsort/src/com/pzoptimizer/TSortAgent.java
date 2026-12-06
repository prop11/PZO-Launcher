package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Runs TranslucentSortPatch on FBORenderCell as it loads, the way PZOptimAgent does. */
public final class TSortAgent {
    public static volatile int patched = -1;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if (!TranslucentSortPatch.OWNER.equals(name)) return null;
                try {
                    byte[] out = AsmSupport.transform(bytes, loader, "test FBORenderCell", TranslucentSortPatch::patch);
                    patched = out == null ? 0 : TranslucentSortPatch.lastPatched;
                    return out;
                } catch (Throwable t) {
                    failure = t;
                    return null;
                }
            }
        });
    }
}
