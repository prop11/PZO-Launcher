package com.pzoptimizer;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** What the Ahri card does to the options that belong to its game thread half. args: ahri on?, the players' cards on? */
public final class AhriGameCheck {

    private static final Set<LaunchOptimization> FOLLOWS = EnumSet.of(LaunchOptimization.PLAYER_SIGHT_BATCH,
        LaunchOptimization.ANIMAL_LOS_INDEX, LaunchOptimization.DRAW_PLAN, LaunchOptimization.CHAR_DRAW_PREP,
        LaunchOptimization.BONE_INDEX_LOOKUP, LaunchOptimization.ECS_COMPONENT_LOOKUP, LaunchOptimization.LIGHT_MEMO,
        LaunchOptimization.SIGHT_MEMO);
    private static final Set<LaunchOptimization> NEEDS = EnumSet.of(LaunchOptimization.FIXED_SIMULATION,
        LaunchOptimization.OFFSCREEN_ZOMBIE_TIER, LaunchOptimization.ZOMBIE_ANIMATION_LOD);

    public static void main(String[] args) {
        boolean ahri = Boolean.parseBoolean(args[0]), cards = Boolean.parseBoolean(args[1]);
        check(LaunchOptimization.AHRI_RENDERER.enabled() == ahri && AhriGame.on() == ahri, "Ahri card");
        for (LaunchOptimization o : FOLLOWS) check(o.enabled() == ahri, o + " follows Ahri whatever its saved value");
        for (LaunchOptimization o : NEEDS) check(o.enabled() == (ahri && cards), o + " needs Ahri and its card");
        // Nothing outside the two lists may have moved
        check(LaunchOptimization.SPRITE_QUAD_WRITER.enabled() == cards, "an option that isn't Ahri's follows its own card");
        check(LaunchOptimization.AMBIENT_ZONE_SCAN.enabled() == cards, "a default-on option that isn't Ahri's follows its own card");
        for (String key : AhriGame.FOLLOWS) {
            check(!AhriGame.NEEDS.contains(key), key + " is in both lists");
            for (boolean v : new boolean[] {false, true}) check(AhriGame.decide(key, v) == ahri, key);
        }
        for (String key : AhriGame.NEEDS) {
            check(!AhriGame.decide(key, false), key + " stays off with its card off");
            check(AhriGame.decide(key, true) == ahri, key);
        }
        for (String key : List.of("JVM_FogOfWar", "JVM_LuaCompiler", "JVM_PathfindBudget")) {
            check(AhriGame.decide(key, true) && !AhriGame.decide(key, false), key + " isn't Ahri's");
        }
        // Through the bridge, the way the settings arrive
        for (boolean v : new boolean[] {false, true}) {
            PZOEngineBridge.setJvmOption("JVM_BoneBatch", v);
            check(BoneBatch.isActive() == ahri, "bone batch through the bridge");
            PZOEngineBridge.setJvmOption("JVM_SilentZombieAudio", v);
            check(SilentZombieAudio.active == ahri, "silent zombies through the bridge");
            PZOEngineBridge.setJvmOption("JVM_FarThumpCadence", v);
            check(FarThumpCadence.active == (ahri && v), "far door checks through the bridge");
            PZOEngineBridge.setJvmOption("JVM_KnownMissingTextures", v);
            check(KnownMissingTextures.active == v, "an option that isn't Ahri's through the bridge");
        }
        System.out.println("PASS ahrigame: Ahri " + args[0] + ", cards " + args[1]);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
