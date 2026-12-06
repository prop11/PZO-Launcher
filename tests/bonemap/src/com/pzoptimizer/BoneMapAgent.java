package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Loads SkinTransformData before PZO's transformer, then retransforms it as PZOptimAgent's EARLY_TARGETS loop does. */
public final class BoneMapAgent {
    public static volatile boolean patched;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        Class<?> target = Class.forName("zombie.core.skinnedmodel.animation.AnimationPlayer$SkinTransformData", false,
            ClassLoader.getSystemClassLoader());
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if (!BoneMapCachePatch.OWNER.equals(name)) return null;
                AsmSupport.REDEFINING.set(redefined);
                try {
                    byte[] out = AsmSupport.transform(bytes, loader, "test SkinTransformData", BoneMapCachePatch::patch);
                    patched = out != null;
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
