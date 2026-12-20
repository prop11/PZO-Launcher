package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/**
 * Stops the crash when an animal lands after a fall (GitHub issue #104).
 *
 * The game runs the player's "fell on their knees" code on animals too. Now and then that tears a hole in the clothes,
 * and addHole throws because an animal has no HumanVisual (addDirt and addBlood check for animals, addHole does not).
 * Animals skip the knee fall completely: after the hole it hands out human wounds and voices, and a server would send a
 * HumanVisual packet that throws the same way. The health lost in the fall is worked out elsewhere and stays.
 */
public final class AnimalFallGuard {

    private static final String SELF = "com/pzoptimizer/AnimalFallGuard";
    private static final String CHECK_DESC = "(Lzombie/characters/IsoGameCharacter;)Z";

    private AnimalFallGuard() {}

    public static boolean isAnimal(zombie.characters.IsoGameCharacter character) {
        return character instanceof zombie.characters.animals.IsoAnimal;
    }

    static boolean patchCharacter(ClassNode node) {
        MethodNode knees = AsmSupport.findMethod(node, "fallenOnKnees", "(Z)V");
        MethodNode hole = AsmSupport.findMethod(node, "addHole", "(Lzombie/characterTextures/BloodBodyPartType;Z)Z");
        if (knees == null || hole == null) return false;
        AsmSupport.prependSkip(knees, SELF, "isAnimal", CHECK_DESC);

        LabelNode go = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "isAnimal", CHECK_DESC, false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, go));
        pre.add(new InsnNode(Opcodes.ICONST_0));
        pre.add(new InsnNode(Opcodes.IRETURN));
        pre.add(go);
        hole.instructions.insert(pre);
        return true;
    }
}
