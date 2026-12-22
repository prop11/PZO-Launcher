package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;

public final class AhriSimCheckAgent {
    static long cacheHits;
    static volatile boolean charPatched;
    static volatile boolean sqPatched;
    static volatile boolean bodyPatched;

    public static void premain(String args, Instrumentation instrumentation) {
        AnimalLosIndex.initialize(instrumentation);
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                    ProtectionDomain domain, byte[] bytes) {
                if (name == null || loader != AhriSimCheckAgent.class.getClassLoader()) return null;
                if (AhriSimPrepPatch.CHARACTER.equals(name)) {
                    byte[] p = AhriSimPrepPatch.transformCharacter(bytes, bytes, loader);
                    if (p != null) charPatched = true;
                    return p;
                }
                if (AhriSimPrepPatch.SQUARE.equals(name)) {
                    byte[] p = AhriSimPrepPatch.transformSquare(bytes, bytes, loader);
                    if (p != null) sqPatched = true;
                    return p;
                }
                if (AhriSimPrepPatch.DEAD_BODY.equals(name)) {
                    byte[] p = AhriSimPrepPatch.transformDeadBody(bytes, bytes, loader);
                    if (p != null) bodyPatched = true;
                    return p;
                }
                if (!AhriSimPrepPatch.SOUND.equals(name)) return null;
                byte[] patched = AhriSimPrepPatch.transformSound(bytes, loader);
                if (patched == null) return null;
                return AsmSupport.transform(patched, loader, "test vocal cache hits", node -> {
                    var method = AsmSupport.findMethod(node, "isListenerInRange", "(FFF)Z");
                    for (var insn : method.instructions) {
                        if (insn instanceof MethodInsnNode call && call.name.equals("cachedListenerRange")) {
                            call.owner = "com/pzoptimizer/AhriSimCheckAgent";
                            return true;
                        }
                    }
                    return false;
                });
            }
        });
    }

    public static int cachedListenerRange(float x, float y, float range) {
        int value = AhriSimPrep.cachedListenerRange(x, y, range);
        if (value >= 0) cacheHits++;
        return value;
    }
}
