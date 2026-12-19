package com.pzoptimizer.pzoe;

import com.pzoptimizer.AsmSupport;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

public final class MoreLightsAgent {
    static volatile int patched;

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain pd, byte[] bytes) {
                if (!"zombie/core/skinnedmodel/model/ModelInstance$PlayerData".equals(name)
                    && !"zombie/core/skinnedmodel/model/ModelSlotRenderData".equals(name)) return null;
                byte[] out = AsmSupport.transform(bytes, loader, "test " + name, MuzzleFlashHooks::patch);
                if (out != null) patched++;
                return out;
            }
        });
    }
}
