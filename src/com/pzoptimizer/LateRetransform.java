package com.pzoptimizer;

import java.lang.instrument.Instrumentation;

/**
 * Patched classes that can come in unpatched. A class first loaded inside another class's transform, or by the
 * verifier during a retransform, skips every transformer; AnimationPlayer$SkinTransformData did (bone map cache never
 * applied in game, 2026-12-06). From a safe point a few seconds in, outside any transform: a class not loaded yet is
 * loaded now (through the transformer), one already loaded stock is retransformed. Only for patches that change method
 * bodies; a retransform can't add members.
 *
 * No game types here: called from the frame hook in SpriteRenderer.
 */
final class LateRetransform {

    private static volatile boolean done;
    private static int checks;

    private LateRetransform() {}

    static void check() {
        if (done) return;
        if (BoneMapCachePatch.applied || ++checks > 3) {
            done = true;
            return;
        }
        try {
            Class<?> c = Class.forName(BoneMapCachePatch.OWNER.replace('/', '.'), false, LateRetransform.class.getClassLoader());
            if (!BoneMapCachePatch.applied) {
                Instrumentation inst = PZOptimAgent.getInstrumentation();
                if (inst != null && inst.isModifiableClass(c)) inst.retransformClasses(c);
                PZOLogger.info("[PZO Agent] " + c.getName() + " came in unpatched; retransformed: "
                    + (BoneMapCachePatch.applied ? "patched" : "still stock"));
            }
            if (BoneMapCachePatch.applied) done = true;
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Agent] late retransform of SkinTransformData failed: " + t);
            done = true;
        }
    }
}
