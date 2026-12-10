package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicLong;
import zombie.MovingObjectUpdateScheduler;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.network.GameClient;
import zombie.characters.IsoZombie;
import zombie.iso.IsoMovingObject;

/**
 * Replaces the getUpdateSchedulerSimulationLevelForObject call in MovingObjectUpdateScheduler.startFrame. Vanilla
 * lowers the update rate of rendered zombies no player can see (alpha under 0.25), then bumps every object up a level
 * for each of the 25/35/45/55 average-FPS thresholds, so above 55 FPS unseen zombies are back to a full update every
 * frame. For those unseen zombies only, I run the vanilla method again with the FPS clamped to capFps, which is
 * exactly the level vanilla would pick at that frame rate. Visible zombies, players, other objects and each state's
 * minimum level are untouched. Also counts objects per level.
 *
 * JVM_OffscreenZombieTier: a zombie off every player's screen and more than 8 tiles away updates at most every 4th
 * frame, never below its state's minimum level. Stock keeps those at full rate above 55 FPS because they still count as
 * rendered. Whether a zombie is on screen is worked out from its own position, not from the scene cull, so a mod that
 * replaces the cull can't make every zombie look off screen.
 */
public final class UnseenZombieSimGovernor {

    private static volatile boolean active = true;
    private static volatile float capFps = 30.0f;
    private static final boolean OFFSCREEN_TIER = LaunchOptimization.OFFSCREEN_ZOMBIE_TIER.enabled();
    private static final float OFFSCREEN_NEAR = 8f;
    // Wider than the stock cull's 100 px, so a zombie about to walk into view is already back at its full rate
    private static final int OFFSCREEN_MARGIN = 300;
    public static final AtomicLong zombiesOffscreen = new AtomicLong();

    public static final AtomicLong zombiesCapped = new AtomicLong();
    public static final AtomicLong frames = new AtomicLong();
    // Zombies assigned per level, indexed by UpdateSchedulerSimulationLevel ordinal (SIXTEENTH .. FULL)
    public static final AtomicLong[] zombiesPerLevel = new AtomicLong[UpdateSchedulerSimulationLevel.numValues()];

    private static final MethodHandle VANILLA = lookupVanilla();

    static {
        for (int i = 0; i < zombiesPerLevel.length; i++) zombiesPerLevel[i] = new AtomicLong();
    }

    private UnseenZombieSimGovernor() {}

    private static MethodHandle lookupVanilla() {
        try {
            return MethodHandles.privateLookupIn(MovingObjectUpdateScheduler.class, MethodHandles.lookup())
                .findVirtual(MovingObjectUpdateScheduler.class, "getUpdateSchedulerSimulationLevelForObject",
                    MethodType.methodType(UpdateSchedulerSimulationLevel.class, IsoMovingObject.class, float.class));
        } catch (Throwable t) {
            PZOLogger.warn("[UnseenZombieSimGovernor] scheduler level method unavailable: " + t);
            return null;
        }
    }

    public static void setActive(boolean value) {
        active = value;
    }

    public static void setCapFps(float value) {
        capFps = value;
    }

    public static UpdateSchedulerSimulationLevel level(MovingObjectUpdateScheduler scheduler, IsoMovingObject obj, float averageFps) throws Throwable {
        UpdateSchedulerSimulationLevel sim = (UpdateSchedulerSimulationLevel) VANILLA.invokeExact(scheduler, obj, averageFps);
        if (obj instanceof IsoZombie) {
            float cap = capFps;
            // A Real Limbs body steps its physics in the zombie's update, so a capped rate would stall it
            if (active && averageFps > cap && sim != UpdateSchedulerSimulationLevel.minimum() && isUnseen(obj)
                    && !RealLimbsCompat.isBody(obj) && !ModApi.isFullRate((IsoZombie) obj)) {
                UpdateSchedulerSimulationLevel capped = (UpdateSchedulerSimulationLevel) VANILLA.invokeExact(scheduler, obj, cap);
                if (capped.ordinal() < sim.ordinal()) {
                    sim = capped;
                    zombiesCapped.incrementAndGet();
                }
            }
            if (OFFSCREEN_TIER && sim.ordinal() > UpdateSchedulerSimulationLevel.QUARTER.ordinal() && !GameClient.client
                    && obj.getDoRender() && !obj.isSceneCulled() && !RealLimbsCompat.isBody(obj)
                    && !ModApi.isFullRate((IsoZombie) obj) && offscreenAndFar((IsoZombie) obj)) {
                UpdateSchedulerSimulationLevel quarter = UpdateSchedulerSimulationLevel.QUARTER.max(obj.getMinimumSimulationLevel());
                if (quarter.ordinal() < sim.ordinal()) {
                    sim = quarter;
                    zombiesOffscreen.incrementAndGet();
                }
            }
            zombiesPerLevel[sim.ordinal()].incrementAndGet();
        }
        return sim;
    }

    private static boolean offscreenAndFar(IsoZombie zombie) {
        boolean anyPlayer = false;
        for (int i = 0; i < IsoPlayer.numPlayers; i++) {
            IsoPlayer player = IsoPlayer.players[i];
            if (player == null) continue;
            anyPlayer = true;
            if (zombie.DistTo(player) <= OFFSCREEN_NEAR) return false;
            int x = zombie.getScreenProperX(i), y = zombie.getScreenProperY(i);
            if (x >= -OFFSCREEN_MARGIN && y >= -OFFSCREEN_MARGIN
                    && x <= Core.getInstance().getOffscreenWidth(i) + OFFSCREEN_MARGIN
                    && y <= Core.getInstance().getOffscreenHeight(i) + OFFSCREEN_MARGIN) return false;
        }
        return anyPlayer;
    }

    // Same test vanilla uses to demote a rendered object: nobody sees it at alpha 0.25 or more, now or as a target
    private static boolean isUnseen(IsoMovingObject obj) {
        if (!obj.getDoRender() || obj.isSceneCulled()) {
            return false;
        }
        for (int i = 0; i < IsoPlayer.numPlayers; i++) {
            if (IsoPlayer.players[i] != null && (obj.getAlpha(i) >= 0.25f || obj.getTargetAlpha(i) >= 0.25f)) {
                return false;
            }
        }
        return true;
    }
}
