package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.FrameNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.LineNumberNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Three per-character calls rewritten without their allocations (JVM_HotPathTrims). Same answers.
 *
 * Stats.get: getOrDefault boxes the stat's default into a new Float on every call, hit or miss, and every character
 * reads its stats many times a frame. A plain get with the default only on a miss.
 *
 * AnimationPlayer.isBoneReparented: a captured lambda through PZArrayUtil.contains per call. A plain loop.
 *
 * StateMachine.getMinimumSimulationLevel: a for-each over the substates, so an Iterator per zombie per frame from the
 * update scheduler. An indexed loop.
 *
 * IsoPlayer.allPlayersAsleep: asked through GameTime.getMultiplier by nearly everything that updates, so thousands of
 * times a frame, and it runs isDead (body health) per player each time. With nobody asleep the answer is false
 * whatever their health, so I check the asleep flags first and only run the stock loop when someone sleeps.
 *
 * IsoGameCharacter render / renderlast: every character walks its whole inventory twice a frame to call
 * IUpdater.render / renderlast on items, and every stock IUpdater item has empty ones. The transformer checks each
 * class that implements IUpdater as it loads; while all of them are final items with empty render / renderlast, the
 * two loops are skipped. Any other implementor (a Java mod's item, a game update) puts the loops back for good.
 *
 * Each is a check at the top of the stock code, so turning the option off runs stock again.
 */
public final class HotPathTrims {

    public static volatile boolean active = true;

    // set once a class that implements IUpdater could draw something; never cleared
    static volatile boolean updaterDraws;

    private HotPathTrims() {}

    public static boolean on() {
        return active;
    }

    public static float stat(Map<?, ?> stats, Object stat) {
        Object v = stats.get(stat);
        return v != null ? (Float) v : ((zombie.characters.CharacterStat) stat).getDefaultValue();
    }

    public static boolean reparented(ArrayList<?> bindings, int boneIdx) {
        for (int i = 0, n = bindings.size(); i < n; i++) {
            if (((zombie.core.skinnedmodel.animation.AnimationBoneBindingPair) bindings.get(i)).getBoneIdxA() == boneIdx) return true;
        }
        return false;
    }

    public static zombie.UpdateSchedulerSimulationLevel minLevel(Object current, List<?> subStates) {
        if (current == null) return zombie.UpdateSchedulerSimulationLevel.minimum();
        zombie.UpdateSchedulerSimulationLevel level = ((zombie.ai.State) current).getMinimumSimulationLevel();
        for (int i = 0, n = subStates.size(); i < n; i++) {
            zombie.ai.StateMachine.SubstateSlot slot = (zombie.ai.StateMachine.SubstateSlot) subStates.get(i);
            if (!slot.isEmpty()) level = level.max(slot.getState().getMinimumSimulationLevel());
        }
        return level;
    }

    public static boolean nobodyAsleep() {
        if (!active) return false;
        zombie.characters.IsoPlayer[] players = zombie.characters.IsoPlayer.players;
        for (int i = 0, n = zombie.characters.IsoPlayer.numPlayers; i < n; i++) {
            zombie.characters.IsoPlayer p = players[i];
            if (p != null && p.isAsleep()) return false;
        }
        return true;
    }

    public static boolean skipItemUpdaters() {
        return active && !updaterDraws;
    }

    private static final byte[] UPDATER = "zombie/interfaces/IUpdater".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);

    /** Called by the transformer for every class it is handed (before any edit). */
    static void noteClass(String className, byte[] bytes) {
        if (updaterDraws || bytes == null || className == null) return;
        if ("zombie/inventory/InventoryItem".equals(className) || "zombie/entity/GameEntity".equals(className)) {
            // HandWeapon and WeaponPart get renderlast from here
            if (drawsIn(bytes, "renderlast")) unsafe(className, "renderlast is not empty");
            return;
        }
        if (!contains(bytes, UPDATER) || "zombie/interfaces/IUpdater".equals(className)) return;
        try {
            ClassReader r = new ClassReader(bytes);
            boolean implementsIt = false;
            for (String i : r.getInterfaces()) if ("zombie/interfaces/IUpdater".equals(i)) implementsIt = true;
            if (!implementsIt) return;
            int access = r.getAccess();
            if ((access & Opcodes.ACC_INTERFACE) != 0 || (access & Opcodes.ACC_FINAL) == 0) {
                unsafe(className, "can be extended");
                return;
            }
            ClassNode node = new ClassNode();
            r.accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            MethodNode render = AsmSupport.findMethod(node, "render", "()V");
            MethodNode last = AsmSupport.findMethod(node, "renderlast", "()V");
            if (render == null || !empty(render)) {
                unsafe(className, "render is not empty");
            } else if (last != null ? !empty(last) : !"zombie/inventory/InventoryItem".equals(node.superName)) {
                unsafe(className, "renderlast is not empty");
            }
        } catch (Throwable t) {
            unsafe(className, "unreadable (" + t + ")");
        }
    }

    private static boolean drawsIn(byte[] bytes, String name) {
        try {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            MethodNode m = AsmSupport.findMethod(node, name, "()V");
            return m != null && !empty(m);
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean empty(MethodNode m) {
        if (m.instructions == null) return false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == -1) continue;
            return insn.getOpcode() == Opcodes.RETURN;
        }
        return false;
    }

    private static void unsafe(String className, String why) {
        updaterDraws = true;
        PZOLogger.info("[PZO HotPathTrims] inventory item draw loops stay stock: " + className + " " + why);
    }

    private static boolean contains(byte[] hay, byte[] needle) {
        byte first = needle[0];
        for (int i = 0, end = hay.length - needle.length; i <= end; i++) {
            if (hay[i] != first) continue;
            int j = 1;
            while (j < needle.length && hay[i + j] == needle[j]) j++;
            if (j == needle.length) return true;
        }
        return false;
    }

    private static boolean already(MethodNode m) {
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && "com/pzoptimizer/HotPathTrims".equals(mi.owner)) return true;
        }
        return false;
    }

    // "if (HotPathTrims.on()) return <body>;" in front of the stock code
    private static void prefix(MethodNode m, InsnList body, int returnOp) {
        InsnList pre = new InsnList();
        LabelNode stock = new LabelNode();
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "on", "()Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(body);
        pre.add(new InsnNode(returnOp));
        pre.add(stock);
        m.instructions.insert(pre);
    }

    static boolean patchStats(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "get", "(Lzombie/characters/CharacterStat;)F");
        if (m == null || already(m)) return false;
        InsnList b = new InsnList();
        b.add(new VarInsnNode(Opcodes.ALOAD, 0));
        b.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "stats", "Ljava/util/Map;"));
        b.add(new VarInsnNode(Opcodes.ALOAD, 1));
        b.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "stat", "(Ljava/util/Map;Ljava/lang/Object;)F", false));
        prefix(m, b, Opcodes.FRETURN);
        return true;
    }

    static boolean patchAnimationPlayer(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "isBoneReparented", "(I)Z");
        if (m == null || already(m)) return false;
        InsnList b = new InsnList();
        b.add(new VarInsnNode(Opcodes.ALOAD, 0));
        b.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "reparentedBoneBindings", "Ljava/util/ArrayList;"));
        b.add(new VarInsnNode(Opcodes.ILOAD, 1));
        b.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "reparented", "(Ljava/util/ArrayList;I)Z", false));
        prefix(m, b, Opcodes.IRETURN);
        return true;
    }

    static boolean patchStateMachine(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getMinimumSimulationLevel", "()Lzombie/UpdateSchedulerSimulationLevel;");
        if (m == null || already(m)) return false;
        InsnList b = new InsnList();
        b.add(new VarInsnNode(Opcodes.ALOAD, 0));
        b.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "currentState", "Lzombie/ai/State;"));
        b.add(new VarInsnNode(Opcodes.ALOAD, 0));
        b.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "subStates", "Ljava/util/List;"));
        b.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "minLevel",
            "(Ljava/lang/Object;Ljava/util/List;)Lzombie/UpdateSchedulerSimulationLevel;", false));
        prefix(m, b, Opcodes.ARETURN);
        return true;
    }

    static boolean patchPlayer(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "allPlayersAsleep", "()Z");
        if (m == null || already(m)) return false;
        InsnList pre = new InsnList();
        LabelNode stock = new LabelNode();
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "nobodyAsleep", "()Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(new InsnNode(Opcodes.ICONST_0));
        pre.add(new InsnNode(Opcodes.IRETURN));
        pre.add(stock);
        m.instructions.insert(pre);
        return true;
    }

    /** Both inventory IUpdater loops of IsoGameCharacter; true only when both were found. */
    static boolean patchCharacterUpdaters(ClassNode node) {
        int done = 0;
        for (MethodNode m : node.methods) {
            if (!"render".equals(m.name) && !"renderlast".equals(m.name)) continue;
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEINTERFACE
                        && "zombie/interfaces/IUpdater".equals(mi.owner) && "()V".equals(mi.desc)
                        && (mi.name.equals("render") || mi.name.equals("renderlast")) && guardLoop(m, mi)) {
                    done++;
                }
            }
        }
        return done == 2;
    }

    // for (int i = 0; i < this.inventory.items.size(); i++) { ... IUpdater call ... }
    // gets "if (HotPathTrims.skipItemUpdaters()) goto <after loop>;" in front of "i = 0"
    private static boolean guardLoop(MethodNode m, AbstractInsnNode call) {
        JumpInsnNode exit = null;
        for (AbstractInsnNode p = call.getPrevious(); p != null; p = p.getPrevious()) {
            if (p.getOpcode() == Opcodes.IF_ICMPGE) {
                AbstractInsnNode size = real(p.getPrevious(), false);
                if (size instanceof MethodInsnNode sm && "java/util/ArrayList".equals(sm.owner) && "size".equals(sm.name)) {
                    exit = (JumpInsnNode) p;
                }
                break;
            }
        }
        if (exit == null) return false;
        // back from the size test to the loop head label
        LabelNode head = null;
        for (AbstractInsnNode p = exit.getPrevious(); p != null; p = p.getPrevious()) {
            if (p instanceof LabelNode l) {
                head = l;
                break;
            }
            if (p instanceof JumpInsnNode) return false;
        }
        if (head == null) return false;
        AbstractInsnNode store = real(head.getPrevious(), false);
        if (!(store instanceof VarInsnNode st) || st.getOpcode() != Opcodes.ISTORE) return false;
        AbstractInsnNode zero = real(store.getPrevious(), false);
        if (zero == null || zero.getOpcode() != Opcodes.ICONST_0) return false;
        AbstractInsnNode before = real(zero.getPrevious(), false);
        if (before != null && before.getOpcode() == Opcodes.IFNE && real(before.getPrevious(), false) instanceof MethodInsnNode g
                && "com/pzoptimizer/HotPathTrims".equals(g.owner)) {
            return false;
        }
        boolean backEdge = false;
        for (AbstractInsnNode p = call.getNext(); p != null; p = p.getNext()) {
            if (p instanceof JumpInsnNode j && j.getOpcode() == Opcodes.GOTO) {
                backEdge = j.label == head;
                break;
            }
        }
        if (!backEdge) return false;
        InsnList guard = new InsnList();
        guard.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/HotPathTrims", "skipItemUpdaters", "()Z", false));
        guard.add(new JumpInsnNode(Opcodes.IFNE, exit.label));
        m.instructions.insertBefore(zero, guard);
        return true;
    }

    private static AbstractInsnNode real(AbstractInsnNode n, boolean forward) {
        while (n != null && (n instanceof LabelNode || n instanceof LineNumberNode || n instanceof FrameNode)) {
            n = forward ? n.getNext() : n.getPrevious();
        }
        return n;
    }
}
