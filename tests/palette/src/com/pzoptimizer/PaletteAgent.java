package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Loads the render data class before PZO's transformer, then retransforms it as PZOptimAgent's EARLY_TARGETS loop does. */
public final class PaletteAgent {
    public static volatile byte[] patched;
    public static volatile int which;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        Class<?> target = Class.forName(PalettePatch.OWNER.replace('/', '.'), false, ClassLoader.getSystemClassLoader());
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if (!PalettePatch.OWNER.equals(name)) return null;
                AsmSupport.REDEFINING.set(redefined);
                try {
                    byte[] out = AsmSupport.transform(bytes, loader, "test palette", PalettePatch::patch);
                    which = PalettePatch.lastPatched;
                    patched = out;
                    return out;
                } catch (Throwable t) {
                    failure = t;
                    return null;
                } finally {
                    AsmSupport.REDEFINING.remove();
                }
            }
        }, true);
        inst.retransformClasses(target);
    }
}
