package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Bytecode side of BootFast and ItemParamSwitch, free of game types. */
final class BootFastPatch {
    private static final String BOOT = "com/pzoptimizer/BootFast";

    private BootFastPatch() {}

    static boolean patchWindow(ClassNode node) {
        boolean any = false;
        if (LaunchOptimization.FMOD_ASYNC.enabled()) {
            MethodNode init = AsmSupport.findMethod(node, "mainThreadInit", "()V");
            MethodNode shared = AsmSupport.findMethod(node, "initShared", "()V");
            if (init != null && shared != null && fmodReady(init)) {
                swapCall(init, "fmod/fmod/FMODManager", "init", "()V", BOOT, "startFmod", "(Lfmod/fmod/FMODManager;)V");
                swapNew(init, "zombie/SoundManager", "soundManager", "()Lzombie/BaseSoundManager;");
                swapNew(init, "zombie/AmbientStreamManager", "ambientManager", "()Lzombie/BaseAmbientStreamManager;");
                swapNew(init, "fmod/fmod/FMODSoundBank", "soundBank", "()Lzombie/audio/BaseSoundBank;");
                shared.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "joinFmod", "()V", false));
                any = true;
            }
        }
        if (LaunchOptimization.ANIM_SETS_AT_BOOT.enabled()) {
            MethodNode shared = AsmSupport.findMethod(node, "initShared", "()V");
            MethodInsnNode load = shared == null ? null : single(shared, "zombie/scripting/ScriptManager", "Load", "()V");
            if (load != null) {
                shared.instructions.insert(load, new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "startAnimSets", "()V", false));
                any = true;
            }
        }
        return any;
    }

    // Every piece the FMOD swap touches must be there exactly once, or I leave the method alone
    private static boolean fmodReady(MethodNode m) {
        return single(m, "fmod/fmod/FMODManager", "init", "()V") != null
            && newCount(m, "zombie/SoundManager") == 1 && newCount(m, "zombie/AmbientStreamManager") == 1
            && newCount(m, "fmod/fmod/FMODSoundBank") == 1;
    }

    static boolean patchLogo(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "update", "()Lzombie/gameStates/GameStateMachine$StateAction;");
        if (m == null) return false;
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "skipLogos", "(Lzombie/gameStates/TISLogoState;)V", false));
        m.instructions.insert(hook);
        return true;
    }

    static boolean patchLoading(ClassNode node) {
        boolean any = false;
        if (LaunchOptimization.NO_LOAD_FADE.enabled()) {
            MethodNode exit = AsmSupport.findMethod(node, "exit", "()V");
            MethodInsnNode start = exit == null ? null : single(exit, "zombie/ui/ScreenFader", "startFadeToBlack", "()V");
            if (start != null) {
                exit.instructions.set(start, new InsnNode(Opcodes.POP));
                for (AbstractInsnNode insn : exit.instructions.toArray()) {
                    if (isCall(insn, "zombie/ui/ScreenFader", "isFading", "()Z")) {
                        InsnList no = new InsnList();
                        no.add(new InsnNode(Opcodes.POP));
                        no.add(new InsnNode(Opcodes.ICONST_0));
                        exit.instructions.insertBefore(insn, no);
                        exit.instructions.remove(insn);
                    }
                }
                any = true;
            }
        }
        if (LaunchOptimization.NO_INTRO_WAIT.enabled()) {
            FieldInsnNode site = null;
            MethodNode owner = null;
            int found = 0;
            for (MethodNode m : node.methods) {
                for (AbstractInsnNode insn : m.instructions.toArray()) {
                    if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals("zombie/gameStates/GameLoadingState")
                            && f.name.equals("time") && f.desc.equals("F") && next(f) instanceof LdcInsnNode ldc
                            && Float.valueOf(33.0f).equals(ldc.cst) && next(ldc) != null
                            && (next(ldc).getOpcode() == Opcodes.FCMPL || next(ldc).getOpcode() == Opcodes.FCMPG)) {
                        site = f;
                        owner = m;
                        found++;
                    }
                }
            }
            if (found == 1) {
                owner.instructions.insert(site, new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "introTime", "(F)F", false));
                any = true;
            }
        }
        return any;
    }

    static boolean patchMainMenu(ClassNode node) {
        MethodNode exit = AsmSupport.findMethod(node, "exit", "()V");
        if (exit == null) return false;
        LdcInsnNode fade = null;
        for (AbstractInsnNode insn : exit.instructions.toArray()) {
            if (insn instanceof LdcInsnNode ldc && Float.valueOf(250.0f).equals(ldc.cst)) {
                if (fade != null) return false;
                fade = ldc;
            }
        }
        if (fade == null) return false;
        // The fade-out divides the time since exit by this; 1 ms means it is done by the second frame
        fade.cst = 1.0f;
        return true;
    }

    static boolean patchAnimationSet(ClassNode node) {
        MethodNode get = AsmSupport.findMethod(node, "GetAnimationSet", "(Ljava/lang/String;Z)Lzombie/core/skinnedmodel/advancedanimation/AnimationSet;");
        MethodNode reset = AsmSupport.findMethod(node, "Reset", "()V");
        if (get == null || reset == null) return false;
        get.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "awaitAnimSets", "()V", false));
        reset.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, "awaitAnimSets", "()V", false));
        return true;
    }

    /**
     * Item.DoParam(String, String): each test is param.trim().equalsIgnoreCase("Name") followed by IFEQ (on to the next
     * test) or IFNE (into the body, for "a || b"). I follow that chain from its first test, note where each name's match
     * leads, and put a switch in front of the first test. Anything not on the chain is left as it is.
     */
    static boolean patchItem(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "DoParam", "(Ljava/lang/String;Ljava/lang/String;)V");
        if (m == null) return false;
        AbstractInsnNode first = null;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (testAt(insn) != null) {
                first = insn;
                break;
            }
        }
        if (first == null) return false;
        List<String> keys = new ArrayList<>();
        List<LabelNode> targets = new ArrayList<>();
        AbstractInsnNode at = first;
        while (at != null) {
            JumpInsnNode jump = testAt(at);
            if (jump == null) break;
            boolean trimmed = isCall(at.getNext(), "java/lang/String", "trim", "()Ljava/lang/String;");
            AbstractInsnNode constant = trimmed ? at.getNext().getNext() : at.getNext();
            // A test on the untrimmed name is marked so the lookup only takes names without surrounding spaces for it
            String key = (trimmed ? "" : "!") + ((String) ((LdcInsnNode) constant).cst).toLowerCase(Locale.ROOT);
            LabelNode match;
            AbstractInsnNode onward;
            if (jump.getOpcode() == Opcodes.IFEQ) {
                match = new LabelNode();
                m.instructions.insert(jump, match);
                onward = jump.label;
            } else {
                match = jump.label;
                onward = jump.getNext();
            }
            keys.add(key);
            targets.add(match);
            at = skipMeta(onward);
        }
        if (keys.size() < 16) return false;
        LabelNode chain = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 1));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ItemParamSwitch", "index", "(Ljava/lang/String;)I", false));
        hook.add(new TableSwitchInsnNode(0, keys.size() - 1, chain, targets.toArray(new LabelNode[0])));
        hook.add(chain);
        m.instructions.insertBefore(first, hook);
        ItemParamSwitch.keys = keys.toArray(new String[0]);
        return true;
    }

    // ALOAD 1; [INVOKEVIRTUAL String.trim]; LDC "name"; INVOKEVIRTUAL String.equalsIgnoreCase; IFEQ/IFNE
    private static JumpInsnNode testAt(AbstractInsnNode insn) {
        if (!(insn instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD || v.var != 1) return null;
        AbstractInsnNode a = insn.getNext();
        AbstractInsnNode b = isCall(a, "java/lang/String", "trim", "()Ljava/lang/String;") ? a.getNext() : a;
        if (!(b instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String)) return null;
        AbstractInsnNode c = b.getNext();
        if (!isCall(c, "java/lang/String", "equalsIgnoreCase", "(Ljava/lang/String;)Z")) return null;
        AbstractInsnNode d = c.getNext();
        if (d instanceof JumpInsnNode j && (j.getOpcode() == Opcodes.IFEQ || j.getOpcode() == Opcodes.IFNE)) return j;
        return null;
    }

    private static AbstractInsnNode skipMeta(AbstractInsnNode insn) {
        while (insn != null && insn.getOpcode() < 0) insn = insn.getNext();
        return insn;
    }

    private static AbstractInsnNode next(AbstractInsnNode insn) {
        return skipMeta(insn.getNext());
    }

    private static boolean isCall(AbstractInsnNode insn, String owner, String name, String desc) {
        return insn instanceof MethodInsnNode c && c.owner.equals(owner) && c.name.equals(name) && c.desc.equals(desc);
    }

    private static MethodInsnNode single(MethodNode m, String owner, String name, String desc) {
        MethodInsnNode found = null;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (isCall(insn, owner, name, desc)) {
                if (found != null) return null;
                found = (MethodInsnNode) insn;
            }
        }
        return found;
    }

    private static int newCount(MethodNode m, String type) {
        int n = 0;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW && t.desc.equals(type)) n++;
        }
        return n;
    }

    private static void swapCall(MethodNode m, String owner, String name, String desc, String toOwner, String toName, String toDesc) {
        MethodInsnNode call = single(m, owner, name, desc);
        m.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, toOwner, toName, toDesc, false));
    }

    // NEW type; DUP; INVOKESPECIAL type.<init>()V  ->  INVOKESTATIC BootFast.factory
    private static void swapNew(MethodNode m, String type, String factory, String desc) {
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW && t.desc.equals(type)
                    && t.getNext().getOpcode() == Opcodes.DUP && isCall(t.getNext().getNext(), type, "<init>", "()V")) {
                AbstractInsnNode dup = t.getNext(), ctor = dup.getNext();
                m.instructions.insertBefore(t, new MethodInsnNode(Opcodes.INVOKESTATIC, BOOT, factory, desc, false));
                m.instructions.remove(t);
                m.instructions.remove(dup);
                m.instructions.remove(ctor);
                return;
            }
        }
    }
}
