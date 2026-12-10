package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;

/** Bytecode side of OnePassFog, free of game types so the drawer's own transform loads none. */
final class OnePassFogPatch {
    private OnePassFogPatch() {}

    static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "render", "()V");
        if (method == null) return false;
        AsmSupport.prependSkip(method, "com/pzoptimizer/OnePassFog", "draw", "(Lzombie/iso/weather/fog/ImprovedFogDrawer;)Z");
        return true;
    }
}
