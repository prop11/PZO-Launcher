package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Applies the fixed simulation patches as the game's classes load; -Xverify:all checks the result. */
public final class StepFramesAgent {
    static final Map<String, AsmSupport.NodeTransform> PATCHES = Map.of(
        "zombie/GameWindow", FixedSimulationPatch::patchWindow,
        "zombie/input/Mouse", FixedSimulationPatch::patchMouse,
        "zombie/iso/sprite/IsoReticle", node -> FixedSimulationPatch.patchReticle(node)
            && FixedSimulationPatch.patchReticleReset(node) && FixedSimulationPatch.patchAimTrace(node),
        "zombie/iso/IsoMovingObject", FixedSimulationPatch::patchOutline,
        "zombie/iso/fboRenderChunk/FBORenderObjectHighlight", FixedSimulationPatch::patchHighlight);
    static final Map<String, byte[]> done = new ConcurrentHashMap<>();

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                AsmSupport.NodeTransform patch = name == null ? null : PATCHES.get(name);
                if (patch == null) return null;
                byte[] out = AsmSupport.transform(bytes, loader, "test " + name, patch);
                if (out != null) done.put(name, out);
                return out;
            }
        });
    }
}
