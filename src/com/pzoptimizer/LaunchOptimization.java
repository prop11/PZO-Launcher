package com.pzoptimizer;

import java.util.EnumSet;

enum LaunchOptimization {
    AMBIENT_ZONE_SCAN("AmbientZoneScan", "disableAmbientZoneScan", true),
    ASSET_PIXEL_DECODE("AssetPixelDecode", "disableAssetPixelDecode", true),
    ZOMBIE_MODEL_BATCH("ZombieModelBatch", "zombieModelBatch", true, true),
    ZOMBIE_FRAME_PALETTE("ZombieFramePalette", "zombieFramePalette", false),
    RESIDENT_PUDDLES("ResidentPuddles", "residentPuddles", false),
    HALF_RESOLUTION_FOG("HalfResolutionFog", "halfResolutionFog", false),
    // Takes over from HalfResolutionFog when both are on
    ONE_PASS_FOG("OnePassFog", "onePassFog", false),
    ATLAS_SPRITE_BATCH("AtlasSpriteBatch", "atlasSpriteBatch", false),
    PLAYER_SIGHT_BATCH("PlayerSightBatch", "playerSightBatch", false),
    RETAINED_PANEL_DRAW("RetainedPanelDraw", "retainedPanelDraw", false),
    BLOOD_TEXTURE_APPEND("BloodTextureAppend", "bloodTextureAppend", false),
    ANIMAL_LOS_INDEX("AnimalLosIndex", "animalLosIndex", false),
    CHUNK_COVERAGE_MASK("ChunkCoverageMask", "chunkCoverageMask", false),
    FAR_CHUNK_TARGETS("FarChunkTargets", "farChunkTargets", false),
    FIXED_SIMULATION("FixedSimulation", "fixedSimulation", true, true),
    DRAW_PLAN("DrawPlan", "drawPlan", false),
    CHAR_DRAW_PREP("CharDrawPrep", "charDrawPrep", false),
    BONE_INDEX_LOOKUP("BoneIndexLookup", "boneIndexLookup", false),
    SHADER_VECTOR_LOOKUP("ShaderVectorLookup", "shaderVectorLookup", false),
    ECS_COMPONENT_LOOKUP("EcsComponentLookup", "ecsComponentLookup", false),
    LIGHT_MEMO("LightMemo", "lightMemo", false),
    SIGHT_MEMO("SightMemo", "sightMemo", false),
    TEXTURE_FILTER_CACHE("TextureFilterCache", "textureFilterCache", false),
    FSR_TRACKED_FRAMEBUFFER("FsrTrackedFramebuffer", "fsrTrackedFramebuffer", false),
    SHARE_ANIMATION_KEYFRAMES("ShareAnimationKeyframes", "shareAnimationKeyframes", false),
    INDEXED_ENTITY_BUCKETS("IndexedEntityBuckets", "indexedEntityBuckets", false),
    TEXTURE_PACK_CACHE("TexturePackCache", "texturePackCache", false),
    DEPTH_MAP_FAST("DepthMapCache", "depthMapCache", false),
    ZOMBIE_GROUP_TICK("ZombieGroupTick", "zombieGroupTick", false),
    PARALLEL_CHUNK_RECALC("ParallelChunkRecalc", "parallelChunkRecalc", false),
    ZOOM_EASE("ZoomEase", "zoomEase", false),
    FMOD_ASYNC("FmodAsync", "fmodAsync", false),
    ANIM_SETS_AT_BOOT("AnimSetsAtBoot", "animSetsAtBoot", false),
    ITEM_PARAM_SWITCH("ItemParamSwitch", "itemParamSwitch", false),
    SKIP_LOGOS("SkipLogos", "skipLogos", false),
    NO_LOAD_FADE("NoLoadFade", "noLoadFade", false),
    NO_INTRO_WAIT("NoIntroWait", "noIntroWait", false),
    OFFSCREEN_ZOMBIE_TIER("OffscreenZombieTier", "offscreenZombieTier", false),
    ZOMBIE_BAKED_POSE("ZombieBakedPose", "zombieBakedPose", false),
    LUA_NUMERIC_TIER("LuaNumericTier", "luaNumericTier", false),
    ZOMBIE_ANIMATION_LOD("ZombieAnimationLod", "zombieAnimationLod", false),
    ZOMBIE_IMPOSTORS("ZombieImpostors", "zombieImpostors", false),
    SPRITE_QUAD_WRITER("SpriteQuadWriter", "spriteQuadWriter", false),
    AHRI_RENDERER("AhriRenderer", "ahriRenderer", true, true),
    SPRITE_OPENGL_BACKEND("SpriteOpenGLBackend", "spriteOpenGLBackend", false),
    CHUNK_OPENGL_BACKEND("ChunkOpenGLBackend", "chunkOpenGLBackend", false),
    AHRI_VBO_SUBMISSION("AhriVboSubmission", "ahriVboSubmission", false),
    AHRI_SPRITE_PACKING("AhriSpritePacking", "ahriSpritePacking", false),
    AHRI_SHADER_UNIFORMS("AhriShaderUniforms", "ahriShaderUniforms", false),
    AHRI_OPAQUE_MODELS("AhriOpaqueModels", "ahriOpaqueModels", false),
    AHRI_TREE_BATCHING("AhriTreeBatching", "ahriTreeBatching", false),
    AHRI_SHADOW_BATCHING("AhriShadowBatching", "ahriShadowBatching", false),
    AHRI_VISPOLY("AhriVisPoly", "ahriVisPoly", false),
    AHRI_SPRITE_SHADER("AhriSpriteShader", "ahriSpriteShader", false),
    AHRI_GAME("AhriGame", "ahriGame", false),
    // World image and UI kept apart until the swap, which frame generation turns on by itself. Launch property only
    AHRI_COMPOSITION("AhriComposition", "ahriComposition", false),
    // A row on the Ahri card. Early testers can still have the old JVM_AhriFrameGeneration saved as on, so the key is new
    AHRI_FRAME_GENERATION("AhriFrameGen", "ahriFrameGeneration", false),
    // Written into ProjectZomboid64.json for the next launch, only on Java 25 or newer (JvmRuntime)
    COMPACT_HEADERS("CompactHeaders", "compactHeaders", false),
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
                boolean before = PZOConfig.launchOptimization(option);
                PZOConfig.setLaunchOptimization(option, enabled);
                // A JVM flag: rewrite the launch file now so the next launch has it
                if (option == COMPACT_HEADERS && before != enabled) ZomboidConfigMigrator.checkAndMigrateCurrentInstallation(null);
                return true;
            }
        }
        return false;
    }

    static boolean bakedPosesEnabled() {
        return ZOMBIE_FRAME_PALETTE.enabled() && ZOMBIE_BAKED_POSE.enabled();
    }

    static void capture() {
        // Resolve the launch choices before any transformer can define a target class.
        Active.ENABLED.size();
    }

    boolean enabled() {
        return Active.ENABLED.contains(this);
    }

    private boolean ahriRendererPass() {
        return switch (this) {
            case SPRITE_OPENGL_BACKEND, CHUNK_OPENGL_BACKEND, AHRI_VBO_SUBMISSION, AHRI_SPRITE_PACKING,
                 AHRI_SHADER_UNIFORMS, AHRI_OPAQUE_MODELS, AHRI_TREE_BATCHING, AHRI_SHADOW_BATCHING, AHRI_VISPOLY, AHRI_SPRITE_SHADER -> true;
            default -> false;
        };
    }

    private boolean frameGeneration() {
        return this == AHRI_COMPOSITION || this == AHRI_FRAME_GENERATION;
    }

    // Ahri Game's launch options with no card of their own: same result, less work
    private boolean followsAhriGame() {
        return switch (this) {
            case PLAYER_SIGHT_BATCH, ANIMAL_LOS_INDEX, DRAW_PLAN, CHAR_DRAW_PREP, BONE_INDEX_LOOKUP, ECS_COMPONENT_LOOKUP,
                 LIGHT_MEMO, SIGHT_MEMO -> true;
            default -> false;
        };
    }

    // A player can notice these, so they keep their card and it needs Ahri
    private boolean needsAhriGame() {
        return switch (this) {
            case FIXED_SIMULATION, OFFSCREEN_ZOMBIE_TIER, ZOMBIE_ANIMATION_LOD -> true;
            default -> false;
        };
    }

    private boolean active(boolean saved) {
        String override = System.getProperty(property);
        return override == null ? saved : Boolean.parseBoolean(override) == propertyEnables;
    }

    private static final class Active {
        private static final EnumSet<LaunchOptimization> ENABLED = resolve();

        private static EnumSet<LaunchOptimization> resolve() {
            var enabled = EnumSet.noneOf(LaunchOptimization.class);
            // The slowdown check's second launch measures PZO without Ahri, whatever the card says
            boolean ahri = !SlowCheckState.ahriOffLaunch() && AHRI_RENDERER.active(PZOConfig.launchOptimization(AHRI_RENDERER));
            boolean draw = ahri && !AhriCrashGuard.holds();
            boolean game = AHRI_GAME.active(ahri && !AhriCrashGuard.isGameHeld());
            for (LaunchOptimization option : values()) {
                // The Ahri card alone turns its passes on or off; only a launch property overrides one for testing
                boolean saved = option == AHRI_RENDERER ? ahri : option == AHRI_GAME ? game
                    : option == AHRI_COMPOSITION ? false : option.ahriRendererPass() ? draw : option.followsAhriGame() ? game
                    : PZOConfig.launchOptimization(option) && (game || !option.needsAhriGame());
                if (option.active(saved) && (draw || !option.frameGeneration())) enabled.add(option);
            }
            AhriCrashGuard.drawing(enabled.stream().anyMatch(LaunchOptimization::ahriRendererPass));
            return enabled;
        }
    }
}
