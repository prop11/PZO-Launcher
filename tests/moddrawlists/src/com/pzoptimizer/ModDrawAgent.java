package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Applies the mod drawing list patches as the game's classes load; -Xverify:all checks the result. */
public final class ModDrawAgent {
    static final Map<String, AsmSupport.NodeTransform> PATCHES = Map.of(
        "zombie/core/SpriteRenderer", n -> FrameCapturePatch.patchRenderer(n) & ModDrawListsPatch.patchRenderer(n),
        "zombie/core/sprite/SpriteRendererStates", ModDrawListsPatch::patchStates,
        "zombie/iso/fboRenderChunk/FBORenderCell", ModDrawListsPatch::patchCell,
        "zombie/gameStates/IngameState", ModDrawListsPatch::patchIngame,
        "zombie/GameWindow", ModDrawListsPatch::patchWindow);
    static final Map<String, Boolean> done = new ConcurrentHashMap<>();

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                AsmSupport.NodeTransform patch = name == null ? null : PATCHES.get(name);
                if (patch == null) return null;
                byte[] out = AsmSupport.transform(bytes, loader, "test " + name, patch);
                done.put(name, out != null);
                return out;
            }
        });
    }
}
