package com.pzoptimizer;

import zombie.MovingObjectUpdateScheduler;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.characters.IsoZombie;

/**
 * Lets zombies on a slow update tier still take ZombieGroupManager's once-a-second group tick (JVM_ZombieGroupTick).
 *
 * The manager only acts on the one frame where its tick counter wrapped to 0. A zombie updated every 16th frame is
 * there for that frame about once in 16 ticks, so wandering groups that drop to a slow tier stay idle about twice as
 * long as at full rate. A zombie updated every m frames gets exactly one update inside the m frames that start at the
 * tick, so I count the tick for it there. Full-rate zombies see the stock test unchanged.
 */
public final class ZombieGroupTick {
    // Scheduler frame the last tick happened in. The tick runs before the scheduler counts the frame, so it is one less
    // than the frame the zombies update in
    private static volatile long tickFrame = Long.MIN_VALUE / 2;

    private ZombieGroupTick() {}

    /** ZombieGroupManager.preupdate, where its counter wraps to 0. */
    public static void ticked() {
        tickFrame = MovingObjectUpdateScheduler.instance.getFrameCounter();
    }

    /** Stands in for the tickCount read in ZombieGroupManager.update: 0 means the tick counts for this zombie. */
    public static float tickCount(float tickCount, IsoZombie zombie) {
        if (tickCount == 0f || zombie == null) return tickCount;
        UpdateSchedulerSimulationLevel level = zombie.getCurrentSimulationLevel();
        int mod = level == null ? 1 : level.getFrameMod();
        if (mod <= 1) return tickCount;
        long since = MovingObjectUpdateScheduler.instance.getFrameCounter() - tickFrame;
        return since >= 1 && since <= mod ? 0f : tickCount;
    }
}
