package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Loads SpriteRenderer without its static init and retransforms it with PZOptimAgent's patches; the JVM verifies them. */
public final class CaptureAgent {
    public static volatile boolean patched;
    public static volatile Throwable failure;

    public static void premain(String args, Instrumentation inst) throws Exception {
        Class<?> renderer = Class.forName("zombie.core.SpriteRenderer", false, ClassLoader.getSystemClassLoader());
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if (!"zombie/core/SpriteRenderer".equals(name)) return null;
                AsmSupport.REDEFINING.set(redefined);
                try {
                    boolean[] done = new boolean[2];
                    byte[] out = AsmSupport.transform(bytes, loader, "test SpriteRenderer", n -> {
                        done[0] = TextureHandoff.patchSpriteRenderer(n);
                        done[1] = FrameCapturePatch.patchRenderer(n);
                        return done[0] || done[1];
                    });
                    patched = out != null && done[1];
                    return out;
                } catch (Throwable t) {
                    failure = t;
                    return null;
                } finally {
                    AsmSupport.REDEFINING.remove();
                }
            }
        }, true);
        inst.retransformClasses(renderer);
    }
}
