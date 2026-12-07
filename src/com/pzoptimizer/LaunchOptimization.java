package com.pzoptimizer;

import java.util.EnumSet;

enum LaunchOptimization {
    AMBIENT_ZONE_SCAN("AmbientZoneScan", "disableAmbientZoneScan", true),
    ASSET_PIXEL_DECODE("AssetPixelDecode", "disableAssetPixelDecode", true),
    ZOMBIE_MODEL_BATCH("ZombieModelBatch", "zombieModelBatch", false),
    RESIDENT_PUDDLES("ResidentPuddles", "residentPuddles", false),
    HALF_RESOLUTION_FOG("HalfResolutionFog", "halfResolutionFog", false),
    ATLAS_SPRITE_BATCH("AtlasSpriteBatch", "atlasSpriteBatch", false),
    PLAYER_SIGHT_BATCH("PlayerSightBatch", "playerSightBatch", false),
    RETAINED_PANEL_DRAW("RetainedPanelDraw", "retainedPanelDraw", false),
    BLOOD_TEXTURE_APPEND("BloodTextureAppend", "bloodTextureAppend", false),
    // The profiler's loading report times every Lua file and handler until the game starts (LuaCost)
    PROFILER_LOAD_REPORT("ProfilerLoadReport", "disableProfilerLoadReport", true);

    final String key;
    private final String property;
    final boolean defaultEnabled;

    LaunchOptimization(String setting, String property, boolean defaultEnabled) {
        this.key = "JVM_" + setting;
        this.property = "pzo." + property;
        this.defaultEnabled = defaultEnabled;
    }

    static boolean save(String key, boolean enabled) {
        for (LaunchOptimization option : values()) {
            if (option.key.equals(key)) {
                PZOConfig.setLaunchOptimization(option, enabled);
                return true;
            }
        }
        return false;
    }

    static void capture() {
        // Resolve the launch choices before any transformer can define a target class.
        Active.ENABLED.size();
    }

    boolean enabled() {
        return Active.ENABLED.contains(this);
    }

    private static final class Active {
        private static final EnumSet<LaunchOptimization> ENABLED = resolve();

        private static EnumSet<LaunchOptimization> resolve() {
            var enabled = EnumSet.noneOf(LaunchOptimization.class);
            for (LaunchOptimization option : values()) {
                String override = System.getProperty(option.property);
                boolean active = override == null ? PZOConfig.launchOptimization(option)
                    : Boolean.parseBoolean(override) != option.defaultEnabled;
                if (active) enabled.add(option);
            }
            return enabled;
        }
    }
}
