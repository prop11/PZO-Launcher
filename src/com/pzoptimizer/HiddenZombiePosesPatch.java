package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

/** Bytecode side of HiddenZombiePoses, no game types (it runs while IsoGameCharacter is being defined). */
final class HiddenZombiePosesPatch {
    private HiddenZombiePosesPatch() {}

    /** IsoGameCharacter.updateModelSlot: modelSlot.Update(dt) -> HiddenZombiePoses.update(modelSlot, dt). */
    static boolean patchCharacter(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "updateModelSlot", "()V");
        if (m == null) return false;
        return AsmSupport.redirectCalls(m, "zombie/core/skinnedmodel/ModelManager$ModelSlot", "Update", "(F)V",
            "com/pzoptimizer/HiddenZombiePoses", "update", "(Lzombie/core/skinnedmodel/ModelManager$ModelSlot;F)V") == 1;
    }
}
