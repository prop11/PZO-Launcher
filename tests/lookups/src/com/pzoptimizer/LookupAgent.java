package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;

public final class LookupAgent {
    static final List<String> TARGETS = List.of(LookupMemoPatch.ECS, LookupMemoPatch.OBJECT,
        LookupMemoPatch.SHADER, LookupMemoPatch.ANIM);

    public static void premain(String args, Instrumentation instrumentation) {
        var engine = new PZOptimAgent.EngineTransformer(IncompatibleModGuard.clearance());
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
                return name != null && TARGETS.contains(name) ? engine.transform(loader, name, redefined, domain, bytes) : null;
            }
        });
    }
}
