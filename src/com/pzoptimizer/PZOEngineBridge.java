package com.pzoptimizer;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/** Exposes PZO's status, diagnostics and options to Lua through LuaManager.env. */
public class PZOEngineBridge {

    private static volatile boolean initialized = false;
    // LuaManager.init() builds a fresh env on every Lua reload, which drops the PZOEngine globals
    private static volatile Object boundEnv = null;
    // Lua state that has the globals but not yet the main menu Lua (bound from the LuaManager.init hook)
    private static volatile Object globalsEnv = null;
    private static volatile int cachedRamGb = 0;
    // Lua pushes every option again on each reload and options apply, so I only log a value when it changes
    private static final java.util.Map<String, Object> loggedOptions = new java.util.concurrent.ConcurrentHashMap<>();

    private static void logOptionIfChanged(String kind, String key, Object value) {
        if (!value.equals(loggedOptions.put(key, value))) {
            PZOLogger.info("[PZO Bridge] " + kind + ": " + key + " = " + value);
        }
    }

    public static boolean isEnginePresent() {
        return true;
    }

    public static boolean isActive() {
        return true;
    }

    /** The FPS limit the game runs at, frame generation's included. 0 for none. */
    public static int getFrameLimit() {
        return AhriFrameCap.unlimited() ? 0 : AhriFrameCap.lockFps();
    }

    public static boolean isWindowActive() {
        try {
            Class<?> displayCls = Class.forName("org.lwjglx.opengl.Display");
            Method isActiveMethod = displayCls.getMethod("isActive");
            return (boolean) isActiveMethod.invoke(null);
        } catch (Throwable t1) {
            try {
                Class<?> displayCls = Class.forName("org.lwjgl.opengl.Display");
                Method isActiveMethod = displayCls.getMethod("isActive");
                return (boolean) isActiveMethod.invoke(null);
            } catch (Throwable ignored) {}
        }
        return true;
    }

    public static int getOptimizedRAM() {
        if (cachedRamGb <= 0) {
            long maxMemMB = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            cachedRamGb = Math.max(2, (int) Math.round(maxMemMB / 1024.0));
        }
        return cachedRamGb;
    }

    public static String getVersion() {
        return UpdateChecker.CURRENT_VERSION;
    }

    public static String getChannel() {
        return PZOConfig.isBetaOptIn() ? "Unstable / Beta" : "Stable";
    }

    public static boolean isG1GC() {
        return true;
    }

    public static boolean isZomdroid() {
        return EngineGLStateGovernor.isMobileGLEnvironment();
    }

    public static boolean isNativeGovernorActive() {
        return PZONative.hasOsAccess();
    }

    public static int getPerformanceCores() {
        return PZONative.performanceCores();
    }

    public static double getTimerResolutionMs() {
        return PZONative.timerResolution100ns() / 10000.0;
    }

    public static boolean isAVX2Active() {
        return PZONative.hasAvx2();
    }

    public static boolean isAVX2SpatialActive() {
        return PZONative.isLoaded() && PZONative.isAVX2Supported();
    }

    public static boolean isMultiCoreActive() {
        return com.pzoptimizer.multicore.PZOMultiCoreEngine.isMultiCoreActive();
    }

    public static int getMultiCoreWorkers() {
        return com.pzoptimizer.multicore.PZOMultiCoreEngine.getWorkerCount();
    }

    public static int getDetectedMonitorHz() {
        return VRRDisplayGovernor.getDetectedHz();
    }

    public static int getTargetVRRCap() {
        return VRRDisplayGovernor.getTargetFrameCap();
    }

    public static long getFramesUpscaled() {
        return WorldUpscalerGovernor.framesUpscaled.get();
    }

    public static long getPackPagesScanned() {
        return PackPageScanner.pagesScanned.get();
    }

    public static long getPackBytesScanned() {
        return PackPageScanner.bytesScanned.get();
    }

    public static boolean isBetaOptIn() {
        return PZOConfig.isBetaOptIn();
    }

    public static void setBetaOptIn(boolean optIn) {
        PZOConfig.setBetaOptIn(optIn);
    }

    public static boolean isMultithreadingNoticeAcknowledged() {
        return PZOConfig.isMultithreadingNoticeAcknowledged();
    }

    public static boolean isWorldUpscalerActive() {
        return WorldUpscalerGovernor.isActive();
    }

    public static double getWorldUpscalerRenderScale() {
        return WorldUpscalerGovernor.getRenderScale();
    }

    public static double getWorldUpscalerSharpness() {
        return WorldUpscalerGovernor.getSharpness();
    }

    public static boolean isViewpointStanddownActive() {
        return ViewpointStanddownGovernor.isStanddownActive();
    }

    public static boolean isViewpointDetected() {
        return ViewpointStanddownGovernor.isViewpointDetected();
    }

    public static String getViewpointStanddownMode() {
        return ViewpointStanddownGovernor.getStanddownModeString();
    }

    public static void setViewpointStanddownMode(String mode) {
        ViewpointStanddownGovernor.setStanddownMode(mode);
    }

    public static void toggleViewpointStanddown() {
        ViewpointStanddownGovernor.toggleStanddown();
    }

    public static void acknowledgeMultithreadingNotice() {
        PZOConfig.setMultithreadingNoticeAcknowledged(true);
    }

    public static void openWorkshopPage() {
        PZOEntrypoint.openBrowser("https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250");
    }

    public static void openGithubPage() {
        PZOEntrypoint.openBrowser("https://github.com/prop11/PZO-Launcher/issues");
    }

    public static void openBrowser(String url) {
        PZOEntrypoint.openBrowser(url);
    }

    public static void purgeRAM() {
        try {
            System.gc();
            PZOLogger.info("[PZO Bridge] Triggered JVM RAM Purge (System.gc)");
        } catch (Throwable ignored) {}
    }

    public static long getHotSaveCallsThrottled() {
        return HotSaveGovernor.hotSavesSkipped.get();
    }

    public static long getChunkHandoffRecalcsSkipped() {
        return ChunkHandoffRecalcGovernor.getCleanSquaresSkipped();
    }

    public static long getLookupMemoHits() {
        return LookupMemoGovernor.memoHits.sum();
    }

    public static long getPropIdCacheHits() {
        return PropIdCacheGovernor.isSnapshotReady() ? 1L : 0L;
    }

    public static long getRagdollFastFalseReturns() {
        return RagdollGateGovernor.getFastPathChecksSaved();
    }

    public static long getAnimalLosChecksSkipped() {
        return AnimalLosSkipGovernor.getAnimalWalksSkipped();
    }

    public static long getWorkerRandDraws() {
        return WorkerRandGovernor.workerLockFreeDraws.sum();
    }

    public static long getBodyAtlasSpritesPrewarmed() {
        return BodyAtlasPrewarmGovernor.spritesPrewarmed.get();
    }

    public static long getGcSlackNudges() {
        return GcSlackGovernor.slackCollectionsScheduled.get();
    }

    public static boolean isWorldUpscalerDynamicScaleActive() {
        return WorldUpscalerGovernor.isDynamicScaleActive();
    }

    public static void setWorldUpscalerDynamicScaleActive(boolean val) {
        WorldUpscalerGovernor.setDynamicScaleActive(val);
    }

