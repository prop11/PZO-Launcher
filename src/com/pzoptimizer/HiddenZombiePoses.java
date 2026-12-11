package com.pzoptimizer;

import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicLong;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.animation.AnimationPlayer;

/**
 * Zombies that have a model but nobody can see are posed every 4th update (JVM_HiddenZombiePoses).
 *
 * The scene cull gives a zombie a model when it's on screen and either drawn or on a square a player could see, so a
 * zombie behind you (outside the vision cone, alpha 0) keeps its model and gets its full bone pass every frame
 * although nothing draws it. For those I run the update with updateBones off three times in four: the game's own path
 * for characters without a model, which still moves the animation on, fires its events and works out root motion and
 * angles. The 4th update poses it as usual, and the moment it starts fading in (alpha or target alpha above 0) it's
 * posed every update again, so the first frame it shows has a current pose.
 *
 * Left at full rate: zombies within 4 tiles of a player, ragdolls, animation recorders, Real Limbs bodies, zombies a
 * mod marked full rate, while the 3D camera mod draws its own view (it thins these itself) or poses zombies itself.
 */
public final class HiddenZombiePoses {

    public static volatile boolean active = true;

    private static final int EVERY = 4;
    private static final float NEAR = 4f;
    private static final int MAX_TRACKED = 8192;

    // Game thread only: updates skipped in a row per zombie
    private static final IdentityHashMap<IsoZombie, int[]> skipped = new IdentityHashMap<>();

    public static final AtomicLong posesSkipped = new AtomicLong();

    private HiddenZombiePoses() {}

    /** Replaces ModelSlot.Update in IsoGameCharacter.updateModelSlot. */
    public static void update(ModelManager.ModelSlot slot, float deltaT) {
        AnimationPlayer player = hold(slot);
        if (player == null) {
            slot.Update(deltaT);
            return;
        }
        player.updateBones = false;
        try {
            slot.Update(deltaT);
        } finally {
            player.updateBones = true;
        }
    }

    // The player to update without bones this time, or null for a normal update
    private static AnimationPlayer hold(ModelManager.ModelSlot slot) {
        if (!active || zombie.network.GameServer.server || !(slot.character instanceof IsoZombie z)
                || Thread.currentThread() != zombie.GameWindow.gameThread) return null;
        try {
            if (!hidden(z)) {
                skipped.remove(z);
                return null;
            }
            AnimationPlayer player = z.getAnimationPlayer();
            if (player == null || !player.updateBones || player.isRagdolling() || player.getMultiTrack().containsAnyRagdollTracks()
                    || z.isAnimationRecorderActive()) {
                skipped.remove(z);
                return null;
            }
            int[] n = skipped.get(z);
            if (n == null) {
                if (skipped.size() >= MAX_TRACKED) skipped.clear();
                skipped.put(z, n = new int[1]);
            }
            if (++n[0] >= EVERY) {
                n[0] = 0;
                return null;
            }
            posesSkipped.incrementAndGet();
            return player;
        } catch (RuntimeException e) {
            active = false;
            skipped.clear();
            PZOLogger.warn("[HiddenZombiePoses] off for this session: " + e);
            return null;
        }
    }

    private static boolean hidden(IsoZombie z) {
        if (ViewpointStanddownGovernor.ownViewNow() || ModApi.isFullRate(z) || RealLimbsCompat.isBody(z)) return false;
        if (ClassSightings.viewpointLoader != null && SharedPatchTakeover.modPosing()) return false;
        boolean anyPlayer = false;
        for (int i = 0; i < IsoPlayer.numPlayers; i++) {
            IsoPlayer p = IsoPlayer.players[i];
            if (p == null) continue;
            anyPlayer = true;
            if (!z.isAlphaAndTargetZero(i) || z.DistTo(p) <= NEAR) return false;
        }
        return anyPlayer;
    }

    /** Drops the counts when a save unloads. */
    public static void reset() {
        skipped.clear();
    }
}
