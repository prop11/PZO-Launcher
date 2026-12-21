package com.pzoptimizer;
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.Set;
public final class OpaqueProbeAgent {
    static volatile boolean treesPatched;

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader, String name, Class<?> live,
                    ProtectionDomain domain, byte[] bytes) {
                if (AhriTreeBatchPatch.TREES.equals(name)) {
                    byte[] trees = AhriTreeBatchPatch.transform(bytes, loader);
                    if (trees == null || !AsmSupport.changedMethodNames(bytes, trees).equals(Set.of("render", "renderTree"))) {
                        throw new AssertionError("Unexpected tree batching rewrite");
                    }
                    treesPatched = true;
                    return trees;
                }
                if (AhriModelSubmissionPatch.MODEL.equals(name) || AhriModelSubmissionPatch.ANIMATED.equals(name)) {
                    byte[] submitted = AhriModelSubmissionPatch.transform(name, bytes, loader);
                    if (submitted == null || !AsmSupport.changedMethodNames(bytes, submitted).equals(AhriModelSubmissionPatch.MODEL.equals(name)
                            ? Set.of("DrawVehicle") : Set.of("DrawCharSingular", "Render"))) {
                        throw new AssertionError("Unexpected vehicle or preview rewrite");
                    }
                    return submitted;
                }
                if (!AhriOpaqueModelPatch.OWNER.equals(name)) return null;
                byte[] result = AhriOpaqueModelPatch.transform(bytes, bytes, loader);
                if (result != null) result = AsmSupport.transform(result, loader, "vehicle batch", AhriModelSubmissionPatch::slot);
                if (result == null || !AsmSupport.changedMethodNames(bytes, result).equals(
                        Set.of("performRenderCharacter", "render", "renderVehicle"))) {
                    throw new AssertionError("Unexpected opaque model rewrite");
                }
                System.out.println("Verified the Build 42 character model queue hook");
                return result;
            }
        });
    }
}