    public static void setJvmOption(String key, boolean value) {
        try {
            if (LaunchOptimization.save(key, value)) {
                logOptionIfChanged("setJvmOption", key, value);
                return;
            }
            value = AhriGame.decide(key, value);
            String heldBy = value ? ModApi.standdownOf(key) : null;
            if (heldBy != null) {
                value = false;
                PZOLogger.info("[PZO Bridge] " + key + " held off for " + heldBy);
            }
            if (value && BenchmarkHarness.heldOff.contains(key)) {
                value = false;
                PZOLogger.info("[PZO Bridge] " + key + " held off for the benchmark run");
            }
            if (value && BenchmarkHarness.new18ForcedOff && BenchmarkHarness.NEW_18_KEYS.contains(key)) {
                value = false;
                PZOLogger.info("[PZO Bridge] " + key + " held off for the benchmark run (new18=0)");
            }
            if ("JVM_GLStateOptimizer".equals(key)) {
                GLStateOptimizer.setEnabled(value);
            } else if ("JVM_StreamBufferBoost".equals(key)) {
                ChunkBufferPool.setEnabled(value);
            } else if ("Horde_CullDistantAttachments".equals(key)) {
                AttachmentCull.active = value;
            } else if ("Horde_AudioConcurrencyLimit".equals(key)) {
                ZombieVoiceLimit.active = value;
            } else if ("JVM_BytecodeBloodCap".equals(key)) {
                PZOptimAgent.setBytecodeBloodCap(value);
            } else if ("Mod_PacedEventRate".equals(key) || "JVM_ModPacedEventRate".equals(key)) {
                LuaEventPatches.modPaced = value;
            } else if ("Mod_ZombieScriptLOD".equals(key) || "JVM_ModZombieScriptLOD".equals(key)) {
                LuaEventPatches.zombieLod = value;
            } else if ("Mod_SpreadMapLoadScripts".equals(key)) {
                MapLoadScriptPacer.active = value;
            } else if ("Mod_SpreadTimedEvents".equals(key)) {
                LuaEventPatches.timedSpread = value;
            } else if ("JVM_VRRDisplayGovernor".equals(key)) {
                VRRDisplayGovernor.setActive(value);
            } else if ("JVM_WorldUpscaler".equals(key)) {
                WorldUpscalerGovernor.setActive(value);
            } else if ("JVM_FSREnabled".equals(key)) {
                WorldUpscalerGovernor.setUserEnabled(value);
            } else if ("JVM_FSRDynamic".equals(key)) {
                WorldUpscalerGovernor.setDynamicScaleActive(value);
            } else if ("JVM_WorldUpscalerDynamic".equals(key)) {
                WorldUpscalerGovernor.setDynamicScaleActive(value);
            } else if ("JVM_PackPageScan".equals(key)) {
                PackPageScanner.setActive(value);
            } else if ("JVM_VehicleAnimSkip".equals(key)) {
                VehicleAnimSkipGovernor.setActive(value);
            } else if ("JVM_VehicleLosCull".equals(key)) {
                VehicleLosGovernor.setActive(value);
            } else if ("JVM_SpottedListHash".equals(key)) {
                SpottedListGovernor.setActive(value);
            } else if ("JVM_UnseenZombieSimCap".equals(key) || "JVM_HordeHibernation".equals(key)) {
                UnseenZombieSimGovernor.setActive(value);
            } else if ("JVM_TextureDownscaleOffload".equals(key) || "JVM_AsyncModelCompile".equals(key)) {
                TextureDownscaleGovernor.setActive(value);
            } else if ("JVM_BurnLoopGuard".equals(key)) {
                BurnLoopGuard.setActive(value);
            } else if ("JVM_LuaTableFastGet".equals(key)) {
                GameThreadPatches.luaFastGet = value;
            } else if ("JVM_WorldSoundChunkClamp".equals(key)) {
                GameThreadPatches.soundClamp = value;
            } else if ("JVM_LightSwitchPowerCache".equals(key)) {
                GameThreadPatches.lightSwitchCache = value;
            } else if ("JVM_ChunkHandoffPacer".equals(key)) {
                GameThreadPatches.handoffPacer = value;
            } else if ("JVM_EcsClassCache".equals(key)) {
                GameThreadPatches.ecsClassCache = value;
            } else if ("JVM_ProfilerThreadCheck".equals(key)) {
                GameThreadPatches.profilerThreadCheck = value;
            } else if ("JVM_StateMachineCache".equals(key)) {
                GameThreadPatches.stateMachineCache = value;
            } else if ("JVM_BoneMapCache".equals(key)) {
                BoneMapCache.active = value;
            } else if ("JVM_LampLightCheck".equals(key)) {
                LampLightCheck.active = value;
            } else if ("JVM_MapCellCheck".equals(key)) {
                MapCellCheck.active = value;
            } else if ("JVM_BoneBatch".equals(key)) {
                BoneBatch.setActive(value);
            } else if ("JVM_LuaEventFastPath".equals(key)) {
                LuaEventPatches.active = value;
            } else if ("JVM_ScriptLookupCache".equals(key)) {
                ScriptLookupCache.active = value;
                ScriptLookupCache.invalidate();
            } else if ("JVM_FliesSoundFix".equals(key)) {
                FliesSoundFix.active = value;
            } else if ("JVM_ChunkMipLimit".equals(key)) {
                ChunkMipLimit.active = value;
            } else if ("JVM_TranslucentSpriteLod".equals(key)) {
                FoliageLod.spritesActive = value;
            } else if ("JVM_TranslucentNearBake".equals(key)) {
                FoliageLod.setNearSprites(value);
            } else if ("JVM_FogWalkSkip".equals(key)) {
                FogWalkSkip.active = value;
            } else if ("JVM_FirstBakeBudget".equals(key)) {
                FirstBakeBudget.active = value;
            } else if ("JVM_CutawayVisitTrim".equals(key)) {
                CutawayVisitTrim.active = value;
            } else if ("JVM_CollapseMemo".equals(key)) {
                CollapseMemo.setActive(value);
            } else if ("JVM_LightInfoOnce".equals(key)) {
                LightInfoOnce.active = value;
            } else if ("JVM_TreeBake".equals(key)) {
                TreeBake.setActive(value);
            } else if ("JVM_ProfilerSampling".equals(key)) {
                LiveProfiler.samplingInRecordings = value;
            } else if ("JVM_ProfilerBlackBox".equals(key)) {
                BlackBox.setOn(value);
            } else if ("JVM_FoliageLod".equals(key) || "GFX_ForestCanopyCull".equals(key)) {
                FoliageLod.active = value;
            } else if ("JVM_DirectionVectorFix".equals(key)) {
                DirectionVectorFix.active = value;
            } else if ("JVM_SkinPrecompute".equals(key)) {
                BoneBatch.skinPrecompute = value;
            } else if ("JVM_MatrixCheck".equals(key)) {
                MatrixCheck.active = value;
            } else if ("JVM_PaletteBulkCopy".equals(key)) {
                PaletteBuffers.active = value;
            } else if ("JVM_TranslucentSort".equals(key)) {
                TranslucentSort.active = value;
            } else if ("JVM_WeatherTiles".equals(key)) {
                WeatherTileBatcher.setActive(value);
            } else if ("JVM_RainSplashGovernor".equals(key)) {
                RainSplashGovernor.active = value;
            } else if ("JVM_WeatherParticleGovernor".equals(key)) {
                WeatherParticleGovernor.active = value;
            } else if ("JVM_ActionReadParallel".equals(key)) {
                ActionParallel.setActive(value);
            } else if ("JVM_DistantAnimSkip".equals(key)) {
                AnimSkipExempt.setStronger(value);
            } else if ("JVM_AnimConditionMemo".equals(key)) {
                AnimConditionMemo.active = value && !BenchmarkHarness.animMemoForcedOff;
            } else if ("JVM_ChunkBakeBudget".equals(key) || "Combat_BurstSmoother".equals(key)) {
                ChunkBakeBudget.setActive(value);
            } else if ("JVM_PuddleEarlyDepth".equals(key)) {
                ShaderEarlyDepth.setActive(value);
            } else if ("JVM_HotSaveGovernor".equals(key)) {
                HotSaveGovernor.setActive(value);
            } else if ("JVM_ChunkHandoffRecalc".equals(key)) {
                ChunkHandoffRecalcGovernor.setActive(value);
            } else if ("JVM_LookupMemo".equals(key)) {
                LookupMemoGovernor.setActive(value);
            } else if ("JVM_PropIdCache".equals(key)) {
                PropIdCacheGovernor.setActive(value);
            } else if ("JVM_RagdollGate".equals(key)) {
                RagdollGateGovernor.setActive(value);
            } else if ("JVM_AnimalLosSkip".equals(key)) {
                AnimalLosSkipGovernor.setActive(value);
            } else if ("JVM_WorkerRand".equals(key)) {
                WorkerRandGovernor.setActive(value);
            } else if ("JVM_BodyAtlasPrewarm".equals(key)) {
                BodyAtlasPrewarmGovernor.setActive(value);
            } else if ("JVM_GcSlackGovernor".equals(key) || "JVM_ZeroStutterGC".equals(key)) {
                GcSlackGovernor.setActive(value);
            } else if ("JVM_EngineFramePacer".equals(key)) {
                EngineFramePacer.setEnabled(value);
            } else if ("JVM_PathfindBudget".equals(key)) {
                PathfindGovernor.setBudgetActive(value);
            } else if ("JVM_PathfindSquareMerge".equals(key)) {
                PathfindGovernor.setSquareMerge(value);
            } else if ("JVM_PathfindVehicleThrottle".equals(key)) {
                PathfindGovernor.setVehicleThrottle(value);
            } else if ("JVM_PathfindNativeAStar".equals(key)) {
                PathfindGovernor.setNativeAStar(value);
            } else if ("JVM_LoadJavaMods".equals(key)) {
                PZOConfig.setJavaModsEnabled(value);
            } else if ("JVM_BloodCapPerTile".equals(key)) {
                BloodCapGovernor.setCapEnabled(value);
            } else if (BenchmarkHarness.upkeepForcedOff && ("JVM_SilentZombieAudio".equals(key) || "JVM_CrowdEdgeMemo".equals(key)
                    || "JVM_ZombieArrivalPacing".equals(key) || "JVM_ZombieTravelStats".equals(key) || "JVM_FarThumpCadence".equals(key)
                    || "JVM_NoiseSweep".equals(key))) {
                PZOLogger.info("[PZO Bridge] " + key + " held off for the benchmark run (upkeep=0)");
            } else if ("JVM_SilentZombieAudio".equals(key)) {
                SilentZombieAudio.active = value;
            } else if ("JVM_CrowdEdgeMemo".equals(key)) {
                CrowdEdgeMemo.active = value;
            } else if ("JVM_ZombieArrivalPacing".equals(key)) {
                ZombieArrivalQueue.active = value;
            } else if ("JVM_KnownMissingTextures".equals(key)) {
                KnownMissingTextures.active = value;
            } else if ("JVM_FastRelativePaths".equals(key)) {
                RelativePathFast.active = value;
            } else if ("JVM_IdleZombieTier".equals(key)) {
                UnseenZombieSimGovernor.idleTier = value;
            } else if ("JVM_HiddenZombiePoses".equals(key)) {
                HiddenZombiePoses.active = value;
            } else if ("JVM_ModDrawLists".equals(key)) {
                ModDrawLists.active = value;
            } else if ("JVM_ZombieOutfitsAhead".equals(key)) {
                ZombieOutfitsAhead.active = value;
            } else if ("JVM_ZombieTravelStats".equals(key)) {
                ZombieTravelTally.active = value;
                if (!value) ZombieTravelTally.flush();
            } else if ("JVM_FarThumpCadence".equals(key)) {
                FarThumpCadence.active = value;
            } else if ("JVM_NoiseSweep".equals(key)) {
                NoiseListSweep.active = value;
            } else if (BenchmarkHarness.rebakeFixesForcedOff && ("JVM_RoomIdCheckSkip".equals(key) || "JVM_CutawayRebakeFilter".equals(key)
                    || "JVM_OcclusionReuse".equals(key))) {
                PZOLogger.info("[PZO Bridge] " + key + " held off for the benchmark run (rebake=0)");
            } else if ("JVM_RoomIdCheckSkip".equals(key)) {
                RoomIdCheckSkip.active = value;
            } else if ("JVM_CutawayRebakeFilter".equals(key)) {
                CutawayRebakeFilter.active = value;
            } else if ("JVM_OcclusionReuse".equals(key)) {
                OcclusionReuse.setActive(value);
            } else if ("JVM_UsingPlayerTrack".equals(key)) {
                UsingPlayerTracker.active = value;
            } else if (BenchmarkHarness.puddleFixesForcedOff && ("JVM_PuddleFrameCache".equals(key) || "JVM_PuddleRedrawFilter".equals(key)
                    || "JVM_PuddleRedrawPacing".equals(key))) {
                PZOLogger.info("[PZO Bridge] " + key + " held off for the benchmark run (puddles=0)");
            } else if ("JVM_PuddleFrameCache".equals(key)) {
                PuddleFrameCache.active = value;
            } else if ("JVM_PuddleWorkers".equals(key)) {
                PuddleFrameCache.useWorkers = value && !BenchmarkHarness.puddleWorkersForcedOff;
            } else if ("JVM_PuddleRedrawFilter".equals(key)) {
                PuddleRedraw.filterActive = value;
            } else if ("JVM_PuddleRedrawPacing".equals(key)) {
                PuddleRedraw.setPacing(value);
            } else if ("JVM_ModelLoadFixes".equals(key)) {
                ModelLoadFixes.active = value;
            } else if ("JVM_ThreadLocalFastPath".equals(key)) {
                ThreadLocalFastPath.active = value;
            } else if ("JVM_LuaCompiler".equals(key)) {
                // Not JVM_LuaJit: 1.9 shipped that one on, and players' saved files still say true
                Boolean forced = BenchmarkHarness.luaJitForced;
                LuaJit.active = forced != null ? forced : value;
            } else if ("JVM_FastJavaCalls".equals(key)) {
                FastJavaCalls.active = value;
            } else if ("JVM_LuaMethodCache".equals(key)) {
                Boolean forced = BenchmarkHarness.methodCacheForced;
                LuaLookupCache.active = forced != null ? forced : value;
            } else if ("JVM_LuaInlineCache".equals(key)) {
                Boolean forced = BenchmarkHarness.luaInlineForced;
                LuaInlineCache.active = forced != null ? forced : value;
            } else if ("JVM_LuaDirectCalls".equals(key)) {
                Boolean forced = BenchmarkHarness.luaDirectForced;
                LuaJit.directCalls = forced != null ? forced : value;
            } else if ("JVM_ChunkTextureKeep".equals(key)) {
                ChunkTextureKeep.active = value;
            } else if ("JVM_LuaCompileCache".equals(key)) {
                // Lua files load before the Lua settings do, so this lives in pzo_config.json for next launch
                PZOConfig.setLuaCompileCacheEnabled(value);
            } else if ("JVM_RemoteCompatList".equals(key)) {
                RemoteCompatList.setEnabled(value);
            } else if ("JVM_FastLoad".equals(key)) {
                PZOConfig.setFastLoadEnabled(value);
            } else if ("JVM_LaptopFastGpu".equals(key)) {
                GpuPreference.setActive(value);
            } else if ("JVM_PersistentSpriteVbo".equals(key)) {
                // The ring already exists by now, so this is for the next launch
                PZOConfig.setPersistentSpriteVboEnabled(value);
            } else if ("JVM_TextureHandoff".equals(key)) {
                TextureHandoff.active = value;
                PZOConfig.setTextureHandoffEnabled(value);
            } else if ("JVM_DepthMapParallel".equals(key)) {
                DepthMapParallel.active = value;
                PZOConfig.setDepthMapParallelEnabled(value);
            } else if ("JVM_AnimImportCache".equals(key)) {
                // Animations import at boot, before the Lua settings arrive, so this is for next launch
                PZOConfig.setAnimImportCacheEnabled(value);
            } else if ("JVM_ShaderCache".equals(key)) {
                // The main menu's shaders compile before the Lua settings arrive, so turning it on waits for next launch
                ShaderCache.active = value && ShaderCache.active;
                PZOConfig.setShaderCacheEnabled(value);
            } else if ("JVM_ModelShadersAhead".equals(key)) {
                ModelShadersAhead.active = value;
            } else if ("JVM_FishNoiseCache".equals(key)) {
                FishNoiseCache.active = value;
            } else if ("JVM_CullScoreMemo".equals(key)) {
                CullScoreMemo.active = value;
            } else if ("JVM_HotPathTrims".equals(key)) {
                HotPathTrims.active = value;
            } else if ("JVM_ShaderWarmup".equals(key)) {
                ShaderWarmup.active = value;
            } else if ("JVM_SoundFilesAhead".equals(key)) {
                SoundFilesAhead.active = value;
            } else if ("JVM_LootRollPacer".equals(key)) {
                LootRollPacer.active = value;
            } else if ("JVM_ChunkHeadingOrder".equals(key)) {
                ChunkIngestionPacer.headingOrder = value;
            } else if ("JVM_AnimSetsAhead".equals(key)) {
                AnimSetsAhead.active = value;
            } else if ("JVM_ClassWarmup".equals(key)) {
                ClassWarmup.active = value;
                PZOConfig.setClassWarmupEnabled(value);
            } else if ("JVM_ModPatchTakeover".equals(key)) {
                SharedPatchTakeover.setActive(value);
            }
            logOptionIfChanged("setJvmOption", key, value);
        } catch (Throwable ignored) {}
    }

