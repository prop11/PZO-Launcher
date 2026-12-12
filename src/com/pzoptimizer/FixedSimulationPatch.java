package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Bytecode side of FixedSimulation. Kept apart because FixedSimulation's own code makes the verifier load IsoPlayer,
 * IsoZombie and their supers; doing that inside the GameWindow transform left those classes unpatched.
 */
final class FixedSimulationPatch {
    private static final String SELF = "com/pzoptimizer/FixedSimulation";
    static volatile boolean worldHookReady;

    private FixedSimulationPatch() {}

    static boolean patchWindow(ClassNode node) {
        var frame = AsmSupport.findMethod(node, "frameStep", "()V");
        var logic = AsmSupport.findMethod(node, "logic", "()V");
        var render = AsmSupport.findMethod(node, "renderInternal", "()V");
        if (frame == null || logic == null || render == null) return false;
        int start = 0, wrap = 0, state = 0, lighting = 0, inlineLighting = 0, input = 0, ui = 0, cursor = 0;
        for (var n : frame.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(node.name) && call.name.equals("logic") && call.desc.equals("()V")) {
                frame.instructions.insertBefore(call, helper("beginFrame", "()V"));
                start++;
            } else if (call.owner.equals("zombie/iso/LightingThread") && call.name.equals("update") && call.desc.equals("()V")) {
                skip(frame, call, 1);
                lighting++;
            }
        }
        for (var n : render.instructions.toArray()) {
            if (n instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
                    && field.owner.equals("zombie/core/PerformanceSettings") && field.name.equals("lightingThread")) {
                var next = n.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                if (!(next instanceof JumpInsnNode skip) || skip.getOpcode() != Opcodes.IFNE) return false;
                var gate = new InsnList();
                gate.add(helper("shouldStep", "()Z"));
                gate.add(new JumpInsnNode(Opcodes.IFEQ, skip.label));
                render.instructions.insertBefore(n, gate);
                inlineLighting++;
            }
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/gameStates/GameStateMachine") && call.name.equals("render") && call.desc.equals("()V")) {
                render.instructions.set(call, helper("renderState", "(Lzombie/gameStates/GameStateMachine;)V"));
                wrap++;
            }
        }
        for (var n : logic.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/gameStates/GameStateMachine") && call.name.equals("update") && call.desc.equals("()V")) {
                logic.instructions.set(call, helper("updateState", "(Lzombie/gameStates/GameStateMachine;)V"));
                state++;
            } else if (call.owner.equals("zombie/input/Mouse") && call.name.equals("update") && call.desc.equals("()V")) {
                logic.instructions.set(call, helper("updateMouse", "()V"));
                input++;
            } else if (call.desc.equals("()V") && (call.owner.equals("zombie/input/GameKeyboard") && call.name.equals("update")
                    || call.owner.endsWith("/SinglePlayerClient") && call.name.equals("update")
                    || call.owner.endsWith("/SinglePlayerServer") && call.name.equals("update"))) {
                skip(logic, call, 0);
                input++;
            } else if (call.owner.equals("zombie/core/input/Input") && call.name.equals("updateGameThread")
                    && call.desc.equals("()V")) {
                skip(logic, call, 1);
                input++;
            } else if (call.owner.equals("zombie/ui/UIManager") && call.name.equals("update") && call.desc.equals("()V")) {
                // UI reads the mouse and keyboard state polled above; on a frame that skipped the poll it would
                // handle the last wheel notch or click again
                skip(logic, call, 0);
                ui++;
            } else if (call.owner.equals("zombie/input/Mouse") && call.name.equals("setCursorVisible") && call.desc.equals("(Z)V")) {
                // Shows the cursor every frame, and only the player update hides it again while aiming
                skip(logic, call, 1);
                cursor++;
            } else if (call.owner.equals("zombie/input/JoypadManager") && call.name.equals("isAPressed") && call.desc.equals("(I)Z")
                    && call.getOpcode() == Opcodes.INVOKEVIRTUAL) {
                skipFalse(logic, call);
            } else if (call.owner.equals("zombie/MapCollisionData") && call.name.equals("updateGameState") && call.desc.equals("()V")) {
                skip(logic, call, 1);
            } else if (call.owner.equals("zombie/CombatManager") && call.name.equals("update") && call.desc.equals("(Z)V")) {
                skip(logic, call, 2);
            }
        }
        return start == 1 && wrap == 1 && state == 1 && lighting == 1 && inlineLighting == 1 && input == 5 && ui == 1 && cursor == 1;
    }

    /** IsoMovingObject.renderlast drops a character's outline once it's drawn. */
    static boolean patchOutline(ClassNode node) {
        var last = AsmSupport.findMethod(node, "renderlast", "()V");
        return last != null && AsmSupport.redirectCalls(last, node.name, "setOutlineHighlight", "(IZ)V",
            SELF, "clearOutline", "(Lzombie/iso/IsoMovingObject;IZ)V") == 1;
    }

    /** The same for highlights that are set to draw once. */
    static boolean patchHighlight(ClassNode node) {
        var clear = AsmSupport.findMethod(node, "clearHighlightOnceFlag", "()V");
        return clear != null && AsmSupport.redirectCalls(clear, "zombie/iso/IsoObject", "setHighlighted", "(ZZ)V",
            SELF, "clearHighlight", "(Lzombie/iso/IsoObject;ZZ)V") == 1;
    }

    static boolean patchWorld(ClassNode node) {
        int count = 0;
        for (var method : node.methods) {
            if (!method.name.equals("renderInternal")) continue;
            for (var instruction : method.instructions.toArray()) {
                if (instruction instanceof MethodInsnNode call && call.owner.equals(node.name)
                        && call.name.equals("sceneCullZombies") && call.desc.equals("()V")) {
                    method.instructions.set(call, helper("sceneCull", "(Lzombie/iso/IsoWorld;)V"));
                    count++;
                }
            }
        }
        return count == 1;
    }

    private static void skip(MethodNode method, MethodInsnNode call, int words) {
        var invoke = new LabelNode();
        var end = new LabelNode();
        var branch = new InsnList();
        branch.add(helper("shouldStep", "()Z"));
        branch.add(new JumpInsnNode(Opcodes.IFNE, invoke));
        if (words > 0) branch.add(new InsnNode(words == 2 ? Opcodes.POP2 : Opcodes.POP));
        branch.add(new JumpInsnNode(Opcodes.GOTO, end));
        branch.add(invoke);
        method.instructions.insertBefore(call, branch);
        method.instructions.insert(call, end);
    }

    // a boolean instance call that answers false on frames that skip the input poll (receiver and int argument dropped)
    private static void skipFalse(MethodNode method, MethodInsnNode call) {
        var invoke = new LabelNode();
        var end = new LabelNode();
        var branch = new InsnList();
        branch.add(helper("shouldStep", "()Z"));
        branch.add(new JumpInsnNode(Opcodes.IFNE, invoke));
        branch.add(new InsnNode(Opcodes.POP));
        branch.add(new InsnNode(Opcodes.POP));
        branch.add(new InsnNode(Opcodes.ICONST_0));
        branch.add(new JumpInsnNode(Opcodes.GOTO, end));
        branch.add(invoke);
        method.instructions.insertBefore(call, branch);
        method.instructions.insert(call, end);
    }

    private static MethodInsnNode helper(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, name, desc, false);
    }
}
