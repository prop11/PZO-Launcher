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
    ANIMAL_LOS_INDEX("AnimalLosIndex", "animalLosIndex", false),
    CHUNK_COVERAGE_MASK("ChunkCoverageMask", "chunkCoverageMask", false),
    FAR_CHUNK_TARGETS("FarChunkTargets", "farChunkTargets", false),
    FIXED_SIMULATION("FixedSimulation", "fixedSimulation", false),
    TRANSLUCENT_TILE_RECORDER("TranslucentTileRecorder", "translucentTileRecorder", false),
    TRANSLUCENT_TILE_RECORD_SERIAL("TranslucentTileRecordSerial", "translucentTileRecordSerial", false),
    TEXTURE_FILTER_CACHE("TextureFilterCache", "textureFilterCache", false),
    FSR_TRACKED_FRAMEBUFFER("FsrTrackedFramebuffer", "fsrTrackedFramebuffer", false),
    SHARE_ANIMATION_KEYFRAMES("ShareAnimationKeyframes", "shareAnimationKeyframes", false),
    INDEXED_ENTITY_BUCKETS("IndexedEntityBuckets", "indexedEntityBuckets", false),
    TEXTURE_PACK_CACHE("TexturePackCache", "texturePackCache", false),
    DEPTH_MAP_FAST("DepthMapCache", "depthMapCache", false),
    MOD_LUA_PERFORMANCE("ModLuaPerformance", "modLuaPerformance", true, true),
    // The profiler's loading report times every Lua file and handler until the game starts (LuaCost)
    PROFILER_LOAD_REPORT("ProfilerLoadReport", "disableProfilerLoadReport", true);

    final String key;
    private final String property;
    final boolean defaultEnabled;
    private final boolean propertyEnables;

    LaunchOptimization(String setting, String property, boolean defaultEnabled) {
        this(setting, property, defaultEnabled, !defaultEnabled);
    }

    LaunchOptimization(String setting, String property, boolean defaultEnabled, boolean propertyEnables) {
        this.key = "JVM_" + setting;
        this.property = "pzo." + property;
        this.defaultEnabled = defaultEnabled;
        this.propertyEnables = propertyEnables;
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
                    : Boolean.parseBoolean(override) == option.propertyEnables;
                if (active) enabled.add(option);
            }
            return enabled;
        }
    }
}