    public static void setJvmIntOption(String key, int value) {
        try {
            if ("Horde_VoiceLimit".equals(key)) {
                ZombieVoiceLimit.setLimit(value);
            } else if ("JVM_ChunkBudgetMs".equals(key)) {
                ChunkIngestionPacer.setChunkBudgetMs(value);
            } else if ("JVM_PathfindBudgetMs".equals(key)) {
                PathfindGovernor.setBudgetMs(value);
            } else if ("JVM_BloodMaxPerTile".equals(key)) {
                BloodCapGovernor.setMaxPerTile(value);
            } else if ("JVM_FSRScale".equals(key)) {
                WorldUpscalerGovernor.setUserScale(value / 100.0f);
            } else if ("JVM_FSRSharpness".equals(key)) {
                WorldUpscalerGovernor.setSharpness(value / 100.0f);
            } else if ("JVM_TreeBakePauseKmh".equals(key)) {
                if (BenchmarkHarness.benchTreePauseKmh < 0) TreeBake.pauseKmh = Math.max(0, value);
            } else if ("JVM_ChunkLoadDistance".equals(key)) {
                ChunkLoadDistance.setWidth(value);
            } else if ("JVM_CompatMode".equals(key)) {
                PZOConfig.setCompatMode(value == 1 ? "on" : value == 2 ? "off" : "auto");
            } else if ("JVM_AhriSpriteBuffer".equals(key)) {
                PZOConfig.setAhriSpriteBufferKb(value);
            }
            logOptionIfChanged("setJvmIntOption", key, value);
        } catch (Throwable ignored) {}
    }

    public static File getZomboidDir() {
        return ZomboidDir.get();
    }

