package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Applies the AnimState patch PZOptimAgent applies, nothing else. */
public final class AnimMemoAgent {
    public static volatile boolean patched;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if (!"zombie/core/skinnedmodel/advancedanimation/AnimState".equals(name)) return null;
                try {
                    byte[] out = AsmSupport.transform(bytes, loader, "test AnimState", AnimConditionMemoPatch::patchAnimState);
                    patched = out != null;
                    return out;
                } catch (Throwable t) {
                    failure = t;
                    return null;
                }
            }
        });
    }
}
