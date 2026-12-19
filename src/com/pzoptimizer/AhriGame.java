package com.pzoptimizer;

import java.util.Set;

/**
 * Ahri's game thread half. It owns PZO's game thread work: with Ahri off, the game runs these steps its own way.
 * PZO Enhancements reads on() too. Launch options that belong here are listed in LaunchOptimization.
 */
public final class AhriGame {

    private static final boolean ON = LaunchOptimization.AHRI_GAME.enabled();

    // Same result, less work: no card of their own, they follow the Ahri card
    static final Set<String> FOLLOWS = Set.of(
        "JVM_CutawayVisitTrim", "JVM_CollapseMemo", "JVM_CutawayRebakeFilter", "JVM_OcclusionReuse", "JVM_FogWalkSkip",
        "JVM_LightInfoOnce", "JVM_LampLightCheck", "JVM_PuddleFrameCache", "JVM_PuddleWorkers", "JVM_PuddleRedrawFilter",
        "JVM_TranslucentSort", "JVM_MatrixCheck", "JVM_BoneMapCache", "JVM_PaletteBulkCopy", "JVM_CullScoreMemo",
        "JVM_BoneBatch", "JVM_ActionReadParallel", "JVM_AnimConditionMemo", "JVM_SilentZombieAudio", "JVM_CrowdEdgeMemo",
        "JVM_ZombieTravelStats", "JVM_NoiseSweep", "JVM_FishNoiseCache", "JVM_HotPathTrims", "JVM_UsingPlayerTrack");

    // A player can notice these, so they keep their card and it needs Ahri
    static final Set<String> NEEDS = Set.of(
        "JVM_HordeHibernation", "JVM_IdleZombieTier", "JVM_HiddenZombiePoses", "JVM_DistantAnimSkip",
        "JVM_FarThumpCadence", "JVM_ZombieArrivalPacing", "JVM_PuddleRedrawPacing");

    private AhriGame() {}

    public static boolean on() {
        return ON;
    }

    /** What a live option really gets when the settings ask for value. */
    static boolean decide(String key, boolean value) {
        return decide(key, value, ON);
    }

    static boolean decide(String key, boolean value, boolean ahri) {
        if (FOLLOWS.contains(key)) return ahri;
        return value && (ahri || !NEEDS.contains(key));
    }
}