    public static void openLogsFolder() {
        try {
            File zDir = getZomboidDir();
            if (zDir != null && zDir.exists()) {
                if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN)) {
                    java.awt.Desktop.getDesktop().open(zDir);
                    return;
                }
                String os = System.getProperty("os.name", "").toLowerCase();
                if (os.contains("win")) {
                    Runtime.getRuntime().exec(new String[]{"explorer.exe", zDir.getAbsolutePath()});
                } else if (os.contains("mac")) {
                    Runtime.getRuntime().exec(new String[]{"open", zDir.getAbsolutePath()});
                } else {
                    Runtime.getRuntime().exec(new String[]{"xdg-open", zDir.getAbsolutePath()});
                }
            }
        } catch (Throwable ignored) {}
    }

    public static String getDiagnosticsReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("### Project Zomboid Optimiser - Bug & Crash Diagnostics\n");
        sb.append("- **PZO Engine Version**: ").append(UpdateChecker.CURRENT_VERSION).append("\n");
        sb.append("- **Java Runtime**: ").append(System.getProperty("java.version", "Unknown")).append(" (").append(System.getProperty("os.name", "Unknown")).append(" ").append(System.getProperty("os.arch", "")).append(")\n");
        var heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        sb.append("- **JVM Heap**: ").append(heap.getUsed() >> 20).append(" MiB used, ")
            .append(heap.getCommitted() >> 20).append(" MiB committed, ")
            .append(heap.getMax() >> 20).append(" MiB max\n");
        for (var pool : java.lang.management.ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName()) && pool.getMemoryUsed() >= 0) {
                sb.append("- **JVM Direct Buffers**: ").append(pool.getMemoryUsed() >> 20).append(" MiB\n");
            }
        }
        sb.append("- **CPU Logical Cores**: ").append(Runtime.getRuntime().availableProcessors()).append("\n\n");
        sb.append(EnhancedRenderTelemetry.getTelemetryReport()).append("\n");

        File zDir = getZomboidDir();
        if (zDir != null && zDir.exists()) {
            File pzoLog = new File(zDir, "Lua/pzo_engine.log");
            if (pzoLog.exists()) {
                sb.append("#### `pzo_engine.log`\n```text\n");
                sb.append(readLastLines(pzoLog, 25));
                sb.append("\n```\n\n");
            }
            File consoleTxt = new File(zDir, "console.txt");
            if (consoleTxt.exists()) {
                sb.append("#### `console.txt` (Recent Log Tail & Errors)\n```text\n");
                sb.append(readLastLines(consoleTxt, 50));
                sb.append("\n```\n");
            }
        }
        return sb.toString();
    }

    public static void copyDiagnosticsToClipboard() {
        try {
            String report = getDiagnosticsReport();
            java.awt.datatransfer.StringSelection sel = new java.awt.datatransfer.StringSelection(report);
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(sel, sel);
            PZOLogger.info("[PZO Bridge] Copied system diagnostics and log tails to OS clipboard");
        } catch (Throwable ignored) {}
    }

    private static String readLastLines(File file, int maxLines) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            long pos = Math.max(0, fileLen - 16384);
            raf.seek(pos);
            byte[] bytes = new byte[(int) (fileLen - pos)];
            raf.readFully(bytes);
            String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = text.split("\r?\n");
            if (lines.length <= maxLines) {
                return text.trim();
            }
            StringBuilder sb = new StringBuilder();
            for (int i = lines.length - maxLines; i < lines.length; i++) {
                sb.append(lines[i]).append("\n");
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "[Log read notice: " + t.getMessage() + "]";
        }
    }

    /** Waits for zombie.Lua.LuaManager to initialize, then binds the PZO globals. */
    // Lua functions that failed to attach on the last bind; each one is attached on its own so one failure costs only
    // that function, and the list goes to Lua as PZOEngine.bindFailures for bug reports
    private static final java.util.List<String> bindFailures = new java.util.ArrayList<>();

    // Lua can use these as table keys, and a null from hashCode throws when Java unboxes it
    private static Object newLuaFunction(ClassLoader loader, Class<?>[] interfaces, java.lang.reflect.InvocationHandler handler) {
        return Proxy.newProxyInstance(loader, interfaces, (proxy, m, mArgs) -> {
            if (m.getDeclaringClass() == Object.class) {
                switch (m.getName()) {
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == mArgs[0];
                    case "toString": return "PZOEngine function";
                    default: return null;
                }
            }
            return handler.invoke(proxy, m, mArgs);
        });
    }

    private static void bindFailed(String names, Throwable t) {
        bindFailures.add(names);
        PZOLogger.warn("[PZO Kahlua Bridge] Could not attach PZOEngine." + names + ": " + t);
    }

    public static synchronized void initialize() {
        if (initialized) return;
        if (!IncompatibleModGuard.cleared(IncompatibleModGuard.clearance())) return;
        initialized = true;

        cachedRamGb = getOptimizedRAM();
        HardwareProbe.start();

        // A server gets the globals from the LuaManager.init hook on its main thread and has no main menu. This thread
        // used to run the menu Lua there after 60 s, in the middle of the server's own Lua (GitHub issue #107).
        if (GameThreadQueue.onServer()) return;

        Thread bridgeHookThread = new Thread(() -> {
            // Backup for the LuaManager.init hook (onLuaEnvCreated). It used to give up after 2.5 minutes, and big
            // modpacks can take longer than that to reach the menu, which left the Lua mod without the engine for the
            // whole session. Now it keeps trying, slower after the first minute.
            for (int i = 0; ; i++) {
                if (serverSeen) return;
                if (boundEnv != null) break;
                try {
                    // Lua's tables aren't thread-safe, so the attempt itself runs on the game thread
                    if (GameThreadQueue.runOnGameThread(PZOEngineBridge::attemptAttach)) break;
                } catch (Throwable ignored) {}

                try {
                    Thread.sleep(i < 30 ? 100 : i < 270 ? 250 : 1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }

            while (true) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    return;
                }
                try {
                    Object env = Class.forName("zombie.Lua.LuaManager").getField("env").get(null);
                    if (env != null && env != boundEnv) {
                        GameThreadQueue.runOnGameThread(PZOEngineBridge::attemptAttach);
                    }
                } catch (Throwable ignored) {}
            }
        });

        bridgeHookThread.setDaemon(true);
        bridgeHookThread.setPriority(Thread.NORM_PRIORITY - 1);
        bridgeHookThread.setName("PZO-Kahlua-Bridge-Hook");
        bridgeHookThread.start();
    }

    private static boolean initHookFailedLogged = false;

    /**
     * After every LuaManager.init (agent hook): binds the globals into the new Lua state right away, on the game
     * thread, before any mod file loads. Waiting for the bridge thread's next poll meant mod files and OnGameStart ran
     * without PZOEngine, so the Lua mod decided the engine wasn't there and didn't send its settings.
     */
    public static void onLuaEnvCreated() {
        if (!initialized) return;
        try {
            // Globals only: the main menu Lua needs the game's own Lua (MainOptions, MainScreen), which isn't loaded
            // yet. The bridge thread sees a new state and does the full attach once loading is done.
            attemptAttach(false);
        } catch (Throwable t) {
            if (!initHookFailedLogged) {
                initHookFailedLogged = true;
                PZOLogger.warn("[PZO Kahlua Bridge] bind on LuaManager.init failed, the bridge thread keeps trying: " + t);
            }
        }
    }

    /** True once the PZO globals are in the current Lua state; for the Lua mod's "check again". */
    public static boolean isBoundToCurrentEnv() {
        try {
            Object env = Class.forName("zombie.Lua.LuaManager").getField("env").get(null);
            return env != null && (env == boundEnv || env == globalsEnv);
        } catch (Throwable t) {
            return false;
        }
    }

    /** One attach attempt. Runs on the game thread (GameThreadQueue) because it writes Lua's tables. */
    private static boolean attemptAttach() throws Exception {
        return attemptAttach(true);
    }

    // A server started some other way than PZO's two launch paths
    private static volatile boolean serverSeen;

    private static boolean attemptAttach(boolean withUi) throws Exception {
        // Never touch Lua from another thread, the game thread might be halfway through loading a mod's file. Without a
        // GameWindow thread this is a server, or a client too early to have any Lua.
        Thread gameThread = (Thread) Class.forName("zombie.GameWindow").getField("gameThread").get(null);
        if (gameThread != null && gameThread != Thread.currentThread()) return false;
        if (gameThread == null && withUi) {
            serverSeen = Class.forName("zombie.network.GameServer").getField("server").getBoolean(null);
            return false;
        }

        Class<?> lmClass = Class.forName("zombie.Lua.LuaManager");

        try {
            Field exposerField = lmClass.getField("exposer");
            Object exposer = exposerField.get(null);
            if (exposer != null) {
                Method exposeClassMethod = exposer.getClass().getMethod("exposeClass", Class.class);
                exposeClassMethod.invoke(exposer, PZOEngineBridge.class);
            }
        } catch (Throwable ignored) {}

        Field envField = lmClass.getField("env");
        Object env = envField.get(null);
        if (env != null && areLuaEventsRegistered(env)) {
            Method rawset = env.getClass().getMethod("rawset", Object.class, Object.class);

            rawset.invoke(env, "PZOEngineActive", Boolean.TRUE);
            rawset.invoke(env, "isPZOEngineActive", Boolean.TRUE);
            rawset.invoke(env, "PZOEngineRAM", cachedRamGb);
            rawset.invoke(env, "PZOEngineVersion", UpdateChecker.CURRENT_VERSION);

            try {
                Field platformField = lmClass.getField("platform");
                Object platform = platformField.get(null);
                if (platform != null) {
                    Method newTable = platform.getClass().getMethod("newTable");
                    Object pzoTable = newTable.invoke(platform);
                    if (pzoTable != null) {
                        Method tableRawset = pzoTable.getClass().getMethod("rawset", Object.class, Object.class);
                        tableRawset.invoke(pzoTable, "active", Boolean.TRUE);
                        tableRawset.invoke(pzoTable, "ram_gb", cachedRamGb);
                        tableRawset.invoke(pzoTable, "version", UpdateChecker.CURRENT_VERSION);
                        tableRawset.invoke(pzoTable, "g1gc", Boolean.TRUE);

                        try {
                            Class<?> javaFuncClass = Class.forName("se.krka.kahlua.vm.JavaFunction");
                            Class<?> callFrameClass = Class.forName("se.krka.kahlua.vm.LuaCallFrame");
                            Method pushObj = callFrameClass.getMethod("push", Object.class);
                            Method getArg = callFrameClass.getMethod("get", int.class);
                            bindFailures.clear();

                            // isEnginePresent / isActive
                            try {
                                Object isPresentFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.TRUE);
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isEnginePresent", isPresentFunc);
                                tableRawset.invoke(pzoTable, "isActive", isPresentFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isEnginePresent,isActive", bindError);
                            }

                            // isWindowActive
                            try {
                                Object isWindowActiveFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(isWindowActive()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isWindowActive", isWindowActiveFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isWindowActive", bindError);
                            }

                            // getFrameLimit
                            try {
                                Object getFrameLimitFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Double.valueOf(getFrameLimit()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getFrameLimit", getFrameLimitFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getFrameLimit", bindError);
                            }

                            // getOptimizedRAM
                            try {
                                Object getRamFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Double.valueOf(cachedRamGb));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getOptimizedRAM", getRamFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getOptimizedRAM", bindError);
                            }

                            // getVersion
                            try {
                                Object getVersionFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], UpdateChecker.CURRENT_VERSION);
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getVersion", getVersionFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getVersion", bindError);
                            }

                            // getTelemetryText
                            try {
                                Object getTelemetryFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], PZOTelemetryHUD.getFormattedHUDText());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getTelemetryText", getTelemetryFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getTelemetryText", bindError);
                            }

                            // openBrowser
                            try {
                                Object openBrowserFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            Object urlArg = getArg.invoke(callFrame, 0);
                                            if (urlArg != null) {
                                                openBrowser(urlArg.toString());
                                            }
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "openBrowser", openBrowserFunc);
                            } catch (Throwable bindError) {
                                bindFailed("openBrowser", bindError);
                            }

                            // purgeRAM
                            try {
                                Object purgeRamFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            purgeRAM();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "purgeRAM", purgeRamFunc);
                            } catch (Throwable bindError) {
                                bindFailed("purgeRAM", bindError);
                            }

                            // getHeapUsedMB
                            try {
                                Object getHeapUsedFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            long usedMB = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
                                            pushObj.invoke(mArgs[0], Double.valueOf(usedMB));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getHeapUsedMB", getHeapUsedFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getHeapUsedMB", bindError);
                            }

                            // getGlCallsFiltered
                            try {
                                Object getGlFilteredFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            long totalSkipped = GLStateOptimizer.getGlCallsFiltered() + GLStateOptimizer.getUniformsSkipped();
                                            pushObj.invoke(mArgs[0], Double.valueOf(totalSkipped));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getGlCallsFiltered", getGlFilteredFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getGlCallsFiltered", bindError);
                            }

                            // openLogsFolder
                            try {
                                Object openLogsFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            openLogsFolder();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "openLogsFolder", openLogsFunc);
                            } catch (Throwable bindError) {
                                bindFailed("openLogsFolder", bindError);
                            }

                            // copyDiagnosticsToClipboard
                            try {
                                Object copyDiagFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            copyDiagnosticsToClipboard();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "copyDiagnosticsToClipboard", copyDiagFunc);
                            } catch (Throwable bindError) {
                                bindFailed("copyDiagnosticsToClipboard", bindError);
                            }

                            // getDiagnosticsReport
                            try {
                                Object getDiagReportFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], getDiagnosticsReport());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getDiagnosticsReport", getDiagReportFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getDiagnosticsReport", bindError);
                            }

                            // isBetaOptIn
                            try {
                                Object isBetaFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(PZOConfig.isBetaOptIn()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isBetaOptIn", isBetaFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isBetaOptIn", bindError);
                            }

                            // getHardwareSummary
                            try {
                                Object getHardwareFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], HardwareProbe.getSummary());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getHardwareSummary", getHardwareFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getHardwareSummary", bindError);
                            }

                            // getCompatStatus: why compatibility mode is on this launch, "" when it's off
                            try {
                                Object getCompatFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], CompatMode.isActive() ? CompatMode.getReasons() : "");
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getCompatStatus", getCompatFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getCompatStatus", bindError);
                            }

                            // modApi(op, a, b, c): the Java side of the Lua PZOApi other mods use (ModApi)
                            try {
                                Object modApiFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            int n = ((Number) callFrame.getClass().getField("nArguments").get(callFrame)).intValue();
                                            Object op = n > 0 ? getArg.invoke(callFrame, 0) : null;
                                            Object a = n > 1 ? getArg.invoke(callFrame, 1) : null;
                                            Object b = n > 2 ? getArg.invoke(callFrame, 2) : null;
                                            Object c = n > 3 ? getArg.invoke(callFrame, 3) : null;
                                            pushObj.invoke(callFrame, op == null ? Boolean.FALSE : ModApi.dispatch(op.toString(), a, b, c));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "modApi", modApiFunc);
                            } catch (Throwable bindError) {
                                bindFailed("modApi", bindError);
                            }

                            // profiler(op, arg): the Lua mod's performance overlay and recordings (LiveProfiler)
                            try {
                                Object profilerFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            int n = ((Number) callFrame.getClass().getField("nArguments").get(callFrame)).intValue();
                                            Object op = n > 0 ? getArg.invoke(callFrame, 0) : null;
                                            Object a = n > 1 ? getArg.invoke(callFrame, 1) : null;
                                            pushObj.invoke(callFrame, op == null ? Boolean.FALSE : LiveProfiler.dispatch(op.toString(), a));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "profiler", profilerFunc);
                            } catch (Throwable bindError) {
                                bindFailed("profiler", bindError);
                            }

                            // setHardwareOverride(summary): pretend to be other hardware for the recommendations ("" =
                            // the real one)
                            try {
                                Object hwOverrideFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            int n = ((Number) callFrame.getClass().getField("nArguments").get(callFrame)).intValue();
                                            Object v = n > 0 ? getArg.invoke(callFrame, 0) : null;
                                            PZOConfig.setHardwareOverride(v == null ? "" : v.toString());
                                            pushObj.invoke(callFrame, HardwareProbe.getRealSummary());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setHardwareOverride", hwOverrideFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setHardwareOverride", bindError);
                            }

                            // getChannel
                            try {
                                Object getChannelFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], getChannel());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getChannel", getChannelFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getChannel", bindError);
                            }

                            // getRenderTelemetry (live metrics on the Unstable channel)
                            try {
                                Object getRenderTelemetryFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], EnhancedRenderTelemetry.toJson());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getRenderTelemetry", getRenderTelemetryFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getRenderTelemetry", bindError);
                            }

                            // isAVX2SpatialActive
                            try {
                                Object isAVX2SpatialFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(isAVX2SpatialActive()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isAVX2SpatialActive", isAVX2SpatialFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isAVX2SpatialActive", bindError);
                            }

                            // setBetaOptIn
                            try {
                                Object setBetaFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            Object boolArg = getArg.invoke(callFrame, 0);
                                            if (boolArg instanceof Boolean) {
                                                PZOConfig.setBetaOptIn((Boolean) boolArg);
                                            } else if (boolArg instanceof Number) {
                                                PZOConfig.setBetaOptIn(((Number) boolArg).intValue() != 0);
                                            }
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setBetaOptIn", setBetaFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setBetaOptIn", bindError);
                            }

                            // checkForUpdates
                            try {
                                Object checkUpdateFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Thread checkThread = new Thread(() -> {
                                                try {
                                                    UpdateChecker.UpdateResult res = UpdateChecker.checkForUpdatesSync(4000);
                                                    if (res != null && res.hasUpdate) {
                                                        UpdateDialog.promptIfUpdateAvailable(res.latestVersion, res.downloadUrl, res.dllDownloadUrl);
                                                    }
                                                } catch (Throwable ignored) {}
                                            }, "PZO-AsyncUpdatePrompt");
                                            checkThread.setDaemon(true);
                                            checkThread.start();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "checkForUpdates", checkUpdateFunc);
                            } catch (Throwable bindError) {
                                bindFailed("checkForUpdates", bindError);
                            }

                            // setJvmOption
                            try {
                                Object setJvmOptionFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            Object keyArg = getArg.invoke(callFrame, 0);
                                            Object valArg = getArg.invoke(callFrame, 1);
                                            if (keyArg != null && valArg != null) {
                                                boolean bVal = Boolean.TRUE.equals(valArg) || (valArg instanceof Number && ((Number)valArg).intValue() != 0);
                                                setJvmOption(keyArg.toString(), bVal);
                                            }
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setJvmOption", setJvmOptionFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setJvmOption", bindError);
                            }

                            // setJvmIntOption
                            try {
                                Object setJvmIntFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            Object keyArg = getArg.invoke(callFrame, 0);
                                            Object valArg = getArg.invoke(callFrame, 1);
                                            if (keyArg != null && valArg instanceof Number) {
                                                setJvmIntOption(keyArg.toString(), ((Number)valArg).intValue());
                                            }
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setJvmIntOption", setJvmIntFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setJvmIntOption", bindError);
                            }

                            // setEngineTuning
                            try {
                                Object setEngineTuningFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object callFrame = mArgs[0];
                                            Object keyArg = getArg.invoke(callFrame, 0);
                                            Object valArg = getArg.invoke(callFrame, 1);
                                            if (keyArg != null && valArg instanceof Number) {
                                                EngineTuning.set(keyArg.toString(), ((Number)valArg).doubleValue());
                                            }
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setEngineTuning", setEngineTuningFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setEngineTuning", bindError);
                            }

                            // isMultithreadingNoticeAcknowledged
                            try {
                                Object isNoticeAckFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(PZOConfig.isMultithreadingNoticeAcknowledged()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isMultithreadingNoticeAcknowledged", isNoticeAckFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isMultithreadingNoticeAcknowledged", bindError);
                            }

                            // isWorldUpscalerActive
                            try {
                                Object isWorldUpscalerActiveFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(WorldUpscalerGovernor.isActive()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isWorldUpscalerActive", isWorldUpscalerActiveFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isWorldUpscalerActive", bindError);
                            }

                            // getWorldUpscalerRenderScale
                            try {
                                Object getUpscalerScaleFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Double.valueOf(WorldUpscalerGovernor.getRenderScale()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getWorldUpscalerRenderScale", getUpscalerScaleFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getWorldUpscalerRenderScale", bindError);
                            }

                            // getWorldUpscalerSharpness
                            try {
                                Object getUpscalerSharpFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Double.valueOf(WorldUpscalerGovernor.getSharpness()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getWorldUpscalerSharpness", getUpscalerSharpFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getWorldUpscalerSharpness", bindError);
                            }

                            // isViewpointStanddownActive
                            try {
                                Object isStanddownActiveFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(ViewpointStanddownGovernor.isStanddownActive()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isViewpointStanddownActive", isStanddownActiveFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isViewpointStanddownActive", bindError);
                            }

                            // isViewpointDetected
                            try {
                                Object isViewpointDetectedFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(ViewpointStanddownGovernor.isViewpointDetected()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isViewpointDetected", isViewpointDetectedFunc);
                            } catch (Throwable bindError) {
                                bindFailed("isViewpointDetected", bindError);
                            }

                            // getCompatStandDowns: the PZO features left out for ZombieBuddy mods, one "what: reason" per line
                            try {
                                Object getStandDownsFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], String.join("\n", ZombieBuddyCompat.standDownLines()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getCompatStandDowns", getStandDownsFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getCompatStandDowns", bindError);
                            }

                            // getTakeoverStatus: key=value lines, "own=<feature>" for each one PZO runs itself next to the 3D camera mod
                            try {
                                Object takeoverFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], SharedPatchTakeover.statusLines());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getTakeoverStatus", takeoverFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getTakeoverStatus", bindError);
                            }

                            // getViewpointStanddownMode
                            try {
                                Object getViewpointModeFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], ViewpointStanddownGovernor.getStanddownModeString());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getViewpointStanddownMode", getViewpointModeFunc);
                            } catch (Throwable bindError) {
                                bindFailed("getViewpointStanddownMode", bindError);
                            }

                            // setStanddownMode / setViewpointStanddownMode
                            try {
                                Object setStanddownModeFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            try {
                                                Object arg = getArg.invoke(mArgs[0], 0);
                                                if (arg != null) {
                                                    ViewpointStanddownGovernor.setStanddownMode(arg.toString());
                                                }
                                            } catch (Throwable ignored) {}
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "setStanddownMode", setStanddownModeFunc);
                                tableRawset.invoke(pzoTable, "setViewpointStanddownMode", setStanddownModeFunc);
                            } catch (Throwable bindError) {
                                bindFailed("setStanddownMode,setViewpointStanddownMode", bindError);
                            }

                            // toggleViewpointStanddown
                            try {
                                Object toggleStanddownFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            ViewpointStanddownGovernor.toggleStanddown();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "toggleViewpointStanddown", toggleStanddownFunc);
                            } catch (Throwable bindError) {
                                bindFailed("toggleViewpointStanddown", bindError);
                            }

                            // acknowledgeMultithreadingNotice
                            try {
                                Object ackNoticeFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            PZOConfig.setMultithreadingNoticeAcknowledged(true);
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "acknowledgeMultithreadingNotice", ackNoticeFunc);
                            } catch (Throwable bindError) {
                                bindFailed("acknowledgeMultithreadingNotice", bindError);
                            }

                            // openWorkshopPage
                            try {
                                Object openWorkshopFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            PZOEntrypoint.openBrowser("https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250");
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "openWorkshopPage", openWorkshopFunc);
                            } catch (Throwable bindError) {
                                bindFailed("openWorkshopPage", bindError);
                            }

                            // openGithubPage
                            try {
                                Object openGithubFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            PZOEntrypoint.openBrowser("https://github.com/prop11/PZO-Launcher/issues");
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "openGithubPage", openGithubFunc);
                            } catch (Throwable bindError) {
                                bindFailed("openGithubPage", bindError);
                            }

                            // makeReportBundle(summaryText): zips the logs and settings for a bug report, returns the path
                            try {
                                Object reportFunc = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            Object summary = getArg.invoke(mArgs[0], 0);
                                            pushObj.invoke(mArgs[0], ReportBundle.create(summary == null ? "" : summary.toString()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "makeReportBundle", reportFunc);
                            } catch (Throwable bindError) {
                                bindFailed("makeReportBundle", bindError);
                            }

                            // Slowdown check (SlowCheck)
                            try {
                                Object fn = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], SlowCheck.start());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "startSlowCheck", fn);
                            } catch (Throwable bindError) {
                                bindFailed("startSlowCheck", bindError);
                            }

                            try {
                                Object fn = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            SlowCheck.cancel();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "cancelSlowCheck", fn);
                            } catch (Throwable bindError) {
                                bindFailed("cancelSlowCheck", bindError);
                            }

                            try {
                                Object fn = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], Boolean.valueOf(SlowCheck.running()));
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "isSlowCheckRunning", fn);
                            } catch (Throwable bindError) {
                                bindFailed("isSlowCheckRunning", bindError);
                            }

                            try {
                                Object fn = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            pushObj.invoke(mArgs[0], SlowCheck.pendingReport());
                                            return 1;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "getSlowCheckReport", fn);
                            } catch (Throwable bindError) {
                                bindFailed("getSlowCheckReport", bindError);
                            }

                            try {
                                Object fn = newLuaFunction(
                                    javaFuncClass.getClassLoader(),
                                    new Class<?>[]{javaFuncClass},
                                    (proxy, m, mArgs) -> {
                                        if ("call".equals(m.getName())) {
                                            SlowCheck.reportSeen();
                                            return 0;
                                        }
                                        return null;
                                    }
                                );
                                tableRawset.invoke(pzoTable, "slowCheckReportSeen", fn);
                            } catch (Throwable bindError) {
                                bindFailed("slowCheckReportSeen", bindError);
                            }

                            tableRawset.invoke(pzoTable, "bindFailures", String.join(",", bindFailures));
                        } catch (Throwable t) {
                            PZOLogger.warn("[PZO Kahlua Bridge] JavaFunction proxy warning: " + t.getMessage());
                        }

                        rawset.invoke(env, "PZOEngine", pzoTable);
                        rawset.invoke(env, "PZOEngineBridge", pzoTable);

                        // Main menu beta opt-in tickbox UI
                        if (withUi) {
                        try {
                            String luaCode =
                                "local function addPZOBetaToggle()\n" +
                                "    if not MainScreen or not MainScreen.instance then return end\n" +
                                "    if MainScreen.instance.inGame then return end\n" +
                                "    if MainScreen.instance.pzoBetaButton then return end\n" +
                                "    local isOptedIn = false\n" +
                                "    if PZOEngine and PZOEngine.isBetaOptIn then\n" +
                                "        isOptedIn = PZOEngine.isBetaOptIn()\n" +
                                "    end\n" +
                                "    local titleText = isOptedIn and 'PZO Beta Channel: [ON]' or 'PZO Beta Channel: [OFF]'\n" +
                                "    local btnW = 220\n" +
                                "    local btnH = 26\n" +
                                "    local btnX = 25\n" +
                                "    local btnY = (MainScreen.instance.height or getCore():getScreenHeight()) - btnH - 18\n" +
                                "    local btn = ISButton:new(btnX, btnY, btnW, btnH, titleText, MainScreen.instance, function(target, button)\n" +
                                "        local curState = false\n" +
                                "        if PZOEngine and PZOEngine.isBetaOptIn then\n" +
                                "            curState = PZOEngine.isBetaOptIn()\n" +
                                "        end\n" +
                                "        local newState = not curState\n" +
                                "        if PZOEngine and PZOEngine.setBetaOptIn then\n" +
                                "            PZOEngine.setBetaOptIn(newState)\n" +
                                "        end\n" +
                                "        button.title = newState and 'PZO Beta Channel: [ON]' or 'PZO Beta Channel: [OFF]'\n" +
                                "        button.borderColor = newState and {r=0.45, g=0.90, b=0.55, a=0.9} or {r=0.18, g=0.24, b=0.35, a=0.9}\n" +
                                "        button.textColor = newState and {r=0.45, g=0.90, b=0.55, a=1.0} or {r=0.92, g=0.93, b=0.95, a=1.0}\n" +
                                // No update check from here: it popped the PowerShell update dialog over the game the
                                // moment beta was switched on, which some antivirus flagged. The startup check offers it.
                                "        if newState and ISModalRichText then\n" +
                                "            local sw, sh = getCore():getScreenWidth(), getCore():getScreenHeight()\n" +
                                "            local w, h = math.min(560, sw - 40), 170\n" +
                                "            local note = ISModalRichText:new((sw - w) / 2, (sh - h) / 2, w, h,\n" +
                                "                ' <CENTRE> <SIZE:medium> <RGB:0.45,0.9,0.55> PZO Beta Channel on <LINE> <LINE> <SIZE:small> <RGB:0.9,0.9,0.9> ' ..\n" +
                                "                'The latest beta build will be offered the next time you start the game. ' ..\n" +
                                "                'Turn it off again to be offered stable releases only.', false, nil, nil)\n" +
                                "            note:initialise()\n" +
                                "            note.destroyOnClick = true\n" +
                                "            note:addToUIManager()\n" +
                                "            note:setAlwaysOnTop(true)\n" +
                                "        end\n" +
                                "    end)\n" +
                                "    btn:initialise()\n" +
                                "    btn:instantiate()\n" +
                                "    btn.backgroundColor = {r=0.11, g=0.13, b=0.18, a=0.95}\n" +
                                "    btn.borderColor = isOptedIn and {r=0.45, g=0.90, b=0.55, a=0.9} or {r=0.18, g=0.24, b=0.35, a=0.9}\n" +
                                "    btn.textColor = isOptedIn and {r=0.45, g=0.90, b=0.55, a=1.0} or {r=0.92, g=0.93, b=0.95, a=1.0}\n" +
                                "    btn:setAnchorLeft(true)\n" +
                                "    btn:setAnchorRight(false)\n" +
                                "    btn:setAnchorTop(false)\n" +
                                "    btn:setAnchorBottom(true)\n" +
                                "    btn:setVisible(false)\n" +
                                "    MainScreen.instance:addChild(btn)\n" +
                                "    MainScreen.instance.pzoBetaButton = btn\n" +
                                "end\n" +
                                "local function showPZOMultithreadingNotice()\n" +
                                "    if not MainScreen or not MainScreen.instance or MainScreen.instance.inGame then return end\n" +
                                "    if MainScreen.instance.pzoNoticeShown then return end\n" +
                                "    if not ISModalRichText then return end\n" +
                                "    if not PZOEngine or not PZOEngine.isMultithreadingNoticeAcknowledged then return end\n" +
                                "    if PZOEngine.isMultithreadingNoticeAcknowledged() then return end\n" +
                                "    MainScreen.instance.pzoNoticeShown = true\n" +
                                "    local scrW = getCore():getScreenWidth()\n" +
                                "    local scrH = getCore():getScreenHeight()\n" +
                                "    local modalW = math.min(760, scrW - 40)\n" +
                                "    local modalH = math.min(540, scrH - 60)\n" +
                                "    local modalX = (scrW - modalW) / 2\n" +
                                "    local modalY = (scrH - modalH) / 2\n" +
                                "    local ver = (PZOEngine and PZOEngine.getVersion and PZOEngine.getVersion()) or \"" + UpdateChecker.CURRENT_VERSION + "\"\n" +
                                "    local fsrActive = (PZOEngine and PZOEngine.isWorldUpscalerActive and PZOEngine.isWorldUpscalerActive()) or false\n" +
                                "    if MPOptim and MPOptim.MainMenu and MPOptim.MainMenu.ShowEngineNotice then\n" +
                                "        MPOptim.MainMenu.ShowEngineNotice(ver, fsrActive, function()\n" +
                                "            if PZOEngine and PZOEngine.acknowledgeMultithreadingNotice then PZOEngine.acknowledgeMultithreadingNotice() end\n" +
                                "        end)\n" +
                                "        return\n" +
                                "    end\n" +
                                "    local fsrStatus = fsrActive and \" <RGB:0.3,1.0,0.5>[ENABLED] <RGB:0.85,0.85,0.85>\" or \" <RGB:0.7,0.7,0.7>[OFF - Launch Option Available] <RGB:0.85,0.85,0.85>\"\n" +
                                "    local text = \" <CENTRE> <SIZE:medium> <RGB:0.25,0.95,0.45> Project Zomboid Optimiser (PZO v\" .. ver .. \") <LINE> \" ..\n" +
                                "        \"<SIZE:large> <RGB:1,1,1> Multi-Threading Optimizations Active! <LINE> <LINE> \" ..\n" +
                                "        \"<LEFT> <SIZE:small> <RGB:0.9,0.9,0.9> \" ..\n" +
                                "        \"PZO's parallel multi-threaded engine is active. Multi-core chunk streaming, background island simulation, and native kernel acceleration are distributing workload across your CPU cores to maximize framerates and eliminate stutters. <LINE> <LINE> \" ..\n" +
                                "        \"<RGB:0.2,0.85,1.0> AMD FSR 1.0 Super Resolution:\" .. fsrStatus .. \" <LINE> \" ..\n" +
                                "        \"<RGB:0.85,0.85,0.85> To boost framerates on 1440p/4K displays or handhelds (Steam Deck, ROG Ally), launch Project Zomboid with the launch parameter: <RGB:0.3,1.0,0.5> -pzo_fsr <RGB:0.85,0.85,0.85> (set via Steam -> Properties -> Launch Options). This renders the 3D world at 75% scale and upscales it via edge-adaptive FSR while keeping UI and text at full native clarity! <LINE> <LINE> \" ..\n" +
                                "        \"<RGB:1.0,0.85,0.3> Issues or Feedback: <LINE> \" ..\n" +
                                "        \"<RGB:0.85,0.85,0.85> If you experience any issues, crashes, or compatibility glitches, please report them on our <RGB:0.4,0.8,1.0> GitHub <RGB:0.85,0.85,0.85> or the <RGB:0.4,0.8,1.0> Steam Workshop <RGB:0.85,0.85,0.85> page so we can resolve them quickly. <LINE> <LINE> \" ..\n" +
                                "        \"<RGB:0.3,1.0,0.5> Enjoying the Performance? <LINE> \" ..\n" +
                                "        \"<RGB:0.85,0.85,0.85> Likewise, if this mod is helping your game run smoother, please take a moment to <RGB:1.0,0.85,0.2> give us an upvote <RGB:0.85,0.85,0.85> on the Steam Workshop! It helps more survivors discover PZO and supports future development. <LINE> \"\n" +
                                "    local modal = ISModalRichText:new(modalX, modalY, modalW, modalH, text, false, nil, function(target, button)\n" +
                                "        if PZOEngine and PZOEngine.acknowledgeMultithreadingNotice then\n" +
                                "            PZOEngine.acknowledgeMultithreadingNotice()\n" +
                                "        end\n" +
                                "        if MainScreen and MainScreen.instance then\n" +
                                "            MainScreen.instance.pzoNoticeModal = nil\n" +
                                "        end\n" +
                                "    end)\n" +
                                "    modal:initialise()\n" +
                                "    modal.destroyOnClick = true\n" +
                                "    modal.backgroundColor = {r=0.07, g=0.08, b=0.11, a=0.96}\n" +
                                "    modal.borderColor = {r=0.25, g=0.85, b=0.45, a=1.0}\n" +
                                "    local old_destroy = modal.destroy\n" +
                                "    modal.destroy = function(self)\n" +
                                "        if PZOEngine and PZOEngine.acknowledgeMultithreadingNotice then\n" +
                                "            PZOEngine.acknowledgeMultithreadingNotice()\n" +
                                "        end\n" +
                                "        if MainScreen and MainScreen.instance then\n" +
                                "            MainScreen.instance.pzoNoticeModal = nil\n" +
                                "        end\n" +
                                "        old_destroy(self)\n" +
                                "    end\n" +
                                "    local tm = getTextManager and getTextManager()\n" +
                                "    local font = UIFont.Small\n" +
                                "    local fontH = (tm and tm:getFontHeight(font)) or 16\n" +
                                "    local btnH = math.max(34, fontH + 14)\n" +
                                "    local reservedBottom = btnH + 32\n" +
                                "    local wsW = math.max(180, (tm and tm:MeasureStringX(font, \"Steam Workshop\") or 140) + 40)\n" +
                                "    local ghW = math.max(170, (tm and tm:MeasureStringX(font, \"GitHub Issues\") or 130) + 40)\n" +
                                "    local okW = math.max(170, (tm and tm:MeasureStringX(font, \"Acknowledge\") or 130) + 40)\n" +
                                "    if modal.chatText then\n" +
                                "        modal.chatText:setHeight(modal:getHeight() - reservedBottom)\n" +
                                "        modal.chatText:updateScrollbars()\n" +
                                "        modal.chatText.onMouseWheel = function(self, del)\n" +
                                "            self:setYScroll(self:getYScroll() - (del * 30))\n" +
                                "            return true\n" +
                                "        end\n" +
                                "    end\n" +
                                "    modal.onMouseWheel = function(self, del)\n" +
                                "        if self.chatText and self.chatText.onMouseWheel then\n" +
                                "            return self.chatText:onMouseWheel(del)\n" +
                                "        end\n" +
                                "        return false\n" +
                                "    end\n" +
                                "    local wsBtn = ISButton:new(24, modal:getHeight() - btnH - 16, wsW, btnH, \"Steam Workshop\", modal, function(self, button)\n" +
                                "        if openUrl then\n" +
                                "            openUrl(\"https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250\")\n" +
                                "        elseif PZOEngine and PZOEngine.openWorkshopPage then\n" +
                                "            PZOEngine.openWorkshopPage()\n" +
                                "        end\n" +
                                "    end)\n" +
                                "    wsBtn:initialise()\n" +
                                "    wsBtn:instantiate()\n" +
                                "    wsBtn:setFont(font)\n" +
                                "    wsBtn.font = font\n" +
                                "    wsBtn.anchorTop = false\n" +
                                "    wsBtn.anchorBottom = true\n" +
                                "    wsBtn.backgroundColor = {r=0.12, g=0.35, b=0.55, a=1.0}\n" +
                                "    wsBtn.borderColor = {r=0.3, g=0.6, b=0.9, a=1.0}\n" +
                                "    wsBtn.textColor = {r=0.9, g=0.95, b=1.0, a=1.0}\n" +
                                "    modal:addChild(wsBtn)\n" +
                                "    modal.pzoWsBtn = wsBtn\n" +
                                "    local ghBtn = ISButton:new(24 + wsW + 16, modal:getHeight() - btnH - 16, ghW, btnH, \"GitHub Issues\", modal, function(self, button)\n" +
                                "        if openUrl then\n" +
                                "            openUrl(\"https://github.com/prop11/PZO-Launcher/issues\")\n" +
                                "        elseif PZOEngine and PZOEngine.openGithubPage then\n" +
                                "            PZOEngine.openGithubPage()\n" +
                                "        end\n" +
                                "    end)\n" +
                                "    ghBtn:initialise()\n" +
                                "    ghBtn:instantiate()\n" +
                                "    ghBtn:setFont(font)\n" +
                                "    ghBtn.font = font\n" +
                                "    ghBtn.anchorTop = false\n" +
                                "    ghBtn.anchorBottom = true\n" +
                                "    ghBtn.backgroundColor = {r=0.2, g=0.2, b=0.25, a=1.0}\n" +
                                "    ghBtn.borderColor = {r=0.5, g=0.5, b=0.6, a=1.0}\n" +
                                "    ghBtn.textColor = {r=0.9, g=0.9, b=0.9, a=1.0}\n" +
                                "    modal:addChild(ghBtn)\n" +
                                "    modal.pzoGhBtn = ghBtn\n" +
                                "    if modal.ok then\n" +
                                "        modal.ok:setTitle(\"Acknowledge\")\n" +
                                "        modal.ok.title = \"Acknowledge\"\n" +
                                "        modal.ok:setFont(font)\n" +
                                "        modal.ok.font = font\n" +
                                "        modal.ok.anchorTop = false\n" +
                                "        modal.ok.anchorBottom = true\n" +
                                "        modal.ok.backgroundColor = {r=0.15, g=0.55, b=0.25, a=1.0}\n" +
                                "        modal.ok.borderColor = {r=0.3, g=0.8, b=0.4, a=1.0}\n" +
                                "        modal.ok.textColor = {r=1.0, g=1.0, b=1.0, a=1.0}\n" +
                                "    end\n" +
                                "    local function layoutModalButtons(self)\n" +
                                "        if not self then return end\n" +
                                "        local tmInst = getTextManager and getTextManager()\n" +
                                "        local cFont = UIFont.Small\n" +
                                "        local cFontH = (tmInst and tmInst:getFontHeight(cFont)) or 16\n" +
                                "        local bH = math.max(34, cFontH + 14)\n" +
                                "        local bY = self:getHeight() - bH - 16\n" +
                                "        local cWsW = math.max(180, (tmInst and tmInst:MeasureStringX(cFont, \"Steam Workshop\") or 140) + 40)\n" +
                                "        local cGhW = math.max(170, (tmInst and tmInst:MeasureStringX(cFont, \"GitHub Issues\") or 130) + 40)\n" +
                                "        local cOkW = math.max(170, (tmInst and tmInst:MeasureStringX(cFont, \"Acknowledge\") or 130) + 40)\n" +
                                "        local padX = 24\n" +
                                "        local gap = 16\n" +
                                "        local avail = self:getWidth() - (padX * 2)\n" +
                                "        if avail < (cWsW + cGhW + cOkW + gap * 2) then\n" +
                                "            gap = 8\n" +
                                "            padX = 12\n" +
                                "        end\n" +
                                "        if self.pzoWsBtn then\n" +
                                "            self.pzoWsBtn:setX(padX)\n" +
                                "            self.pzoWsBtn:setY(bY)\n" +
                                "            self.pzoWsBtn:setWidth(cWsW)\n" +
                                "            self.pzoWsBtn:setHeight(bH)\n" +
                                "        end\n" +
                                "        if self.pzoGhBtn then\n" +
                                "            self.pzoGhBtn:setX(padX + cWsW + gap)\n" +
                                "            self.pzoGhBtn:setY(bY)\n" +
                                "            self.pzoGhBtn:setWidth(cGhW)\n" +
                                "            self.pzoGhBtn:setHeight(bH)\n" +
                                "        end\n" +
                                "        if self.ok then\n" +
                                "            self.ok:setX(self:getWidth() - cOkW - padX)\n" +
                                "            self.ok:setY(bY)\n" +
                                "            self.ok:setWidth(cOkW)\n" +
                                "            self.ok:setHeight(bH)\n" +
                                "        end\n" +
                                "    end\n" +
                                "    modal.updateButtons = function(self)\n" +
                                "        layoutModalButtons(self)\n" +
                                "    end\n" +
                                "    modal.update = function(self)\n" +
                                "        ISPanelJoypad.update(self)\n" +
                                "        local tmInst = getTextManager and getTextManager()\n" +
                                "        local cFontH = (tmInst and tmInst:getFontHeight(UIFont.Small)) or 16\n" +
                                "        local bH = math.max(34, cFontH + 14)\n" +
                                "        local rBottom = bH + 32\n" +
                                "        local maxModalH = getCore():getScreenHeight() - 40\n" +
                                "        if self:getHeight() > maxModalH then\n" +
                                "            self:setHeight(maxModalH)\n" +
                                "            self:ignoreHeightChange()\n" +
                                "            self:setY(20)\n" +
                                "        end\n" +
                                "        if self.chatText then\n" +
                                "            local targetChatH = math.max(60, self:getHeight() - rBottom)\n" +
                                "            if self.chatText:getHeight() ~= targetChatH then\n" +
                                "                self.chatText:setHeight(targetChatH)\n" +
                                "            end\n" +
                                "            self.chatText:updateScrollbars()\n" +
                                "        end\n" +
                                "        layoutModalButtons(self)\n" +
                                "        if self.alwaysOnTop then\n" +
                                "            self:bringToTop()\n" +
                                "        end\n" +
                                "    end\n" +
                                "    modal.setHeightToContents = function(self)\n" +
                                "        local tmInst = getTextManager and getTextManager()\n" +
                                "        local cFontH = (tmInst and tmInst:getFontHeight(UIFont.Small)) or 16\n" +
                                "        local bH = math.max(34, cFontH + 14)\n" +
                                "        local rBottom = bH + 32\n" +
                                "        local minH = (self.chatText and self.chatText:getScrollHeight() or 200) + rBottom + 10\n" +
                                "        local maxH = getCore():getScreenHeight() - 40\n" +
                                "        self:setHeight(math.min(minH, maxH))\n" +
                                "        self:ignoreHeightChange()\n" +
                                "        if self.updateButtons then self:updateButtons() end\n" +
                                "    end\n" +
                                "    layoutModalButtons(modal)\n" +
                                "    modal:addToUIManager()\n" +
                                "    modal:setAlwaysOnTop(true)\n" +
                                "    modal:bringToTop()\n" +
                                "    if MainScreen and MainScreen.instance then\n" +
                                "        MainScreen.instance.pzoNoticeModal = modal\n" +
                                "    end\n" +
                                "    local joypadData = JoypadState and JoypadState.getMainMenuJoypad and JoypadState.getMainMenuJoypad()\n" +
                                "    if joypadData then\n" +
                                "        joypadData.focus = modal\n" +
                                "        if updateJoypadFocus then updateJoypadFocus(joypadData) end\n" +
                                "    end\n" +
                                "end\n" +
                                "local function addPZOSettingsTab()\n" +
                                "    if not MainOptions then return end\n" +
                                "    local function injectTab(mo)\n" +
                                "        if not mo or not mo.tabs then return end\n" +
                                "        if mo.pzoTabAdded then return end\n" +
                                "        mo.pzoTabAdded = true\n" +
                                "        local tabs = mo.tabs\n" +
                                "        local tabW = tabs.width or (mo.width - 40)\n" +
                                "        local tabH = (tabs.height and tabs.tabHeight) and (tabs.height - tabs.tabHeight) or (mo.height - 100)\n" +
                                "        local pzoPanel = ISPanelJoypad:new(0, 0, tabW, tabH)\n" +
                                "        pzoPanel:initialise()\n" +
                                "        pzoPanel:instantiate()\n" +
                                "        pzoPanel:setAnchorRight(true)\n" +
                                "        pzoPanel:setAnchorBottom(true)\n" +
                                "        pzoPanel:setScrollChildren(true)\n" +
                                "        pzoPanel:addScrollBars()\n" +
                                "        pzoPanel.backgroundColor = {r=0, g=0, b=0, a=0}\n" +
                                "        pzoPanel.borderColor = {r=0, g=0, b=0, a=0}\n" +
                                "        function pzoPanel:apply() end\n" +
                                "        function pzoPanel:save() end\n" +
                                "        function pzoPanel:restoreDefault() end\n" +
                                "        local function makeButton(title, bg, border, text, onClick)\n" +
                                "            local b = ISButton:new(0, 0, 100, 24, title, pzoPanel, onClick)\n" +
                                "            b:initialise()\n" +
                                "            b:instantiate()\n" +
                                "            b.backgroundColor = bg\n" +
                                "            b.borderColor = border\n" +
                                "            b.textColor = text\n" +
                                "            pzoPanel:addChild(b)\n" +
                                "            return b\n" +
                                "        end\n" +
                                "        local modeBtn = makeButton('Standdown Mode: [AUTO] (Click to Cycle)',\n" +
                                "            {r=0.10, g=0.14, b=0.20, a=0.95}, {r=0.3, g=0.6, b=0.9, a=1.0}, {r=0.85, g=0.95, b=1.0, a=1.0},\n" +
                                "            function(target, button)\n" +
                                "                if PZOEngine and PZOEngine.toggleViewpointStanddown then PZOEngine.toggleViewpointStanddown() end\n" +
                                "            end)\n" +
                                "        local wsBtn = makeButton('Steam Workshop',\n" +
                                "            {r=0.12, g=0.35, b=0.55, a=1.0}, {r=0.3, g=0.6, b=0.9, a=1.0}, {r=0.9, g=0.95, b=1.0, a=1.0},\n" +
                                "            function(target, button)\n" +
                                "                if openUrl then openUrl('https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250')\n" +
                                "                elseif PZOEngine and PZOEngine.openWorkshopPage then PZOEngine.openWorkshopPage() end\n" +
                                "            end)\n" +
                                "        local ghBtn = makeButton('GitHub Issues',\n" +
                                "            {r=0.20, g=0.22, b=0.26, a=1.0}, {r=0.5, g=0.5, b=0.6, a=1.0}, {r=0.9, g=0.9, b=0.9, a=1.0},\n" +
                                "            function(target, button)\n" +
                                "                if openUrl then openUrl('https://github.com/prop11/PZO-Launcher/issues')\n" +
                                "                elseif PZOEngine and PZOEngine.openGithubPage then PZOEngine.openGithubPage() end\n" +
                                "            end)\n" +
                                "        local updateBtn = makeButton('Check for Updates',\n" +
                                "            {r=0.15, g=0.45, b=0.25, a=1.0}, {r=0.3, g=0.8, b=0.4, a=1.0}, {r=0.9, g=1.0, b=0.9, a=1.0},\n" +
                                "            function(target, button)\n" +
                                "                if PZOEngine and PZOEngine.checkForUpdates then PZOEngine.checkForUpdates() end\n" +
                                "            end)\n" +
                                "        -- Layout is derived from the live font metrics every frame, so any UI font size fits\n" +
                                "        local function fitButton(btn, x, y, h)\n" +
                                "            local tm = getTextManager()\n" +
                                "            btn:setX(x)\n" +
                                "            btn:setY(y)\n" +
                                "            btn:setWidth(tm:MeasureStringX(UIFont.Small, btn.title) + 24)\n" +
                                "            btn:setHeight(h)\n" +
                                "            return btn:getWidth()\n" +
                                "        end\n" +
                                "        pzoPanel.prerender = function(self)\n" +
                                "            ISPanelJoypad.prerender(self)\n" +
                                "            local tm = getTextManager()\n" +
                                "            local hS = tm:getFontHeight(UIFont.Small)\n" +
                                "            local hM = tm:getFontHeight(UIFont.Medium)\n" +
                                "            local pad = math.max(10, math.floor(hS * 0.6))\n" +
                                "            local gap = math.max(2, math.floor(hS * 0.2))\n" +
                                "            local btnH = hS + 10\n" +
                                "            local x0 = 24\n" +
                                "            local maxW = math.max(320, self:getWidth() - x0 - 32)\n" +
                                "            local ver = (PZOEngine and PZOEngine.getVersion and PZOEngine.getVersion()) or '" + UpdateChecker.CURRENT_VERSION + "'\n" +
                                "            local standdownActive, viewpointDetected, standdownMode = false, false, 'AUTO'\n" +
                                "            local fsrActive, fsrScale, fsrSharp = false, 0.75, 0.8\n" +
                                "            if PZOEngine then\n" +
                                "                if PZOEngine.isViewpointStanddownActive then standdownActive = PZOEngine.isViewpointStanddownActive() end\n" +
                                "                if PZOEngine.isViewpointDetected then viewpointDetected = PZOEngine.isViewpointDetected() end\n" +
                                "                if PZOEngine.getViewpointStanddownMode then standdownMode = PZOEngine.getViewpointStanddownMode() or 'AUTO' end\n" +
                                "                if PZOEngine.isWorldUpscalerActive then fsrActive = PZOEngine.isWorldUpscalerActive() end\n" +
                                "                if PZOEngine.getWorldUpscalerRenderScale then fsrScale = PZOEngine.getWorldUpscalerRenderScale() or fsrScale end\n" +
                                "                if PZOEngine.getWorldUpscalerSharpness then fsrSharp = PZOEngine.getWorldUpscalerSharpness() or fsrSharp end\n" +
                                "            end\n" +
                                "            local y = 12\n" +
                                "            self:drawText('PROJECT ZOMBOID OPTIMISER (PZO v' .. ver .. ')', x0, y, 0.25, 0.95, 0.45, 1.0, UIFont.Medium)\n" +
                                "            y = y + hM + gap\n" +
                                "            self:drawText('High-Performance Multi-Core Architecture & Hardware Acceleration Engine', x0, y, 0.7, 0.7, 0.7, 0.9, UIFont.Small)\n" +
                                "            y = y + hS + pad\n" +
                                "            -- Draws a bordered card sized to its contents; returns the y below the card and the y below its text\n" +
                                "            local function card(top, title, tc, lines, extraH, bg, bd)\n" +
                                "                local w = tm:MeasureStringX(UIFont.Medium, title)\n" +
                                "                for _, ln in ipairs(lines) do w = math.max(w, tm:MeasureStringX(UIFont.Small, ln[1])) end\n" +
                                "                w = math.min(maxW, math.max(480, w + pad * 2))\n" +
                                "                local h = pad + hM + gap + #lines * (hS + gap) + extraH + pad\n" +
                                "                self:drawRect(x0, top, w, h, bg[1], bg[2], bg[3], bg[4])\n" +
                                "                self:drawRectBorder(x0, top, w, h, bd[1], bd[2], bd[3], bd[4])\n" +
                                "                local ty = top + pad\n" +
                                "                self:drawText(title, x0 + pad, ty, tc[1], tc[2], tc[3], 1.0, UIFont.Medium)\n" +
                                "                ty = ty + hM + gap\n" +
                                "                for _, ln in ipairs(lines) do\n" +
                                "                    self:drawText(ln[1], x0 + pad, ty, ln[2], ln[3], ln[4], ln[5] or 1.0, UIFont.Small)\n" +
                                "                    ty = ty + hS + gap\n" +
                                "                end\n" +
                                "                return top + h, ty\n" +
                                "            end\n" +
                                "            local vpLines\n" +
                                "            local vpTitle, vpBg, vpBd\n" +
                                "            if standdownActive then\n" +
                                "                vpTitle, vpBg, vpBd = {0.25, 0.95, 0.45}, {0.88, 0.08, 0.20, 0.12}, {1.0, 0.25, 0.85, 0.45}\n" +
                                "                vpLines = {\n" +
                                "                    {'STATUS: [STANDDOWN ACTIVE - 3D COMPATIBILITY SAFEGUARD ENGAGED]', 0.35, 1.0, 0.55},\n" +
                                "                    {'PZO has disarmed conflicting fog buffers, 2D screen culling, and weather geometry passes.', 0.9, 0.95, 0.9, 0.95},\n" +
                                "                    {'Project Viewpoint & True Weathers are running with full shader compatibility.', 0.8, 0.9, 0.8, 0.9},\n" +
                                "                }\n" +
                                "            else\n" +
                                "                vpTitle, vpBg, vpBd = {0.35, 0.75, 1.0}, {0.88, 0.10, 0.14, 0.22}, {1.0, 0.35, 0.65, 0.90}\n" +
                                "                vpLines = {\n" +
                                "                    {'STATUS: [STANDDOWN INACTIVE - FULL PZO GRAPHICS ACCELERATION RUNNING]', 0.7, 0.85, 1.0},\n" +
                                "                    {'Full PZO visual optimizations are active: Quarter-Buffer Fog, Screen-Space Frustum Culling, and AVX2 sweeps.', 0.85, 0.85, 0.85, 0.95},\n" +
                                "                    {'No 3D camera mods detected. PZO is maximizing Build 42 framerates and memory efficiency.', 0.75, 0.75, 0.75, 0.9},\n" +
                                "                }\n" +
                                "            end\n" +
                                "            if viewpointDetected then\n" +
                                "                table.insert(vpLines, {'Viewpoint / True Weathers Detected: [YES] (Safeguard auto-engaged)', 0.3, 1.0, 0.5})\n" +
                                "            else\n" +
                                "                table.insert(vpLines, {'Viewpoint / True Weathers Detected: [NO] (Vanilla camera active)', 0.7, 0.7, 0.7})\n" +
                                "            end\n" +
                                "            local vpBottom, vpTextBottom = card(y, 'PROJECT VIEWPOINT & 3D CAMERA MOD COMPATIBILITY', vpTitle, vpLines, btnH + gap, vpBg, vpBd)\n" +
                                "            modeBtn.title = 'Standdown Mode: [' .. standdownMode .. '] (Click to Cycle)'\n" +
                                "            fitButton(modeBtn, x0 + pad, vpTextBottom + gap, btnH)\n" +
                                "            if standdownActive then\n" +
                                "                modeBtn.borderColor = {r=0.25, g=0.85, b=0.45, a=1.0}\n" +
                                "                modeBtn.textColor = {r=0.35, g=1.0, b=0.55, a=1.0}\n" +
                                "            else\n" +
                                "                modeBtn.borderColor = {r=0.4, g=0.6, b=0.8, a=1.0}\n" +
                                "                modeBtn.textColor = {r=0.8, g=0.9, b=1.0, a=1.0}\n" +
                                "            end\n" +
                                "            y = vpBottom + pad\n" +
                                "            local fsrLines\n" +
                                "            if fsrActive then\n" +
                                "                fsrLines = {\n" +
                                "                    {'VISUAL NOTIFICATION: FSR 1.0 IS CURRENTLY [ENABLED]', 0.35, 1.0, 0.55},\n" +
                                "                    {'Render Scale: ' .. math.floor(fsrScale * 100 + 0.5) .. '%  |  RCAS Sharpening: ' .. math.floor(fsrSharp * 100 + 0.5) .. '%  |  UI: Native 100%', 0.9, 0.95, 0.9},\n" +
                                "                    {'The 3D game world is rendered at a performance scale and upscaled with AMD FSR 1.0 every frame.', 0.85, 0.85, 0.85, 0.95},\n" +
                                "                    {'Boosts framerates on handhelds and high-resolution displays while keeping UI text crisp.', 0.8, 0.8, 0.8, 0.9},\n" +
                                "                    {'Status: Active via Steam Launch Option (-pzo_fsr)', 0.2, 0.85, 1.0},\n" +
                                "                }\n" +
                                "                y = card(y, 'AMD FIDELITYFX SUPER RESOLUTION (FSR 1.0)', {0.25, 0.95, 0.45}, fsrLines, 0, {0.90, 0.06, 0.20, 0.10}, {1.0, 0.20, 0.90, 0.45})\n" +
                                "            else\n" +
                                "                fsrLines = {\n" +
                                "                    {'VISUAL NOTIFICATION: FSR 1.0 IS CURRENTLY [DISABLED]', 1.0, 0.45, 0.35},\n" +
                                "                    {'The game world is currently rendering at full native resolution.', 0.85, 0.85, 0.85, 0.95},\n" +
                                "                    {'How to Enable: In Steam, right-click Project Zomboid -> Properties -> General -> Launch Options.', 0.95, 0.95, 0.95},\n" +
                                "                    {'Enter:  -pzo_fsr   and launch the game.', 0.35, 1.0, 0.55},\n" +
                                "                    {'Boosts FPS on Steam Deck, ROG Ally, integrated APUs, and 1440p / 4K displays.', 0.8, 0.8, 0.8, 0.9},\n" +
                                "                }\n" +
                                "                y = card(y, 'AMD FIDELITYFX SUPER RESOLUTION (FSR 1.0)', {1.0, 0.75, 0.3}, fsrLines, 0, {0.90, 0.18, 0.12, 0.08}, {1.0, 0.90, 0.55, 0.20})\n" +
                                "            end\n" +
                                "            y = y + pad\n" +
                                "            local bx = x0\n" +
                                "            for _, b in ipairs({wsBtn, ghBtn, updateBtn}) do\n" +
                                "                local bw = tm:MeasureStringX(UIFont.Small, b.title) + 24\n" +
                                "                if bx > x0 and bx + bw > x0 + maxW then\n" +
                                "                    bx = x0\n" +
                                "                    y = y + btnH + gap\n" +
                                "                end\n" +
                                "                bx = bx + fitButton(b, bx, y, btnH) + 12\n" +
                                "            end\n" +
                                "            self:setScrollHeight(y + btnH + pad)\n" +
                                "        end\n" +
                                "        tabs:addView('PZO', pzoPanel)\n" +
                                "    end\n" +
                                "    if not MainOptions.pzoSettingsHooked then\n" +
                                "        MainOptions.pzoSettingsHooked = true\n" +
                                "        local old_mo_create = MainOptions.create\n" +
                                "        MainOptions.create = function(self)\n" +
                                "            old_mo_create(self)\n" +
                                "            injectTab(self)\n" +
                                "        end\n" +
                                "    end\n" +
                                "    if MainOptions.instance and MainOptions.instance.tabs then\n" +
                                "        injectTab(MainOptions.instance)\n" +
                                "    end\n" +
                                "end\n" +
                                "local function isMainMenuOnly(ms)\n" +
                                "    if not ms or ms.inGame then return false end\n" +
                                "    if not ms.bottomPanel or not ms.bottomPanel:getIsVisible() then return false end\n" +
                                "    if ms.mainOptions and ms.mainOptions:getIsVisible() then return false end\n" +
                                "    if ms.soloScreen and ms.soloScreen:getIsVisible() then return false end\n" +
                                "    if ms.loadScreen and ms.loadScreen:getIsVisible() then return false end\n" +
                                "    if ms.modSelect and ms.modSelect:getIsVisible() then return false end\n" +
                                "    if ms.multiplayer and ms.multiplayer:getIsVisible() then return false end\n" +
                                "    if ms.onlineCoopScreen and ms.onlineCoopScreen:getIsVisible() then return false end\n" +
                                "    if ms.workshopSubmit and ms.workshopSubmit:getIsVisible() then return false end\n" +
                                "    if ms.creditsScreen and ms.creditsScreen:getIsVisible() then return false end\n" +
                                "    if ms.charCreationMain and ms.charCreationMain:getIsVisible() then return false end\n" +
                                "    return true\n" +
                                "end\n" +
                                "local function pzoOnMainMenuEnter()\n" +
                                "    addPZOBetaToggle()\n" +
                                "    showPZOMultithreadingNotice()\n" +
                                "    addPZOSettingsTab()\n" +
                                "    if MainScreen and not MainScreen.pzoHooked then\n" +
                                "        MainScreen.pzoHooked = true\n" +
                                "        local old_prerender = MainScreen.prerender\n" +
                                "        MainScreen.prerender = function(self)\n" +
                                "            old_prerender(self)\n" +
                                "            if not self.inGame and not self.pzoBetaButton then\n" +
                                "                addPZOBetaToggle()\n" +
                                "            end\n" +
                                "            if not self.inGame and not self.pzoNoticeChecked then\n" +
                                "                self.pzoNoticeChecked = true\n" +
                                "                showPZOMultithreadingNotice()\n" +
                                "            end\n" +
                                "            if MainOptions and MainOptions.instance and MainOptions.instance.tabs and not MainOptions.instance.pzoTabAdded then\n" +
                                "                addPZOSettingsTab()\n" +
                                "            end\n" +
                                "            if self.pzoBetaButton then\n" +
                                "                local shouldShow = isMainMenuOnly(self)\n" +
                                "                if self.pzoBetaButton:getIsVisible() ~= shouldShow then\n" +
                                "                    self.pzoBetaButton:setVisible(shouldShow)\n" +
                                "                end\n" +
                                "            end\n" +
                                "        end\n" +
                                "        if MainScreen.setBottomPanelVisible then\n" +
                                "            local old_setBottom = MainScreen.setBottomPanelVisible\n" +
                                "            MainScreen.setBottomPanelVisible = function(panelSelf, visible)\n" +
                                "                old_setBottom(panelSelf, visible)\n" +
                                "                if panelSelf.parent and panelSelf.parent.pzoBetaButton then\n" +
                                "                    panelSelf.parent.pzoBetaButton:setVisible(visible and isMainMenuOnly(panelSelf.parent))\n" +
                                "                end\n" +
                                "            end\n" +
                                "        end\n" +
                                "    end\n" +
                                "end\n" +
                                "if Events and Events.OnMainMenuEnter then Events.OnMainMenuEnter.Add(pzoOnMainMenuEnter) end\n" +
                                "local function pzoOnResolutionChange()\n" +
                                "    if MainScreen and MainScreen.instance and MainScreen.instance.pzoBetaButton then\n" +
                                "        local btn = MainScreen.instance.pzoBetaButton\n" +
                                "        btn:setY((MainScreen.instance.height or getCore():getScreenHeight()) - btn.height - 18)\n" +
                                "    end\n" +
                                "    if MainScreen and MainScreen.instance and MainScreen.instance.pzoNoticeModal then\n" +
                                "        local modal = MainScreen.instance.pzoNoticeModal\n" +
                                "        local scrW = getCore():getScreenWidth()\n" +
                                "        local scrH = getCore():getScreenHeight()\n" +
                                "        modal:setX((scrW - modal:getWidth()) / 2)\n" +
                                "        modal:setY((scrH - modal:getHeight()) / 2)\n" +
                                "    end\n" +
                                "    if MainOptions and MainOptions.instance and MainOptions.instance.tabs and not MainOptions.instance.pzoTabAdded then\n" +
                                "        addPZOSettingsTab()\n" +
                                "    end\n" +
                                "end\n" +
                                "if Events and Events.OnResolutionChange then Events.OnResolutionChange.Add(pzoOnResolutionChange) end\n" +
                                "addPZOSettingsTab()\n" +
                                "if MPOptim and MPOptim.Config and MPOptim.Config.Load and MPOptim.Config.SyncToEngine then\n" +
                                "    MPOptim.Config.Load()\n" +
                                "    MPOptim.Config.SyncToEngine()\n" +
                                "end\n";

                            if (runLua(env, luaCode, "PZOBetaUI")) {
                                PZOLogger.success("[PZO Kahlua Bridge] Main Menu Beta Opt-In Tickbox UI injected into Kahlua via protectedCall");
                            }
                        } catch (Throwable t) {
                            PZOLogger.warn("[PZO Kahlua Bridge] Main Menu Beta UI injection notice: " + t.getMessage());
                        }
                        // Warns on the main menu if the Lua mod is on but its Lua never loaded
                        try {
                            LuaModGuard.showNotice(env, "notloaded");
                            if (LuaModGuard.takeAutoEnabledNotice()) LuaModGuard.showNotice(env, "autoenabled");
                        } catch (Throwable t) {
                            PZOLogger.warn("[PZO Kahlua Bridge] Lua mod notice: " + t.getMessage());
                        }
                        }
                    }
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Kahlua Bridge] Table binding warning: " + t.getMessage());
            }

            if (!withUi) {
                globalsEnv = env;
                PZOLogger.info("[PZO Kahlua Bridge] PZOEngine globals bound into a new Lua state before mods load");
                return true;
            }
            boundEnv = env;
            PZOLogger.success("[PZO Kahlua Bridge] Native Java methods and PZOEngine globals bound to LuaManager.env");
                        return true;
        }
        return false;
    }

    // LuaManager.env exists before LuaEventManager has added every event to the Events table, so injecting as soon as
    // env is non-null can hit a nil Events.OnMainMenuEnter
    /** Compiles and runs a Lua chunk in env. Game thread only. True once it ran. */
    static boolean runLua(Object env, String code, String chunkName) throws Exception {
        Class<?> lmClass = Class.forName("zombie.Lua.LuaManager");
        Class<?> compilerClass = Class.forName("se.krka.kahlua.luaj.compiler.LuaCompiler");
        Method loadstringMethod = compilerClass.getMethod("loadstring", String.class, String.class, Class.forName("se.krka.kahlua.vm.KahluaTable"));
        Object closure = loadstringMethod.invoke(null, code, chunkName, env);
        if (closure == null) return false;
        try {
            Field protoField = closure.getClass().getField("prototype");
            LuaSource.ensureDebugSource(protoField.get(closure), "media/lua/client/OptionScreens/MainScreen.lua");
        } catch (Throwable ignored) {}
        Object caller = lmClass.getField("caller").get(null);
        Object thread = lmClass.getField("thread").get(null);
        if (caller == null || thread == null) return false;
        Method protCall = caller.getClass().getMethod("protectedCall", Class.forName("se.krka.kahlua.vm.KahluaThread"), Object.class, Object[].class);
        protCall.invoke(caller, thread, closure, new Object[0]);
        return true;
    }

    static boolean areLuaEventsRegistered(Object env) {
        try {
            Method envGet = env.getClass().getMethod("rawget", Object.class);
            Object events = envGet.invoke(env, "Events");
            if (events == null) return false;
            Method eventsGet = events.getClass().getMethod("rawget", Object.class);
            return eventsGet.invoke(events, "OnMainMenuEnter") != null
                && eventsGet.invoke(events, "OnResolutionChange") != null;
        } catch (Throwable t) {
            return false;
        }
    }
}


