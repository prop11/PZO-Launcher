package com.pzoptimizer.pzoe;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

// Verifying GameHud during transformation can recursively load the UI class being defined.
final class GameHudPatch {
    static final String CLOCK = "zombie/ui/Clock";
    static final String MOODLES = "zombie/ui/MoodlesUI";
    private static final String HOOK = "com/pzoptimizer/pzoe/GameHud";
    private static final String PLAYER = "Lzombie/characters/IsoPlayer;";
    private static final String CHARACTER = "Lzombie/characters/IsoGameCharacter;";
    private static final String TEXTURE_SET = "Lzombie/ui/MoodleTextureSet;";

    private GameHudPatch() {}

    static boolean patch(ClassNode type) {
        MethodNode render = null;
        for (MethodNode method : type.methods) {
            if ("render".equals(method.name) && "()V".equals(method.desc)) {
                render = method;
                break;
            }
        }
        if (render == null || !"zombie/ui/UIElement".equals(type.superName)) return false;
        boolean clock = CLOCK.equals(type.name);
        AbstractInsnNode start = render.instructions.getFirst();
        if (clock) {
            if (!hasField(type, "clockPlayer", PLAYER) || !hasField(type, "digital", "Z")
                || !hasField(type, "isAlarmSet", "Z") || !hasField(type, "isAlarmRinging", "Z")) return false;
        } else {
            if (!hasField(type, "isoGameCharacter", CHARACTER) || !hasField(type, "moodleUiState", "Ljava/util/Map;")
                || !hasField(type, "currentTextureSet", TEXTURE_SET) || !hasField(type, "mouseOver", "Z")
                || !hasField(type, "mouseOverSlot", "I")) return false;
            start = null;
            for (var instruction : render.instructions) {
                if (instruction instanceof MethodInsnNode call && "zombie/ui/UIManager".equals(call.owner)
                    && "getMillisSinceLastRender".equals(call.name) && "()D".equals(call.desc)) {
                    start = instruction;
                    break;
                }
            }
            if (start == null) return false;
        }

        LabelNode stock = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new FieldInsnNode(Opcodes.GETSTATIC, HOOK, "enabled", "Z"));
        hook.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        if (clock) {
            field(hook, CLOCK, "clockPlayer", PLAYER);
            field(hook, CLOCK, "digital", "Z");
            field(hook, CLOCK, "isAlarmSet", "Z");
            field(hook, CLOCK, "isAlarmRinging", "Z");
            hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "drawClock", "(L" + CLOCK + ";" + PLAYER + "ZZZ)Z", false));
        } else {
            field(hook, MOODLES, "isoGameCharacter", CHARACTER);
            field(hook, MOODLES, "moodleUiState", "Ljava/util/Map;");
            field(hook, MOODLES, "currentTextureSet", TEXTURE_SET);
            field(hook, MOODLES, "mouseOver", "Z");
            field(hook, MOODLES, "mouseOverSlot", "I");
            hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "drawMoodles",
                "(L" + MOODLES + ";" + CHARACTER + "Ljava/util/Map;" + TEXTURE_SET + "ZI)Z", false));
        }
        hook.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, type.superName, "render", "()V", false));
        hook.add(new InsnNode(Opcodes.RETURN));
        hook.add(stock);
        render.instructions.insertBefore(start, hook);
        return true;
    }

    private static boolean hasField(ClassNode type, String name, String desc) {
        return type.fields.stream().anyMatch(field -> name.equals(field.name) && desc.equals(field.desc));
    }

    private static void field(InsnList hook, String owner, String name, String desc) {
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new FieldInsnNode(Opcodes.GETFIELD, owner, name, desc));
    }
}
