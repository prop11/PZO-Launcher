package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.WeakHashMap;

/**
 * Distant zombie animation skipping (JVM_DistantAnimSkip) and its per-mod list.
 *
 * IsoWorld.sceneCullZombies sorts the zombies with a model by distance, then every zombieAnimationSpeedFalloffCount
 * zombies it updates the next ones' animation one frame less often, and past the numberZombiesBlended nearest it turns
 * blending off. Mods that drive zombies as people (Project A-Life NPCs) share those slots with the horde, so an NPC
 * 20 tiles off can be 30th in line and animate every 4th frame, which reads as freezing or snapping between poses.
 *
 * On: PZO's stronger values (4 and 16). Off: stock's (6 and 20). At the end of sceneCullZombies, zombies of a mod on
 * the card's list (they play an animation node from that mod's files, or were in the last HOLD_FRAMES frames) and
 * zombies marked full rate (PZOApi.markZombie) get skip 0 and the blending rule stock gives the nearest ones.
 *
 * No game type is named in a static initialiser, so loading this class while IsoWorld is being defined is safe.
 */
public final class AnimSkipExempt {

    public static final int STRONG_FALLOFF = 4, STRONG_BLENDED = 16;
    public static final int STOCK_FALLOFF = 6, STOCK_BLENDED = 20;
    // A listed mod's character can stand in a stock idle for a moment; keep it exempt that long
    private static final int HOLD_FRAMES = 300;
    // Stock only gives a model to the first 510
    private static final int STOCK_MODELS = 510;

    public static volatile boolean stronger = true;
    public static volatile boolean applied;
    public static long exempted;

    private static long frame;
    private static int seenGen = -1;
    // Game thread only
    private static final WeakHashMap<Object, Long> lastSeen = new WeakHashMap<>();
    private static final java.util.IdentityHashMap<Object, Boolean> nodeVerdict = new java.util.IdentityHashMap<>();

    private AnimSkipExempt() {}

    /** JVM_DistantAnimSkip: PZO's values or stock's. */
    public static void setStronger(boolean on) {
        stronger = on;
        try {
            zombie.core.PerformanceSettings.zombieAnimationSpeedFalloffCount = on ? STRONG_FALLOFF : STOCK_FALLOFF;
            zombie.core.PerformanceSettings.numberZombiesBlended = on ? STRONG_BLENDED : STOCK_BLENDED;
        } catch (Throwable ignored) {}
    }

    static void listChanged() {
        // Read on the game thread in after(); a stale verdict only lasts until then
        seenGen = -1;
    }

    /** End of IsoWorld.sceneCullZombies with its zombieWithModel list (already sorted nearest first). */
    public static void after(java.util.List<zombie.characters.IsoZombie> withModel) {
        if (!stronger || withModel == null || (!ModApi.zombieMarks && ModAnimNodes.SKIP.isEmpty())) return;
        frame++;
        if (seenGen != ModAnimNodes.SKIP.gen()) {
            seenGen = ModAnimNodes.SKIP.gen();
            nodeVerdict.clear();
            lastSeen.clear();
        }
        int n = Math.min(withModel.size(), STOCK_MODELS);
        for (int i = 0; i < n; i++) {
            zombie.characters.IsoZombie z = withModel.get(i);
            if (z == null || z.ghost || z.legsSprite == null || z.legsSprite.modelSlot == null) continue;
            // Real Limbs gives its bodies their models on its own exit of this method
            if (RealLimbsCompat.isBody(z) || !exempt(z)) continue;
            var model = z.legsSprite.modelSlot.model;
            if (model == null) continue;
            model.setInstanceSkip(0);
            if (model.animPlayer != null) {
                model.animPlayer.doBlending = !z.isAlphaAndTargetZero(0) || !z.isAlphaAndTargetZero(1)
                    || !z.isAlphaAndTargetZero(2) || !z.isAlphaAndTargetZero(3);
            }
            exempted++;
        }
    }

    private static boolean exempt(zombie.characters.IsoZombie z) {
        if (ModApi.isFullRate(z)) return true;
        if (ModAnimNodes.SKIP.isEmpty()) return false;
        if (playsListedNode(z)) {
            lastSeen.put(z, frame);
            return true;
        }
        Long at = lastSeen.get(z);
        if (at == null) return false;
        if (frame - at <= HOLD_FRAMES) return true;
        lastSeen.remove(z);
        return false;
    }

    private static boolean playsListedNode(zombie.characters.IsoZombie z) {
        var animator = z.getAdvancedAnimator();
        if (animator == null) return false;
        if (layerPlaysListed(animator.getRootLayer())) return true;
        for (int i = 0, c = animator.getSubLayerCount(); i < c; i++) {
            if (layerPlaysListed(animator.getSubLayerAt(i))) return true;
        }
        return false;
    }

    private static boolean layerPlaysListed(zombie.core.skinnedmodel.advancedanimation.AnimLayer layer) {
        if (layer == null) return false;
        var live = layer.getLiveAnimNodes();
        for (int i = 0, c = live.size(); i < c; i++) {
            var ln = live.get(i);
            Object node = ln == null ? null : ln.getSourceNode();
            if (node == null) continue;
            Boolean v = nodeVerdict.get(node);
            if (v == null) nodeVerdict.put(node, v = ModAnimNodes.from(ModAnimNodes.SKIP, node));
            if (v) return true;
        }
        return false;
    }

    /** Before every return of sceneCullZombies: AnimSkipExempt.after(this.zombieWithModel). */
    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "sceneCullZombies", "()V");
        if (m == null) return false;
        boolean field = false;
        for (FieldNode f : node.fields) {
            if ("zombieWithModel".equals(f.name) && "Ljava/util/List;".equals(f.desc) && (f.access & Opcodes.ACC_STATIC) == 0) field = true;
        }
        if (!field) return false;
        int returns = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && "com/pzoptimizer/AnimSkipExempt".equals(mi.owner)) return false;
            if (insn.getOpcode() == Opcodes.RETURN) {
                InsnList call = new InsnList();
                call.add(new VarInsnNode(Opcodes.ALOAD, 0));
                call.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "zombieWithModel", "Ljava/util/List;"));
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimSkipExempt", "after", "(Ljava/util/List;)V", false));
                m.instructions.insertBefore(insn, call);
                returns++;
            }
        }
        if (returns == 0) return false;
        applied = true;
        return true;
    }
}
