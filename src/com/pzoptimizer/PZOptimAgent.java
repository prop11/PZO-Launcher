package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;

import java.io.*;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

/** JVM agent entry point: registers the transformer that applies PZO's engine patches. */
public class PZOptimAgent {
    private static volatile Instrumentation instrumentationInstance = null;

    // Every class transformSpecific patches. Another agent (ZombieBuddy and its Java mods) can load any of them before
    // my transformer exists, and a class loaded that early only gets my patch if I retransform it here.
    // Patched classes that get new fields, so a retransform can't patch them. Loaded before my transformer, their
    // feature stays off; this list is only there to say so in the log.
    private static final java.util.Set<String> LATE_ONLY_TARGETS = java.util.Set.of(
        "se.krka.kahlua.vm.Prototype", "se.krka.kahlua.integration.expose.LuaJavaInvoker",
        "se.krka.kahlua.integration.expose.MultiLuaJavaInvoker",
        "zombie.iso.IsoObject", "zombie.core.rendering.ShaderPropertyBlock");

    private static final java.util.Set<String> EARLY_TARGETS = java.util.Set.of(
        "se.krka.kahlua.j2se.KahluaTableImpl", "se.krka.kahlua.vm.KahluaThread", "zombie.FileGuidTable", "zombie.debug.DebugLogStream", "zombie.ZomboidFileSystem", "zombie.ai.StateMachine",
        "zombie.core.skinnedmodel.advancedanimation.AnimState",
        "zombie.characters.Stats", "zombie.characters.WornItems.WornItems", "zombie.core.opengl.ShaderProgram",
        "zombie.core.skinnedmodel.model.Model", "zombie.core.skinnedmodel.population.OutfitManager", "zombie.network.CoopMaster",
        "zombie.gameStates.GameLoadingState", "zombie.gameStates.GameLoadingState$1",
        "zombie.iso.worldgen.zombie.ClosestSelectionType$1", "zombie.iso.worldgen.zombie.ClosestSelectionType$2",
        "zombie.iso.worldgen.zombie.ClosestSelectionType$3", "zombie.iso.FishSchoolManager", "zombie.iso.IsoWorld$CompScoreToPlayer", "zombie.FliesSound$ChunkLevelData",
        "zombie.GameProfiler", "zombie.GameWindow", "zombie.Lua.Event", "zombie.Lua.LuaManager",
        "zombie.MovingObjectUpdateScheduler", "zombie.MovingObjectUpdateSchedulerUpdateBucket", "zombie.ai.ZombieGroupManager",
        "zombie.WorldSoundManager", "zombie.buildingRooms.BuildingRoomsEditor", "zombie.characters.IsoGameCharacter",
        "zombie.characters.IsoPlayer", "zombie.characters.IsoZombie", "zombie.characters.ZombieVocalsManager",
        "zombie.characters.action.conditions.CharacterVariableCondition", "zombie.characters.animals.AnimalManagerMain",
        "zombie.characters.animals.IsoAnimal",
        "zombie.characters.ecs.ECSComponent", "zombie.characters.ecs.ECSEntity",
        "zombie.core.SpriteRenderer", "zombie.core.SpriteRenderer$RingBuffer", "zombie.core.sprite.SpriteRendererStates",
        "zombie.core.VBO.GLVertexBufferObject", "zombie.core.opengl.RenderThread", "zombie.core.opengl.ShaderUnit",
        "zombie.core.opengl.VBORenderer", "zombie.core.physics.WorldSimulation",
        "zombie.core.properties.PropertyContainer", "zombie.core.skinnedmodel.DeadBodyAtlas$RenderJob", "zombie.core.skinnedmodel.HelperFunctions",
        "zombie.core.skinnedmodel.advancedanimation.AnimatedModel$AnimatedModelInstanceRenderData",
        "zombie.core.skinnedmodel.advancedanimation.AnimationVariableHandlePool", "zombie.core.skinnedmodel.advancedanimation.AnimationVariableSlot",
        "zombie.core.skinnedmodel.animation.AnimationPlayer", "zombie.core.skinnedmodel.model.VertexBufferObject",
        "zombie.core.skinnedmodel.model.FileTask_AbstractLoadModel",
        "zombie.core.skinnedmodel.model.ModelSlotRenderData", "zombie.core.skinnedmodel.model.ModelInstance",
        "zombie.core.skinnedmodel.model.ModelInstanceRenderData",
        "zombie.core.skinnedmodel.model.SkinningBoneHierarchy", "zombie.core.textures.TextureDraw",
        "zombie.core.skinnedmodel.population.PopTemplateManager", "zombie.core.textures.Texture",
        "zombie.core.textures.TextureID", "zombie.core.textures.TextureIDAssetManager", "zombie.core.textures.MultiTextureFBO2",
        "zombie.asset.FileTask_LoadPackImage", "zombie.entity.GameEntity",
        "zombie.entity.UsingPlayerUpdateSystem", "zombie.entity.components.spriteconfig.SpriteConfig",
        "zombie.fileSystem.FileSystemImpl", "zombie.fileSystem.TexturePackDevice", "zombie.gameStates.IngameState",
        "zombie.iso.ChunkSaveWorker", "zombie.iso.IsoCell", "zombie.iso.IsoChunk", "zombie.iso.IsoChunkLevel", "zombie.iso.IsoChunkMap",
        "zombie.iso.IsoDepthHelper", "zombie.iso.IsoDirections", "zombie.iso.IsoGridSquare", "zombie.iso.IsoMetaGrid",
        "zombie.iso.IsoMovingObject", "zombie.iso.IsoObject", "zombie.iso.IsoPuddles", "zombie.iso.IsoWorld", "zombie.iso.PuddlesShader",
        "zombie.iso.weather.WeatherShader",
        "zombie.core.skinnedmodel.animation.AnimationPlayer$SkinTransformData",
        "zombie.iso.LightingJNI", "zombie.iso.LightingJNI$JNILighting", "zombie.iso.LotHeader", "zombie.iso.PlayerCamera",
        "zombie.iso.WorldStreamer", "zombie.iso.fboRenderChunk.FBORenderCell",
        "zombie.iso.fboRenderChunk.FBORenderChunk", "zombie.iso.fboRenderChunk.FBORenderChunkManager",
        "zombie.iso.fboRenderChunk.FBORenderCutaways",
        "zombie.iso.fboRenderChunk.FBORenderLevels", "zombie.iso.fboRenderChunk.FBORenderLevels$NLevels",
        "zombie.iso.objects.IsoLightSwitch", "zombie.iso.objects.IsoTree", "zombie.iso.sprite.IsoSprite",
        "zombie.iso.weather.fx.ParticleRectangle", "zombie.iso.weather.fx.WeatherParticleDrawer",
        "zombie.pathfind.PolygonalMap2", "zombie.pathfind.nativeCode.PathfindNative",
        "zombie.pathfind.nativeCode.PathfindNativeThread", "zombie.popman.ZombiePopulationManager",
        "zombie.scripting.ScriptManager", "zombie.scripting.ScriptParser",
        "zombie.scripting.objects.ScriptModule", "zombie.scripting.objects.Item", "zombie.scripting.ScriptBucket", "zombie.scripting.ScriptBucket$Template",
        "zombie.tileDepth.TileGeometryFile$Tileset",
        "zombie.tileDepth.TileDepthTexture", "zombie.tileDepth.TileDepthTextures$LoadTask", "zombie.vehicles.BaseVehicle");

    public static void premain(String agentArgs, Instrumentation inst) {
        if (instrumentationInstance != null) return;
        instrumentationInstance = inst;
        StartupTimer.begin("PZO premain");
        if (IncompatibleModGuard.isPzOptimizationInstalled()) {
            IncompatibleModGuard.reportAndWarn();
            PZOLogger.warn("[PZO Agent] Incompatible mod installed: no transformer registered, agent idle.");
            return;
        }
        if (!StartupIntegrity.verify()) {
            StartupIntegrity.reportAndStandDown();
            PZOLogger.warn("[PZO Agent] Startup check failed: no transformer registered, agent idle.");
            return;
        }
        if (BenchConfig.isStockBaselineRequested() || SlowCheckState.stockLaunch()) {
            // Only the benchmark's render thread timer goes in, so stock and PZO runs get measured the same way
            inst.addTransformer(new java.lang.instrument.ClassFileTransformer() {
                @Override
                public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                        ProtectionDomain pd, byte[] classfileBuffer) {
                    return "zombie/core/opengl/RenderThread".equals(className)
                        ? AsmSupport.transform(classfileBuffer, loader, "RenderThread timing", GpuFrameTimer::patch) : null;
                }
            });
            PZOLogger.info("[PZO Agent] Stock baseline benchmark run: only the benchmark frame timer is registered.");
            // The macOS launcher skips PZOEntrypoint, so the slowdown check's main loop tick goes in from here too
            if (SlowCheckState.stockLaunch()) EngineThreadGovernor.ensureQueueHook();
            return;
        }
        if (LuaModGuard.shouldStandDown()) {
            LuaModGuard.reportAndStandDown();
            PZOLogger.warn("[PZO Agent] Lua mod not installed or not enabled: no transformer registered, agent idle.");
            return;
        }
        PZOLogger.info("[PZO Agent] Build 42 JVM Instrumentation Agent Active");

        try {
            // Load this before the transformer exists, since it calls into it for every class
            ClassSightings.note("");
            Extensions.pzoeStatus();
            LaunchOptimization.capture();
            if (LaunchOptimization.ANIMAL_LOS_INDEX.enabled()) AnimalLosIndex.initialize(inst);
            inst.addTransformer(new EngineTransformer(IncompatibleModGuard.clearance()), true);
            PZOLogger.success("[PZO Agent] Bytecode Transformer registered successfully");
            // Extensions load after the transformer: their init pulls in IsoGameCharacter, IsoZombie, IsoPlayer and
            // others, which loaded stock and only got a retransform (no new fields) when this ran first. Classes they
            // load here miss the extension's own transform and come back through earlyTargets below.
            Extensions.load(inst);

            if (inst.isRetransformClassesSupported()) {
                Class<?>[] loaded = inst.getAllLoadedClasses();
                // Before anything below loads it through the transformer: a Prototype already here has no compiler
                // field, so KahluaThread's hook must not read it
                for (Class<?> c : loaded) {
                    if ("se.krka.kahlua.vm.Prototype".equals(c.getName())) LuaJitPatch.prototypeStock = true;
                }
                for (Class<?> c : loaded) {
                    // Retransforming KahluaThread verifies it, and the classes that loads skip every transformer, so
                    // Prototype would lose its fields; load these now, through the transformer
                    if (!"se.krka.kahlua.vm.KahluaThread".equals(c.getName())) continue;
                    for (String late : LATE_ONLY_TARGETS) {
                        try {
                            Class.forName(late, false, c.getClassLoader());
                        } catch (Throwable ignored) {}
                    }
                }
                for (Class<?> c : loaded) {
                    String name = c.getName();
                    if (EARLY_TARGETS.contains(name) || Extensions.earlyTargets().contains(name)) {
                        try {
                            inst.retransformClasses(c);
                            PZOLogger.success("[PZO Agent] Retransformed early-loaded class: " + name);
                        } catch (Throwable t) {
                            PZOLogger.warn("[PZO Agent] Notice during retransformation of " + name + ": " + t.getMessage());
                        }
                    } else if (LATE_ONLY_TARGETS.contains(name)) {
                        PZOLogger.warn("[PZO Agent] " + name + " was loaded before PZO (another agent or Java mod) and"
                            + " needs new fields, so it stays stock and the features that use it stand down");
                    }
                }
            }
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Agent] Notice on transformer registration: " + t.getMessage());
        }
        StartupTimer.step("transformer and early retransforms");

        try {
            HotSpotJITCompilerTuner.tuneRuntimeProperties();
            WorldUpscalerGovernor.checkLaunchParams(null);
            PZOEngineBridge.initialize();
            EngineThreadGovernor.ensureQueueHook();
            HighPrecisionTimer.initialize();
        } catch (Throwable ignored) {}
        StartupTimer.step("engine bridge and timers");

        PZOLogger.success("[PZO Agent] Live Bytecode Instrumentation engine attached");

        try {
            JavaModLoader.loadMods(inst);
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Agent] Notice during Java mod discovery: " + t.getMessage());
        }
        StartupTimer.step("Java mod scan");
    }

    /**
     * For a class that got loaded in the middle of another class's patch (ASM's frame computation loads it), which the
     * transformer never sees, so it runs stock. A body-only patch can still go in with a retransform.
     */
    public static boolean retransformLate(Class<?> c) {
        Instrumentation inst = instrumentationInstance;
        if (inst == null || c == null || !inst.isModifiableClass(c)) return false;
        try {
            inst.retransformClasses(c);
            PZOLogger.info("[PZO Agent] Retransformed late: " + c.getName());
            return true;
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Agent] Late retransform of " + c.getName() + " failed: " + t);
            return false;
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }

    public static Instrumentation getInstrumentation() {
        return instrumentationInstance;
    }

    private static volatile boolean fsrRenderScaleHooks = false;

    /**
     * Installs the FSR render-scale hooks. ProjectZomboid64.exe only passes Steam launch options to main(), not the
     * JVM, so I usually first see -pzo_fsr in PZOEntrypoint.main after the agent has started. zombie.* classes already
     * loaded by then get retransformed so they're hooked too.
     */
    public static synchronized void enableRenderScaleHooks() {
        if (fsrRenderScaleHooks) return;
        Instrumentation inst = instrumentationInstance;
        if (inst == null) {
            PZOLogger.warn("[PZO Agent] -pzo_fsr requested but the instrumentation agent is not attached - FSR unavailable");
            return;
        }
        fsrRenderScaleHooks = true;
        WorldRenderScale.markInstalled();
        int retransformed = 0;
        if (inst.isRetransformClassesSupported()) {
            List<Class<?>> loaded = new ArrayList<>();
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (c.getName().startsWith("zombie.") && inst.isModifiableClass(c) && EngineTransformer.usesRenderScaleCalls(c)) {
                    loaded.add(c);
                }
            }
            for (Class<?> c : loaded) {
                try {
                    inst.retransformClasses(c);
                    retransformed++;
                } catch (Throwable t) {
                    PZOLogger.warn("[PZO Agent] FSR retransform notice for " + c.getName() + ": " + t.getMessage());
                }
            }
        }
        PZOLogger.success("[PZO Agent] -pzo_fsr: world render-scale hooks installed (" + retransformed + " already-loaded game classes rechecked)");
        MissedClasses.sweep("after the FSR recheck");
    }

    private static volatile boolean bytecodeBloodCap = true;

    public static boolean isBytecodeBloodCap() {
        return bytecodeBloodCap;
    }

    public static void setBytecodeBloodCap(boolean enabled) {
        bytecodeBloodCap = enabled;
        BloodCapGovernor.setMasterEnabled(enabled);
    }

    static class EngineTransformer implements ClassFileTransformer {
        private static final boolean CACHE_TEXTURE_FILTERS = LaunchOptimization.TEXTURE_FILTER_CACHE.enabled();
        private final boolean live;

        EngineTransformer(Object token) {
            live = IncompatibleModGuard.cleared(token);
            MissedClasses.armed = live;
        }

        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                 ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            if (!live) return null;
            MissedClasses.seen(className);
            if (classBeingRedefined == null) HotPathTrims.noteClass(className, classfileBuffer);
            if (className != null && className.startsWith("reallimbs/")) {
                RealLimbsCompat.noteLoader(loader);
                return null;
            }
            if (className != null && classBeingRedefined == null && !className.startsWith("zombie/")
                    && !className.startsWith("com/pzoptimizer/")) {
                ClassSightings.note(className, loader);
                ZombieBuddyCompat.noteClassLoad(className);
            }
            if (classBeingRedefined == null) ClassWarmup.record(className, loader);
            if (className != null && classfileBuffer != null && SharedPatchTakeover.isBridgeClass(className)) {
                byte[] guarded = SharedPatchTakeover.transformBridges(loader, className, classfileBuffer);
                if (guarded != null) return guarded;
            }
            AsmSupport.REDEFINING.set(classBeingRedefined);
            byte[] specific;
            try {
                specific = transformSpecific(loader, className, classfileBuffer);
                if (AhriOpaqueModelPatch.OWNER.equals(className) && classfileBuffer != null
                        && LaunchOptimization.AHRI_OPAQUE_MODELS.enabled()) {
                    byte[] opaque = AhriOpaqueModelPatch.transform(classfileBuffer,
                        specific != null ? specific : classfileBuffer, loader);
                    if (opaque != null) specific = opaque;
                    byte[] vehicles = AsmSupport.transform(specific != null ? specific : classfileBuffer, loader,
                        "Ahri vehicle batch", AhriModelSubmissionPatch::slot);
                    if (vehicles != null) specific = vehicles;
                }
                if ((AhriModelSubmissionPatch.MODEL.equals(className) || AhriModelSubmissionPatch.ANIMATED.equals(className))
                        && classfileBuffer != null && LaunchOptimization.AHRI_OPAQUE_MODELS.enabled()) {
                    byte[] submitted = AhriModelSubmissionPatch.transform(className,
                        specific != null ? specific : classfileBuffer, loader);
                    if (submitted != null) specific = submitted;
                }
                if (className != null && classfileBuffer != null && ScriptSplit.TARGETS.contains(className)) {
                    byte[] split = AsmSupport.transform(specific != null ? specific : classfileBuffer, loader,
                        "script delimiter split", ScriptSplit::patch);
                    if (split != null) specific = split;
                }
                if (AhriCompositionPatch.GENERATE && className != null && classfileBuffer != null && AhriFrameCapPatch.TARGETS.contains(className)) {
                    byte[] capped = AsmSupport.transform(specific != null ? specific : classfileBuffer, loader,
                        "frame generation FPS limit", AhriFrameCapPatch::patch);
                    if (capped != null) specific = capped;
                }
            } finally {
                AsmSupport.REDEFINING.remove();
            }
            byte[] ext = Extensions.postTransform(loader, className, specific != null ? specific : classfileBuffer);
            if (ext != null) specific = ext;
            // PZOE's filter writes go through the cache too: its bloom changes the game's world texture filter
            if (CACHE_TEXTURE_FILTERS && className != null && classfileBuffer != null
                    && className.startsWith("com/pzoptimizer/pzoe/")) {
                byte[] filters = redirectTextureFilterWrites(specific != null ? specific : classfileBuffer);
                if (filters != null) specific = filters;
            }
            if (className != null && classfileBuffer != null && className.startsWith("zombie/")) {
                if (CACHE_TEXTURE_FILTERS) {
                    byte[] filters = redirectTextureFilterWrites(specific != null ? specific : classfileBuffer);
                    if (filters != null) specific = filters;
                }
                if (AhriCompositionPatch.ON) {
                    byte[] blended = redirectBlendCalls(specific != null ? specific : classfileBuffer);
                    if (blended != null) specific = blended;
                }
                if (fsrRenderScaleHooks) {
                    byte[] scaled = applyRenderScaleRedirects(className, specific != null ? specific : classfileBuffer);
                    if (scaled != null) specific = scaled;
                }
            }
            RewriteLog.note(className, classfileBuffer, specific);
            return specific;
        }

        private static final String RS = "com/pzoptimizer/WorldRenderScale";

        // {owner, name, desc, wrapper}: every LWJGL entry point the game uses for pixel-space state, from a scan of
        // projectzomboid.jar. Wrappers are static with the same descriptor.
        private static final String[][] RENDER_SCALE_REDIRECTS = {
            {"org/lwjgl/opengl/GL11", "glViewport", "(IIII)V", "glViewport"},
            {"org/lwjgl/opengl/GL30", "glViewport", "(IIII)V", "glViewport"},
            {"org/lwjgl/opengl/GL43", "glViewport", "(IIII)V", "glViewport"},
            {"org/lwjgl/opengl/GL11", "glScissor", "(IIII)V", "glScissor"},
            {"org/lwjgl/opengl/GL11", "glPushAttrib", "(I)V", "glPushAttrib"},
            {"org/lwjgl/opengl/GL43", "glPushAttrib", "(I)V", "glPushAttrib"},
            {"org/lwjgl/opengl/GL11", "glPopAttrib", "()V", "glPopAttrib"},
            {"org/lwjgl/opengl/GL43", "glPopAttrib", "()V", "glPopAttrib"},
            {"org/lwjgl/opengl/GL11", "glGetIntegerv", "(I[I)V", "glGetIntegerv"},
            {"org/lwjgl/opengl/GL11", "glGetIntegerv", "(ILjava/nio/IntBuffer;)V", "glGetIntegerv"},
            {"org/lwjgl/opengl/GL30", "glBindFramebuffer", "(II)V", "glBindFramebuffer"},
            {"org/lwjgl/opengl/GL30C", "glBindFramebuffer", "(II)V", "glBindFramebuffer"},
            {"org/lwjgl/opengl/GL43", "glBindFramebuffer", "(II)V", "glBindFramebuffer"},
            {"org/lwjgl/opengl/GL44", "glBindFramebuffer", "(II)V", "glBindFramebuffer"},
            {"org/lwjgl/opengl/ARBFramebufferObject", "glBindFramebuffer", "(II)V", "glBindFramebuffer"},
            {"org/lwjgl/opengl/EXTFramebufferObject", "glBindFramebufferEXT", "(II)V", "glBindFramebufferEXT"},
            {"org/lwjgl/opengl/GL30", "glBlitFramebuffer", "(IIIIIIIIII)V", "glBlitFramebuffer"},
            {"org/lwjgl/opengl/GL30C", "glBlitFramebuffer", "(IIIIIIIIII)V", "glBlitFramebuffer"},
            {"org/lwjgl/opengl/GL43", "glBlitFramebuffer", "(IIIIIIIIII)V", "glBlitFramebuffer"},
            {"org/lwjgl/opengl/GL44", "glBlitFramebuffer", "(IIIIIIIIII)V", "glBlitFramebuffer"},
            {"org/lwjgl/opengl/GL20", "glShaderSource", "(ILjava/lang/CharSequence;)V", "glShaderSource"},
            {"org/lwjgl/opengl/GL20", "glUseProgram", "(I)V", "glUseProgram"},
            {"org/lwjgl/opengl/GL43", "glUseProgram", "(I)V", "glUseProgram"},
            {"org/lwjgl/opengl/GL20", "glLinkProgram", "(I)V", "glLinkProgram"},
        };

        /**
         * Only classes with a call the FSR hooks redirect get retransformed: every retransform is verified, and the
         * classes verification loads skip the transformer and run stock. Unreadable class files count as a match.
         */
        static boolean usesRenderScaleCalls(Class<?> c) {
            byte[] b;
            ClassLoader l = c.getClassLoader();
            String res = c.getName().replace('.', '/') + ".class";
            try (InputStream in = l != null ? l.getResourceAsStream(res) : ClassLoader.getSystemResourceAsStream(res)) {
                if (in == null) return true;
                b = in.readAllBytes();
            } catch (Throwable t) {
                return true;
            }
            if (containsAscii(b, "RenderOffScreenBuffer")) return true;
            for (String[] r : RENDER_SCALE_REDIRECTS) {
                if (containsAscii(b, r[1]) && containsAscii(b, r[0])) return true;
            }
            return false;
        }

        private static boolean containsAscii(byte[] haystack, String needle) {
            return text(haystack).contains(needle);
        }

        // The JVM has a fast String search even before any of my code is compiled; a byte loop cost a second at start
        private static final ThreadLocal<Object[]> LAST_TEXT = ThreadLocal.withInitial(() -> new Object[2]);

        private static String text(byte[] b) {
            Object[] last = LAST_TEXT.get();
            if (last[0] instanceof java.lang.ref.WeakReference<?> r && r.get() == b) return (String) last[1];
            String s = new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
            last[0] = new java.lang.ref.WeakReference<>(b);
            last[1] = s;
            return s;
        }

        private byte[] redirectTextureFilterWrites(byte[] original) {
            if (!containsAscii(original, "glTexParameteri") && !containsAscii(original, "glTextureParameteri")) return null;
            byte[] result = original;
            String owner = "com/pzoptimizer/TextureFilterCache";
            for (String gl : new String[] {"GL11", "GL11C", "GL30", "GL43", "GL44", "GL45", "GL45C"}) {
                byte[] patched = redirectCallSites(result, 0xB8, "org/lwjgl/opengl/" + gl, "glTexParameteri",
                    "(III)V", owner, "glTexParameteri", "(III)V", null);
                if (patched != null) result = patched;
            }
            for (String gl : new String[] {"GL45", "GL45C", "ARBDirectStateAccess"}) {
                byte[] patched = redirectCallSites(result, 0xB8, "org/lwjgl/opengl/" + gl, "glTextureParameteri",
                    "(III)V", owner, "glTextureParameteri", "(III)V", null);
                if (patched != null) result = patched;
            }
            return result == original ? null : result;
        }

        private byte[] redirectBlendCalls(byte[] original) {
            if (!containsAscii(original, "glBlendFunc")) return null;
            byte[] result = original;
            for (String gl : new String[] {"GL11", "GL14", "GL30", "GL32", "GL33", "GL43", "GL44", "GL11C", "GL14C"}) {
                for (String[] call : new String[][] {{"glBlendFunc", "(II)V"}, {"glBlendFuncSeparate", "(IIII)V"}}) {
                    byte[] patched = redirectCallSites(result, 0xB8, "org/lwjgl/opengl/" + gl, call[0], call[1],
                        "com/pzoptimizer/AhriBlend", call[0], call[1], null);
                    if (patched != null) result = patched;
                }
            }
            return result == original ? null : result;
        }

        private byte[] applyRenderScaleRedirects(String className, byte[] b) {
            byte[] current = b;
            boolean changed = false;
            int sites = 0;
            for (String[] r : RENDER_SCALE_REDIRECTS) {
                if (!containsAscii(current, r[1]) || !containsAscii(current, r[0])) continue;
                byte[] next = redirectCallSites(current, 0xB8, r[0], r[1], r[2], RS, r[3], r[2], null);
                if (next != null) {
                    current = next;
                    changed = true;
                    sites++;
                }
            }
            // The composite hook queues the FSR pass before every world -> screen blit
            if (containsAscii(current, "RenderOffScreenBuffer")) {
                byte[] next = redirectCallSites(current, 0xB6, "zombie/core/Core", "RenderOffScreenBuffer", "()V",
                    "com/pzoptimizer/WorldUpscalerGovernor", "renderOffScreenBuffer", "(Ljava/lang/Object;)V", null);
                if (next != null) {
                    current = next;
                    changed = true;
                    sites++;
                }
            }
            if (changed) {
                PZOLogger.info("[PZO Agent] FSR render-scale hooks: " + className + " (" + sites + " call types)");
            }
            return changed ? current : null;
        }

        private byte[] transformSpecific(ClassLoader loader, String className, byte[] classfileBuffer) {
            if ("zombie/core/textures/TextureID".equals(className) && classfileBuffer != null) {
                byte[] upload = TexturePackDiskCache.ENABLED ? AsmSupport.transform(classfileBuffer, loader,
                    "texture pack BC3 upload", TexturePackDiskCache::patchUpload) : null;
                if (!CACHE_TEXTURE_FILTERS) return upload;
                byte[] filters = AsmSupport.transform(upload != null ? upload : classfileBuffer, loader,
                    "TextureID filter cache", TextureFilterCache::patch);
                return filters != null ? filters : upload;
            }
            if ("zombie/entity/EntityBucket".equals(className) && classfileBuffer != null
                    && LaunchOptimization.INDEXED_ENTITY_BUCKETS.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "EntityBucket indexed removal",
                    IndexedEntityBucketArray::patch);
            }
            if (MultiplayerClothingFix.WORN_ITEMS.equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "character creation clothing item types",
                    MultiplayerClothingFix::patchWornItems);
            }
            if (CoopServerLaunch.COOP_MASTER.equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "hosted server loads PZO",
                    CoopServerLaunch::patch);
            }
            if (MultiplayerClothingFix.OUTFIT_MANAGER.equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "server zombie outfit preload",
                    MultiplayerClothingFix::patchOutfitManager);
            }
            if ("zombie/iso/IsoChunkMap".equals(className) && classfileBuffer != null) {
                byte[] base = patchIsoChunkMap(classfileBuffer, loader);
                byte[] paced = AsmSupport.transform(base != null ? base : classfileBuffer, loader,
                    "IsoChunkMap hand-off pacer", GameThreadPatches::patchChunkMap);
                if (paced != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoChunkMap.updateInternal: chunk hand-offs paced by a per-frame time budget");
                    base = paced;
                }
                byte[] dist = AsmSupport.transform(base != null ? base : classfileBuffer, loader,
                    "IsoChunkMap chunk load distance", ChunkLoadDistance::patchChunkMap);
                if (dist != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoChunkMap.CalcChunkWidth: chunk load distance setting armed");
                    return dist;
                }
                return base;
            }
            if (classfileBuffer != null) {
                if ("zombie/core/SpriteRenderer$RingBuffer$StateRun".equals(className) && LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) {
                    byte[] runs = AsmSupport.transform(classfileBuffer, loader, "ordered zombie draw runs", ZombieFramePalettePatch::patchRun);
                    if (runs != null || !LaunchOptimization.ATLAS_SPRITE_BATCH.enabled()) return runs;
                }
                if ("zombie/core/SpriteRenderer$RingBuffer$StateRun".equals(className) && LaunchOptimization.ATLAS_SPRITE_BATCH.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "ordered depth atlas runs", AtlasSpriteBatch::patchRun);
                if (AtlasSpriteBatch.DRAWER.equals(className) && LaunchOptimization.ATLAS_SPRITE_BATCH.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "depth atlas upload batching", AtlasSpriteBatch::patchDrawer);
                if ("zombie/ui/UIElement".equals(className) && LaunchOptimization.RETAINED_PANEL_DRAW.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "stock panel draw retention", RetainedPanelDraw::patch);
                if ("zombie/iso/fboRenderChunk/FBORenderChunkManager".equals(className)) {
                    byte[] blood = LaunchOptimization.BLOOD_TEXTURE_APPEND.enabled()
                        ? AsmSupport.transform(classfileBuffer, loader, "first blood splat append", BloodTextureAppend::patch) : null;
                    byte[] result = blood;
                    if (LaunchOptimization.FAR_CHUNK_TARGETS.enabled()) {
                        byte[] far = AsmSupport.transform(result != null ? result : classfileBuffer, loader,
                            "far chunk texture pool", FarChunkTargets::patchManager);
                        FarChunkTargets.managerReady = far != null;
                        if (far != null) result = far;
                    }
                    if (ChunkDrawSnapshotPatch.CHECK) {
                        byte[] world = AsmSupport.transform(result != null ? result : classfileBuffer, loader,
                            "world draw chunk snapshot", ChunkDrawSnapshotPatch::patch);
                        if (world != null) result = world;
                    }
                    return result;
                }
                if ("zombie/core/skinnedmodel/ModelManager".equals(className) && LaunchOptimization.RESIDENT_PUDDLES.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "resident puddle geometry", ResidentPuddles::patch);
                if ("zombie/iso/weather/fog/ImprovedFogDrawer".equals(className) && LaunchOptimization.ONE_PASS_FOG.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "one-pass quarter-size fog", OnePassFogPatch::patch);
                if ("zombie/iso/weather/fog/ImprovedFogDrawer".equals(className) && LaunchOptimization.HALF_RESOLUTION_FOG.enabled())
                    return AsmSupport.transform(classfileBuffer, loader, "half-resolution fog", HalfResolutionFog::patch);
                if ("zombie/core/skinnedmodel/shader/Shader".equals(className) && LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) {
                    byte[] palette = AsmSupport.transform(classfileBuffer, loader, "ordered zombie frame palettes", ZombieFramePalettePatch::patch);
                    ZombieFramePalettePatch.installed = palette != null;
                    return palette;
                }
                if (ZombieFramePalettePatch.PALETTE_OWNER.equals(className) && LaunchOptimization.bakedPosesEnabled()) {
                    byte[] baked = AsmSupport.transform(classfileBuffer, loader, "lazy baked pose palettes", ZombieFramePalettePatch::patchPaletteInit);
                    ZombieFramePalettePatch.paletteInitInstalled = baked != null;
                    return baked;
                }
                if ("zombie/core/skinnedmodel/model/Model".equals(className)) {
                    if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) {
                        byte[] draw = AsmSupport.transform(classfileBuffer, loader, "ordered zombie instancing",
                            ZombieFramePalettePatch::patchOrderedDraw);
                        ZombieFramePalettePatch.drawInstalled = draw != null;
                        byte[] runs = AsmSupport.transform(draw != null ? draw : classfileBuffer, loader,
                            "ordered cross-character zombie draws", ZombieModelBatch::patchModel);
                        ZombieModelBatch.orderedModelHooked = runs != null;
                        if (runs != null) draw = runs;
                        if (LaunchOptimization.bakedPosesEnabled()) {
                            byte[] readers = AsmSupport.transform(draw != null ? draw : classfileBuffer, loader,
                                "stock baked-pose fallback readers", ZombieFramePalettePatch::patchPaletteReaders);
                            ZombieFramePalettePatch.paletteReadersInstalled = readers != null;
                            if (readers != null) draw = readers;
                        }
                        byte[] ahead = patchModelShadersAhead(draw != null ? draw : classfileBuffer, loader);
                        return ahead != null ? ahead : draw;
                    }
                    if (ZombieModelBatch.legacyEnabled()) {
                        byte[] draw = AsmSupport.transform(classfileBuffer, loader, "zombie model batching", ZombieModelBatch::patchModel);
                        byte[] ahead = patchModelShadersAhead(draw != null ? draw : classfileBuffer, loader);
                        return ahead != null ? ahead : draw;
                    }
                }
                if (ChunkOpenGLBackendPatch.COMMAND.equals(className)) {
                    byte[] draw = null;
                    if (ZombieModelBatch.passHookEnabled()) {
                        draw = AsmSupport.transform(classfileBuffer, loader, "instanced zombie queue flush", ZombieModelBatch::patchTextureDraw);
                        if (draw != null) ZombieModelBatch.flushHooked = true;
                    }
                    if (LaunchOptimization.CHAR_DRAW_PREP.enabled()) {
                        byte[] prep = CharDrawPatch.transform(className, classfileBuffer, draw != null ? draw : classfileBuffer, loader);
                        if (prep != null) draw = prep;
                    }
                    if (LaunchOptimization.CHUNK_OPENGL_BACKEND.enabled()) {
                        byte[] chunk = ChunkOpenGLBackendPatch.transformCommand(classfileBuffer, draw != null ? draw : classfileBuffer, loader);
                        if (chunk != null) draw = chunk;
                    }
                    return draw;
                }
                if (CharDrawPatch.MODEL.equals(className) && LaunchOptimization.CHAR_DRAW_PREP.enabled()) {
                    return CharDrawPatch.transform(className, classfileBuffer, classfileBuffer, loader);
                }
                if ("zombie/core/rendering/RenderList$QueuedModelList".equals(className) && ZombieModelBatch.passHookEnabled()) {
                    byte[] queue = AsmSupport.transform(classfileBuffer, loader, "instanced zombie shader selection", ZombieModelBatch::patchQueue);
                    if (queue != null) ZombieModelBatch.queueHooked = true;
                    return queue;
                }
            }
            if ("zombie/core/opengl/ShaderUnit".equals(className) && classfileBuffer != null) {
                byte[] su = AsmSupport.transform(classfileBuffer, loader, "ShaderUnit early depth", ShaderEarlyDepth::patchShaderUnit);
                if (su != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ShaderUnit: puddle early depth hook installed (GL 4.2 / ARB_conservative_depth)");
                }
                byte[] sc = AsmSupport.transform(su != null ? su : classfileBuffer, loader, "ShaderUnit shader cache", ShaderCache::patchShaderUnit);
                if (sc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ShaderUnit.compile: shader compile held for the program cache");
                    return sc;
                }
                return su;
            }
            if ("zombie/core/opengl/ShaderProgram".equals(className) && classfileBuffer != null) {
                byte[] sp = AsmSupport.transform(classfileBuffer, loader, "ShaderProgram shader cache", ShaderCache::patchShaderProgram);
                if (sp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ShaderProgram.compile: linked programs kept on disk between launches");
                }
                if (LaunchOptimization.AHRI_SHADER_UNIFORMS.enabled()) {
                    byte[] uniforms = AhriShaderUniformPatch.transform(sp != null ? sp : classfileBuffer, loader);
                    if (uniforms != null) {
                        PZOLogger.info("[Ahri] Linked shader uniform tables armed");
                        return uniforms;
                    }
                }
                return sp;
            }
            if ("zombie/core/skinnedmodel/model/Model".equals(className) && classfileBuffer != null) {
                return patchModelShadersAhead(classfileBuffer, loader);
            }
            if ("zombie/gameStates/MainScreenState".equals(className) && classfileBuffer != null) {
                byte[] menu = ServerSaveRepair.installed() ? null
                    : AsmSupport.transform(classfileBuffer, loader, "world save repair teardown", WorldSaveRepair::patchMainMenu);
                if (LaunchOptimization.NO_LOAD_FADE.enabled()) {
                    byte[] fade = AsmSupport.transform(menu != null ? menu : classfileBuffer, loader, "main menu exit without fade", BootFastPatch::patchMainMenu);
                    if (fade != null) menu = fade;
                }
                return menu;
            }
            if ("zombie/gameStates/TISLogoState".equals(className) && classfileBuffer != null && LaunchOptimization.SKIP_LOGOS.enabled())
                return AsmSupport.transform(classfileBuffer, loader, "logo screens skipped", BootFastPatch::patchLogo);
            if ("zombie/core/skinnedmodel/advancedanimation/AnimationSet".equals(className) && classfileBuffer != null
                    && LaunchOptimization.ANIM_SETS_AT_BOOT.enabled())
                return AsmSupport.transform(classfileBuffer, loader, "animation sets read at boot", BootFastPatch::patchAnimationSet);
            if ("zombie/scripting/objects/Item".equals(className) && classfileBuffer != null && LaunchOptimization.ITEM_PARAM_SWITCH.enabled()) {
                byte[] item = AsmSupport.transform(classfileBuffer, loader, "Item.DoParam switch", BootFastPatch::patchItem);
                if (item != null) PZOLogger.success("[PZO Agent] ASM-patched Item.DoParam: script names looked up instead of tested one by one");
                return item;
            }
            if (classfileBuffer != null && !ServerSaveRepair.installed()) {
                if ("zombie/world/WorldDictionary".equals(className))
                    return AsmSupport.transform(classfileBuffer, loader, "world save repair session", WorldSaveRepair::patchDictionary);
                if ("zombie/core/skinnedmodel/visual/ItemVisuals".equals(className))
                    return AsmSupport.transform(classfileBuffer, loader, "save repair clothing visuals", WorldSaveRepair::patchVisuals);
                if ("zombie/iso/objects/IsoDeadBody".equals(className)) {
                    byte[] body = AsmSupport.transform(classfileBuffer, loader, "save repair corpse clothing slots", WorldSaveRepair::patchSaveLoader);
                    if (LaunchOptimization.AHRI_GAME.enabled()) {
                        byte[] ahriBody = AhriSimPrepPatch.transformDeadBody(classfileBuffer, body, loader);
                        if (ahriBody != null) body = ahriBody;
                    }
                    return body;
                }
            } else if (classfileBuffer != null && "zombie/iso/objects/IsoDeadBody".equals(className) && LaunchOptimization.AHRI_GAME.enabled()) {
                return AhriSimPrepPatch.transformDeadBody(classfileBuffer, classfileBuffer, loader);
            }
            if (className != null && className.startsWith("zombie/iso/worldgen/zombie/ClosestSelectionType$") && classfileBuffer != null) {
                byte[] v = AsmSupport.transform(classfileBuffer, loader, "zombie density noise", VoronoiFast::patch);
                if (v != null) PZOLogger.success("[PZO Agent] ASM-patched " + className.substring(className.lastIndexOf('/') + 1) + ".getClosest: two nearest points found in one pass");
                return v;
            }
            if ("zombie/gameStates/GameLoadingState$1".equals(className) && classfileBuffer != null) {
                byte[] w = AsmSupport.transform(classfileBuffer, loader, "GameLoadingState asset wait", ModelShadersAhead::patchAssetsWait);
                if (w != null) PZOLogger.success("[PZO Agent] ASM-patched GameLoadingState loader: animal animation sets read while assets load");
                return w;
            }
            if ("zombie/gameStates/GameLoadingState".equals(className) && classfileBuffer != null) {
                byte[] gl = AsmSupport.transform(classfileBuffer, loader, "GameLoadingState shader bar", n -> {
                    boolean done = ModelShadersAhead.patchLoadingDone(n);
                    boolean bar = ShaderCacheBar.patchBeforeEndFrameUI(n, "render", "()V");
                    boolean hold = ModelShadersAhead.patchLoadingHold(n);
                    boolean load = LuaCostPatch.patchGameLoading(n);
                    return done || bar || hold || load;
                });
                if (gl != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched GameLoadingState: model shaders made ahead once loaded, progress bar armed");
                }
                if (LaunchOptimization.NO_LOAD_FADE.enabled() || LaunchOptimization.NO_INTRO_WAIT.enabled()) {
                    byte[] quick = AsmSupport.transform(gl != null ? gl : classfileBuffer, loader, "loading screen fade and intro wait", BootFastPatch::patchLoading);
                    if (quick != null) gl = quick;
                }
                return gl;
            }
            if ("fmod/fmod/FMODManager".equals(className) && classfileBuffer != null) {
                byte[] fm = AsmSupport.transform(classfileBuffer, loader, "FMODManager sound files ahead", SoundFilesAhead::patchManager);
                if (fm != null) {
                    SoundFilesAhead.markHooked();
                    PZOLogger.success("[PZO Agent] ASM-patched FMODManager.loadSound: sound files decoded ahead are handed over");
                }
                return fm;
            }
            if ("zombie/LoadGridsquarePerformanceWorkaround".equals(className) && classfileBuffer != null) {
                byte[] lr = AsmSupport.transform(classfileBuffer, loader, "LoadGridsquare loot roll pacing", LootRollPacer::patchWorkaround);
                if (lr != null) PZOLogger.success("[PZO Agent] ASM-patched LoadGridsquarePerformanceWorkaround: loot rolls spread over frames");
                return lr;
            }
            if ("zombie/iso/FishSchoolManager".equals(className) && classfileBuffer != null) {
                byte[] fs = AsmSupport.transform(classfileBuffer, loader, "FishSchoolManager.addSoundNoise", FishNoiseCache::patchFishSchoolManager);
                if (fs != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FishSchoolManager.addSoundNoise: fish points a noise scares listed per tile");
                }
                return fs;
            }
            if ("zombie/iso/IsoWorld$CompScoreToPlayer".equals(className) && classfileBuffer != null) {
                byte[] cs = AsmSupport.transform(classfileBuffer, loader, "CompScoreToPlayer score memo", CullScoreMemo::patchComparator);
                if (cs != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoWorld.CompScoreToPlayer: each zombie's cull score worked out once per sort");
                }
                return cs;
            }
            if ("zombie/characters/Stats".equals(className) && classfileBuffer != null) {
                byte[] st = AsmSupport.transform(classfileBuffer, loader, "Stats.get no boxing", HotPathTrims::patchStats);
                if (st != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched Stats.get: no boxed default per read");
                }
                return st;
            }
            if ("zombie/ai/StateMachine".equals(className) && classfileBuffer != null) {
                byte[] sm = AsmSupport.transform(classfileBuffer, loader, "StateMachine minimum level loop", HotPathTrims::patchStateMachine);
                if (sm != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched StateMachine.getMinimumSimulationLevel: no iterator per call");
                }
                return sm;
            }
            if ("zombie/iso/sprite/IsoSprite".equals(className) && classfileBuffer != null) {
                byte[] sp = AsmSupport.transform(classfileBuffer, loader, "IsoSprite translucent bake", TranslucentBake::patchSprite);
                if (sp != null) TranslucentBake.spriteHooked = true;
                if (sp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoSprite depth shader setup: baked translucent sprites keep depth on solid pixels only");
                }
                if (LaunchOptimization.DRAW_PLAN.enabled()) {
                    byte[] plan = DrawPlanPatch.transform(className, classfileBuffer, sp != null ? sp : classfileBuffer, loader);
                    if (plan != null) sp = plan;
                }
                return sp;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderCell".equals(className) && classfileBuffer != null) {
                byte[] fc = AsmSupport.transform(classfileBuffer, loader, "FBORenderCell bake budget", ChunkBakeBudget::patchRenderCell);
                if (fc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderOneLevel: lighting and cosmetic re-bakes spread over frames");
                }
                byte[] fb = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell first bake budget", FirstBakeBudgetAsm::patchRenderCell);
                if (fb != null) {
                    fc = fb;
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderOneLevel: distant first bakes may spread over frames (JVM_FirstBakeBudget)");
                }
                byte[] fw = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell fog walk", FogWalkSkipAsm::patchRenderCell);
                if (fw != null) {
                    fc = fw;
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderFog: fog rows built without the per-square walk");
                }
                byte[] fl = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell foliage LOD", FoliageLod::patchRenderCell);
                if (fl != null) {
                    byte[] treeBake = AsmSupport.transform(fl, loader, "FBORenderCell tree bake", TreeBake::patchRenderCell);
                    if (treeBake != null) {
                        fl = treeBake;
                        PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.isTreeRenderedEveryFrame: distant trees may bake (JVM_TreeBake)");
                    }
                }
                if (fl != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell layer tests: distant wind-swayed foliage baked into the chunk texture");
                    fc = fl;
                }
                byte[] tb = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell translucent bake", TranslucentBake::patchRenderCell);
                if (tb != null) TranslucentBake.cellHooked = true;
                if (tb != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderMinusFloor: baked translucent sprites drawn in colour and depth passes");
                    fc = tb;
                }
                byte[] oc = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell occlusion reuse", OcclusionReuse::patchRenderCell);
                if (oc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell occlusion: grid kept while only lighting changed");
                    fc = oc;
                }
                byte[] pf = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell puddle frame cache", PuddleFrameCache::patchRenderCell);
                if (pf != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderPuddles: puddle squares, lights and depths cached per chunk level");
                    fc = pf;
                }
                byte[] pr = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell puddle redraw", PuddleRedraw::patchRenderCell);
                if (pr != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell low-quality puddle redraw: only chunk levels with puddles, paced");
                    fc = pr;
                }
                byte[] kt = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell chunk texture keep", ChunkTextureKeep::patchRenderCell);
                if (kt != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.checkNewlyOnScreenChunks: chunk textures kept off screen and reused when the chunk comes back");
                    fc = kt;
                }
                if (ZombieModelBatch.passHookEnabled()) {
                    byte[] batch = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader,
                        "zombie model moving-object pass", ZombieModelBatch::patchCell);
                    if (batch != null) {
                        fc = batch;
                        // the instanced character program then carries PZOE's model shader patches too
                        ShaderPatchHost.generateInstanced = true;
                    }
                }
                if (LaunchOptimization.CHAR_DRAW_PREP.enabled()) {
                    byte[] prep = CharDrawPatch.transform(className, classfileBuffer, fc != null ? fc : classfileBuffer, loader);
                    if (prep != null) fc = prep;
                }
                byte[] plan = LaunchOptimization.DRAW_PLAN.enabled()
                    ? DrawPlanPatch.transform(className, classfileBuffer, fc != null ? fc : classfileBuffer, loader) : null;
                if (plan != null) fc = plan;
                byte[] tsort = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader,
                    "FBORenderCell translucent sort", TranslucentSortPatch::patch);
                if (tsort != null) {
                    fc = tsort;
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell.renderOneLevel_Translucent: see-through squares sorted on primitive keys"
                        + ((TranslucentSortPatch.lastPatched & 2) != 0 ? ", deduped with an identity set" : ""));
                }
                byte[] lists = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell mod drawing lists", ModDrawListsPatch::patchCell);
                if (lists != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCell: world drawing event, build previews and floor markers can record into their own lists (JVM_ModDrawLists)");
                    fc = lists;
                }
                // Per-object reason counting costs about half a percent of the game thread, so only when asked for
                if (BenchConfig.flag("tstats")) {
                    byte[] ts = AsmSupport.transform(fc != null ? fc : classfileBuffer, loader, "FBORenderCell translucent stats", TranslucentStats::patchRenderCell);
                    if (ts != null) {
                        TranslucentStats.active = true;
                        fc = ts;
                    }
                }
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] pre = AhriPreDrawChecksPatch.transform(classfileBuffer, fc, loader);
                    if (pre != null) fc = pre;
                }
                return fc;
            }
            if (AhriTreeBatchPatch.TREES.equals(className) && classfileBuffer != null) {
                return LaunchOptimization.AHRI_TREE_BATCHING.enabled() ? AhriTreeBatchPatch.transform(classfileBuffer, loader) : null;
            }
            if (AhriShadowBatchPatch.SHADOWS.equals(className) && classfileBuffer != null) {
                byte[] out = LaunchOptimization.AHRI_SHADOW_BATCHING.enabled()
                    ? AhriShadowBatchPatch.transform(classfileBuffer, loader) : null;
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] prep = AhriShadowPrepPatch.transform(classfileBuffer, out, loader);
                    if (prep != null) out = prep;
                }
                return out;
            }
            if (AhriVisPolyPatch.POLYGON_DATA.equals(className) && classfileBuffer != null) {
                return LaunchOptimization.AHRI_VISPOLY.enabled() ? AhriVisPolyPatch.transform(classfileBuffer, loader) : null;
            }
            if (AhriVisPolyPatch.DISPLAY.equals(className) && classfileBuffer != null
                    && (LaunchOptimization.AHRI_VISPOLY.enabled() || LaunchOptimization.AHRI_SPRITE_SHADER.enabled())) {
                return AsmSupport.transform(classfileBuffer, loader, "Ahri world buffer cleanup", AhriVisPolyPatch::patchDisplay);
            }
            if ("zombie/core/opengl/VBORenderer".equals(className) && classfileBuffer != null) {
                byte[] vb = AsmSupport.transform(classfileBuffer, loader, "VBORenderer batch size", RenderBatchPatches::patchVboRenderer);
                if (vb != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched VBORenderer: 1 MB batches instead of 4 KB (about 30x fewer flushes)");
                }
                if (LaunchOptimization.AHRI_VBO_SUBMISSION.enabled()) {
                    byte[] ahri = AhriVboSubmissionPatch.transform(vb != null ? vb : classfileBuffer, loader);
                    if (ahri != null) return ahri;
                }
                return vb;
            }
            if ("zombie/iso/weather/fx/ParticleRectangle".equals(className) && classfileBuffer != null) {
                byte[] pr = AsmSupport.transform(classfileBuffer, loader, "ParticleRectangle tiles", WeatherTileBatcher::patchParticleRectangle);
                if (pr != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ParticleRectangle.render: weather particles added once per frame as a tile");
                }
                return pr;
            }
            if ("zombie/iso/weather/fx/WeatherParticleDrawer".equals(className) && classfileBuffer != null) {
                byte[] wd = AsmSupport.transform(classfileBuffer, loader, "WeatherParticleDrawer tiles", WeatherTileBatcher::patchDrawer);
                if (wd != null) {
                    WeatherTileBatcher.drawerPatched = true;
                    PZOLogger.success("[PZO Agent] ASM-patched WeatherParticleDrawer: weather tiles drawn once per screen cell on the GPU");
                }
                byte[] base = wd != null ? wd : classfileBuffer;
                byte[] nostall = AsmSupport.transform(base, loader, "WeatherParticleDrawer live shader state", WeatherParticleGovernor::patchDrawer);
                if (nostall != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched WeatherParticleDrawer: live GL shader state checked");
                    base = nostall;
                }
                return base != classfileBuffer ? base : null;
            }
            // These add fields, so they can't go in EARLY_TARGETS (a retransform can't add fields). Loaded before my
            // transformer, they stay stock: FastJavaCalls stands down on its first call, LuaJit when it binds.
            if ("se/krka/kahlua/integration/expose/LuaJavaInvoker".equals(className) && classfileBuffer != null) {
                byte[] inv = AsmSupport.transform(classfileBuffer, loader, "LuaJavaInvoker fast Java calls", FastJavaCallsPatch::patchInvoker);
                if (inv != null) PZOLogger.success("[PZO Agent] ASM-patched LuaJavaInvoker.call: hot Lua-to-Java calls skip reflection");
                return inv;
            }
            if ("se/krka/kahlua/integration/expose/MultiLuaJavaInvoker".equals(className) && classfileBuffer != null) {
                byte[] multi = AsmSupport.transform(classfileBuffer, loader, "MultiLuaJavaInvoker fast Java calls", FastJavaCallsPatch::patchMulti);
                if (multi != null) PZOLogger.success("[PZO Agent] ASM-patched MultiLuaJavaInvoker.call: overloads picked by Kahlua's rules, then called direct");
                return multi;
            }
            if ("se/krka/kahlua/vm/Prototype".equals(className) && classfileBuffer != null) {
                byte[] proto = AsmSupport.transform(classfileBuffer, loader, "Prototype Lua compiler fields", LuaJitPatch::patchPrototype);
                if (proto != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched Prototype: room for compiled Lua functions");
                }
                return proto;
            }
            if ("se/krka/kahlua/vm/KahluaThread".equals(className) && classfileBuffer != null) {
                boolean[] done = new boolean[4];
                byte[] thread = AsmSupport.transform(classfileBuffer, loader, "KahluaThread Lua compiler hook and method lookup cache", n -> {
                    done[0] = LuaJitPatch.patchThread(n);
                    done[1] = LuaLookupPatch.patchThread(n);
                    done[2] = LuaBreakpointSkip.patchThread(n);
                    done[3] = LuaCostPatch.patchThread(n);
                    return done[0] || done[1] || done[2] || done[3];
                });
                if (thread != null && done[3]) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaThread pcall family: every Java-to-Lua call can be timed by the profiler");
                }
                if (thread != null && done[2]) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaThread.luaMainloop: -debug breakpoint lookup skipped while none are set");
                }
                if (thread != null && done[0]) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaThread.luaMainloop: hot Lua functions can run compiled"
                        + (LuaJitPatch.inlineHook ? "" : " (call-only hook: Prototype was loaded before PZO)"));
                }
                if (thread != null && done[1]) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaThread.tableget: Java method lookups are kept until a table they read changes");
                }
                return thread;
            }
            if ("se/krka/kahlua/j2se/KahluaTableImpl".equals(className) && classfileBuffer != null) {
                // Two transforms: the write watch adds a field, so it can stand down next to a mod that patches the
                // class while the rawget patch (no new members) stays
                byte[] get = AsmSupport.transform(classfileBuffer, loader, "KahluaTableImpl.rawget", GameThreadPatches::patchKahluaTable);
                if (get != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaTableImpl.rawget: one hash lookup per Lua table read");
                }
                byte[] watch = AsmSupport.transform(get != null ? get : classfileBuffer, loader, "KahluaTableImpl watched writes",
                    LuaLookupPatch::patchTable);
                if (watch != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched KahluaTableImpl writes: method lookup cache sees every change");
                    return watch;
                }
                return get;
            }
            if ("zombie/AmbientStreamManager".equals(className) && classfileBuffer != null
                && LaunchOptimization.AMBIENT_ZONE_SCAN.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "ambient audio zone update group", AmbientZoneScan::patchAmbient);
            }
            if ("zombie/audio/parameters/ParameterZone".equals(className) && classfileBuffer != null
                && LaunchOptimization.AMBIENT_ZONE_SCAN.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "ambient audio shared zone search", AmbientZoneScan::patchParameter);
            }
            if ("zombie/WorldSoundManager".equals(className) && classfileBuffer != null) {
                byte[] snd = AsmSupport.transform(classfileBuffer, loader, "WorldSoundManager.addSound", GameThreadPatches::patchWorldSound);
                if (snd != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched WorldSoundManager.addSound: chunk walk clamped to the loaded grid");
                }
                byte[] sweep = AsmSupport.transform(snd != null ? snd : classfileBuffer, loader, "WorldSoundManager.update noise sweep",
                    NoiseListSweep::patchManager);
                if (sweep != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched WorldSoundManager.update: chunk noise lists swept only when a noise expired");
                    return sweep;
                }
                return snd;
            }
            if ("zombie/characters/ecs/ECSComponent".equals(className) && classfileBuffer != null) {
                byte[] ecs = AsmSupport.transform(classfileBuffer, loader, "ECSComponent.getECSClass cache", GameThreadPatches::patchEcsComponent);
                if (ecs != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ECSComponent.getECSClass: component class walk cached per type");
                }
                return ecs;
            }
            if ("zombie/GameProfiler".equals(className) && classfileBuffer != null) {
                byte[] gp = AsmSupport.transform(classfileBuffer, loader, "GameProfiler.isValidThread", n -> {
                    boolean thread = GameThreadPatches.patchGameProfiler(n);
                    boolean fast = ThreadLocalFastPath.patchProfiler(n);
                    if (fast) PZOLogger.success("[PZO Agent] ASM-patched GameProfiler.getInstance: game thread's profiler handed back without a ThreadLocal lookup");
                    // Used to be a raw-bytes patch further down, which this branch made unreachable
                    boolean phases = PhaseProfiler.patch(n);
                    if (phases) PZOLogger.success("[PZO Agent] ASM-patched GameProfiler recorder calls: PhaseProfiler debug timing hook armed");
                    return thread || fast || phases;
                });
                if (gp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched GameProfiler.isValidThread: game threads recognised without a name scan");
                }
                return gp;
            }
            if ("zombie/iso/IsoDepthHelper".equals(className) && classfileBuffer != null) {
                byte[] dh = AsmSupport.transform(classfileBuffer, loader, "IsoDepthHelper results", ThreadLocalFastPath::patchDepthHelper);
                if (dh != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoDepthHelper: game thread's depth results handed back without a ThreadLocal lookup");
                }
                return dh;
            }
            if ("zombie/core/skinnedmodel/model/SkinningBoneHierarchy".equals(className) && classfileBuffer != null) {
                byte[] bh = AsmSupport.transform(classfileBuffer, loader, "SkinningBoneHierarchy bone names", ModelLoadFixes::patchBoneHierarchy);
                if (bh != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched SkinningBoneHierarchy.buildBoneHierarchy: bone names resolved from a table, no exception per unknown bone");
                }
                return bh;
            }
            if ("zombie/core/textures/Texture".equals(className) && classfileBuffer != null) {
                byte[] tx = AsmSupport.transform(classfileBuffer, loader, "Texture bad path cache", ModelLoadFixes::patchTexture);
                if (tx != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched Texture.getSharedTexture: unloadable texture paths fail once, logged once per name");
                }
                return tx;
            }
            if ("zombie/iso/objects/IsoLightSwitch".equals(className) && classfileBuffer != null) {
                byte[] ls = AsmSupport.transform(classfileBuffer, loader, "IsoLightSwitch power cache", GameThreadPatches::patchLightSwitch);
                if (ls != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoLightSwitch.hasElectricityAround: per-switch power answer cached for a few frames");
                }
                return ls;
            }
            if (ModelViewCheckPatch.OWNER.equals(className) && classfileBuffer != null) {
                byte[] mv = AsmSupport.transform(classfileBuffer, loader, "VertexBufferObject matrix check", ModelViewCheckPatch::patch);
                if (mv != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched VertexBufferObject.setModelViewProjection: camera matrices compared bit for bit");
                }
                return mv;
            }
            if (BoneMapCachePatch.OWNER.equals(className) && classfileBuffer != null) {
                byte[] bm = AsmSupport.transform(classfileBuffer, loader, "SkinTransformData bone map cache", BoneMapCachePatch::patch);
                if (bm != null) {
                    BoneMapCachePatch.applied = true;
                    PZOLogger.success("[PZO Agent] ASM-patched AnimationPlayer$SkinTransformData.checkBoneMap: bone maps worked out once per skeleton pair");
                }
                return bm;
            }
            if ("zombie/iso/LightingJNI".equals(className) && classfileBuffer != null) {
                byte[] lamp = AsmSupport.transform(classfileBuffer, loader, "LightingJNI lamp-post check", LampLightCheck::patchLighting);
                if (lamp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LightingJNI.checkLights: lamp-post list checked with one set per tick");
                }
                if (LaunchOptimization.LIGHT_MEMO.enabled() || LaunchOptimization.SIGHT_MEMO.enabled()) {
                    byte[] memo = LightingMemoPatch.lighting(classfileBuffer, lamp == null ? classfileBuffer : lamp, loader);
                    if (memo != null) return memo;
                }
                return lamp;
            }
            if (MapCellCheck.OWNER.equals(className) && classfileBuffer != null) {
                byte[] map = AsmSupport.transform(classfileBuffer, loader, "WorldMapVisited explored-area test", MapCellCheck::patch);
                if (map != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched WorldMapVisited.hasFlags: explored-area test reads the flags directly");
                }
                return map;
            }
            if ("zombie/iso/LightingJNI$JNILighting".equals(className) && classfileBuffer != null) {
                byte[] li = AsmSupport.transform(classfileBuffer, loader, "JNILighting light info once", LightInfoOnce::patchLighting);
                if (li != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched JNILighting.updateFBORenderChunk: a square's lighting asked once per lighting tick");
                }
                byte[] memo = LightingMemoPatch.reset(classfileBuffer, li == null ? classfileBuffer : li, loader);
                if (memo != null) return memo;
                return li;
            }
            if ("zombie/core/VBO/GLVertexBufferObject".equals(className) && classfileBuffer != null) {
                byte[] vb = AsmSupport.transform(classfileBuffer, loader, "GLVertexBufferObject persistent", PersistentSpriteVboAsm::patchBufferObject);
                if (vb != null) {
                    PersistentSpriteVboAsm.bufferHooked = true;
                    PZOLogger.success("[PZO Agent] ASM-patched GLVertexBufferObject map/unmap/clear: persistent sprite buffers possible");
                }
                return vb;
            }
            if ("zombie/core/SpriteRenderer$RingBuffer".equals(className) && classfileBuffer != null) {
                byte[] ring = patchRingBuffer(classfileBuffer, loader);
                if (LaunchOptimization.AHRI_OPAQUE_MODELS.enabled()) {
                    byte[] held = AhriHeldBatchPatch.transform(classfileBuffer, ring, loader);
                    if (held != null) ring = held;
                }
                if (AhriWorldStatsPatch.wanted()) {
                    byte[] counted = AhriWorldStatsPatch.transform(classfileBuffer, ring, loader);
                    if (counted != null) ring = counted;
                }
                if (LaunchOptimization.AHRI_SPRITE_SHADER.enabled()) {
                    byte[] spriteShader = AhriSpriteShaderPatch.transform(classfileBuffer, ring, loader);
                    if (spriteShader != null) ring = spriteShader;
                }
                byte[] cleared = AsmSupport.transform(ring != null ? ring : classfileBuffer, loader, "SpriteRenderer draw count clear", ModelDrawCounts::patch);
                if (cleared != null) PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer$RingBuffer.render: model draw counts cleared only when used");
                return cleared != null ? cleared : ring;
            }
            if ("zombie/entity/GameEntity".equals(className) && classfileBuffer != null) {
                byte[] ge = AsmSupport.transform(classfileBuffer, loader, "GameEntity using player", UsingPlayerTrackerAsm::patchGameEntity);
                if (ge != null) {
                    UsingPlayerTrackerAsm.entityHooked = true;
                    PZOLogger.success("[PZO Agent] ASM-patched GameEntity.usingPlayer writes: entities in use are tracked");
                }
                return ge;
            }
            if ("zombie/entity/UsingPlayerUpdateSystem".equals(className) && classfileBuffer != null) {
                byte[] us = AsmSupport.transform(classfileBuffer, loader, "UsingPlayerUpdateSystem", UsingPlayerTrackerAsm::patchSystem);
                if (us != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched UsingPlayerUpdateSystem.update: only entities in use are checked");
                }
                return us;
            }
            if ("zombie/entity/components/spriteconfig/SpriteConfig".equals(className) && classfileBuffer != null) {
                return patchSpriteConfig(classfileBuffer);
            }
            if ("zombie/iso/IsoGridSquare".equals(className) && classfileBuffer != null) {
                byte[] wall = patchIsoGridSquare(classfileBuffer);
                byte[] base = (wall != null) ? wall : classfileBuffer;
                byte[] blood = prefixSkipIfTrue(base, "splatBlood", "(IF)V", "com/pzoptimizer/BloodCapGovernor", "shouldSkipSplat");
                if (blood != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched IsoGridSquare.splatBlood: BloodCapGovernor per-tile blood cap armed");
                    base = blood;
                }
                byte[] recalc = redirectRecalcPropertiesIfNeeded(base);
                if (recalc != null) base = recalc;
                byte[] burn = AsmSupport.transform(base, loader, "IsoGridSquare.BurnWalls", BurnLoopGuard::patch);
                if (burn != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGridSquare.BurnWalls: burnt-building removal loop can no longer spin forever");
                    base = burn;
                }
                byte[] edges = AsmSupport.transform(base, loader, "IsoGridSquare crowd wall memo reset", CrowdEdgeMemo::patchGridSquare);
                if (edges != null) {
                    CrowdEdgeMemo.gridSquareHooked = true;
                    base = edges;
                }
                if (LaunchOptimization.DRAW_PLAN.enabled()) {
                    byte[] plan = DrawPlanPatch.transform(className, classfileBuffer, base, loader);
                    if (plan != null) base = plan;
                }
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] farm = AhriSimPrepPatch.transformSquare(classfileBuffer, base, loader);
                    if (farm != null) base = farm;
                }
                return (base != classfileBuffer) ? base : null;
            }
            if ("zombie/vehicles/BaseVehicle".equals(className) && classfileBuffer != null) {
                byte[] current = classfileBuffer;
                byte[] glove = prefixSkipIfTrue(current, "addKeyToGloveBox", "()V", "com/pzoptimizer/VehicleKeyGuard", "shouldSkipGloveBoxKey");
                if (glove != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched BaseVehicle.addKeyToGloveBox: skipped only when the glovebox has no container");
                    current = glove;
                }
                byte[] anim = BytecodeRedirect.virtualToStatic(current,
                    "zombie/core/skinnedmodel/animation/AnimationPlayer", "Update", "(F)V",
                    "com/pzoptimizer/VehicleAnimSkipGovernor", "update", "(Lzombie/core/skinnedmodel/animation/AnimationPlayer;F)V");
                if (anim != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched BaseVehicle: AnimationPlayer.Update routed through VehicleAnimSkipGovernor");
                    current = anim;
                }
                return current != classfileBuffer ? current : null;
            }
            if (AhriSimPrepPatch.SOUND.equals(className) && classfileBuffer != null && LaunchOptimization.AHRI_GAME.enabled()) {
                return AhriSimPrepPatch.transformSound(classfileBuffer, loader);
            }
            if ("zombie/characters/IsoZombie".equals(className) && classfileBuffer != null) {
                byte[] los = BytecodeRedirect.virtualToStatic(classfileBuffer,
                    "zombie/vehicles/BaseVehicle", "getIntersectPoint", "(Lorg/joml/Vector3f;Lorg/joml/Vector3f;Lorg/joml/Vector3f;)Lorg/joml/Vector3f;",
                    "com/pzoptimizer/VehicleLosGovernor", "getIntersectPoint",
                    "(Lzombie/vehicles/BaseVehicle;Lorg/joml/Vector3f;Lorg/joml/Vector3f;Lorg/joml/Vector3f;)Lorg/joml/Vector3f;");
                if (los != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched IsoZombie: vehicle sight-line test routed through VehicleLosGovernor");
                }
                byte[] base = los != null ? los : classfileBuffer;
                byte[] snap = AsmSupport.transform(base, loader, "IsoZombie.isVehicleBetween snapshot", VehicleLosGovernor::patchZombie);
                if (snap != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoZombie.isVehicleBetween: vehicle spheres snapshotted once per frame");
                    base = snap;
                }
                byte[] split = AsmSupport.transform(base, loader, "IsoZombie postupdate split", ActionParallel::patchZombie);
                if (split != null) {
                    ActionParallel.markPatched(ActionParallel.PATCH_ZOMBIE);
                    base = split;
                }
                byte[] stats = AsmSupport.transform(base, loader, "IsoZombie travel statistics fold", ZombieTravelTally::patchZombie);
                if (stats != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoZombie.updateMovementStatistics: travel statistics summed once per frame");
                    base = stats;
                }
                byte[] thump = AsmSupport.transform(base, loader, "IsoZombie far thump cadence", FarThumpCadence::patchZombie);
                if (thump != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoZombie.updateInternal: far zombies probe doors and windows every other frame");
                    base = thump;
                }
                return base != classfileBuffer ? base : null;
            }
            if ("zombie/core/opengl/RenderThread".equals(className) && classfileBuffer != null) {
                // Benchmarks and the Lua mod's profiler; both record only while they run
                byte[] rt = AsmSupport.transform(classfileBuffer, loader, "RenderThread timing", GpuFrameTimer::patch);
                if (rt != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched RenderThread: render frame timing for benchmarks and the profiler");
                }
                if (AhriCompositionPatch.GENERATE) {
                    byte[] input = AsmSupport.transform(rt != null ? rt : classfileBuffer, loader, "Ahri input before the extra frame", AhriCompositionPatch::patchRenderLoop);
                    if (input != null) rt = input;
                    AhriCompositionPatch.inputReady = rt != null && input != null;
                }
                return rt;
            }
            if ("zombie/scripting/ScriptParser".equals(className) && classfileBuffer != null) {
                byte[] tokens = AsmSupport.transform(classfileBuffer, loader, "ScriptParser token scan", ScriptCommentStrip::patchTokens);
                byte[] sp = AsmSupport.transform(tokens != null ? tokens : classfileBuffer, loader,
                    "ScriptParser comment strip", ScriptCommentStrip::patchScriptParser);
                if (sp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ScriptParser.stripComments: block comments removed in one pass");
                }
                if (tokens != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ScriptParser.parseTokens: scan the script without copying the unread text");
                }
                return sp != null ? sp : tokens;
            }
            if ("zombie/iso/LotHeader".equals(className) && classfileBuffer != null) {
                byte[] lh = AsmSupport.transform(classfileBuffer, loader, "LotHeader zombie intensity lookup", MapLoadFixes::patchLotHeader);
                if (lh != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LotHeader.getZombieIntensityForChunk: map search shared by the chunks of a cell");
                }
                return lh;
            }
            if ("zombie/iso/IsoMetaGrid".equals(className) && classfileBuffer != null) {
                byte[] mg = AsmSupport.transform(classfileBuffer, loader, "IsoMetaGrid vehicle zone check", MapLoadFixes::patchMetaGrid);
                if (mg != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoMetaGrid.checkVehiclesZones: duplicate vehicle zones found by hash");
                }
                return mg;
            }
            if ("zombie/iso/IsoCell".equals(className) && classfileBuffer != null) {
                byte[] ic = AsmSupport.transform(classfileBuffer, loader, "IsoCell profiler chunk timing", LiveProfiler::patchCell);
                if (ic != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoCell: chunk streaming timed while the profiler runs");
                }
                if (LaunchOptimization.ANIMAL_LOS_INDEX.enabled()) {
                    byte[] reset = AsmSupport.transform(ic != null ? ic : classfileBuffer, loader,
                        "animal LOS world cleanup", AnimalLosIndex::patchCell);
                    if (reset != null) ic = reset;
                }
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] sim = AhriSimPrepPatch.transformCell(classfileBuffer, ic, loader);
                    if (sim != null) ic = sim;
                }
                return ic;
            }
            if ("zombie/gameStates/IngameState".equals(className) && classfileBuffer != null) {
                byte[] is = AsmSupport.transform(classfileBuffer, loader, "IngameState profiler chunk timing", LiveProfiler::patchIngameState);
                if (is != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IngameState: chunk grid moves timed while the profiler runs");
                }
                byte[] bar = AsmSupport.transform(is != null ? is : classfileBuffer, loader, "IngameState shader bar",
                    n -> ShaderCacheBar.patchBeforeEndFrameUI(n, "renderFrameUI", "()V"));
                if (bar != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IngameState.renderFrameUI: shader cache progress bar armed");
                    is = bar;
                }
                byte[] lists = AsmSupport.transform(is != null ? is : classfileBuffer, loader, "IngameState mod drawing lists", ModDrawListsPatch::patchIngame);
                if (lists != null) is = lists;
                if (AhriCompositionPatch.GENERATE) {
                    byte[] next = AsmSupport.transform(is != null ? is : classfileBuffer, loader, "Ahri next frame positions", AhriCompositionPatch::patchIngame);
                    if (next != null) is = next;
                }
                return is;
            }
            if ("zombie/core/textures/TextureIDAssetManager".equals(className) && classfileBuffer != null) {
                byte[] tex = BytecodeRedirect.virtualToStatic(classfileBuffer,
                    "zombie/core/textures/TextureIDAssetManager", "setTask", "(Lzombie/asset/Asset;Lzombie/asset/AssetTask;)V",
                    "com/pzoptimizer/TextureDownscaleGovernor", "setTask",
                    "(Lzombie/core/textures/TextureIDAssetManager;Lzombie/asset/Asset;Lzombie/asset/AssetTask;)V");
                if (tex != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched TextureIDAssetManager: oversized texture loads tagged for worker downscale");
                }
                byte[] th = AsmSupport.transform(tex != null ? tex : classfileBuffer, loader, "TextureIDAssetManager texture hand-off", TextureHandoff::patchAssetManager);
                if (th != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched TextureIDAssetManager.waitFileTask: more decoded textures may wait for upload while loading");
                    tex = th;
                }
                return tex;
            }
            if ("zombie/core/SpriteRenderer".equals(className) && classfileBuffer != null) {
                byte[] sr = AsmSupport.transform(classfileBuffer, loader, "SpriteRenderer texture hand-off", TextureHandoff::patchSpriteRenderer);
                if (sr != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer.waitForReadyState: queued uploads flushed every 2 ms while loading");
                }
                byte[] cap = AsmSupport.transform(sr != null ? sr : classfileBuffer, loader, "SpriteRenderer frame capture", FrameCapturePatch::patchRenderer);
                if (cap != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer.pushFrameDown: frame capture on request (Lua/pzo_framecapture.txt)");
                    sr = cap;
                }
                // After the capture, so it runs first and the capture sees the finished list
                byte[] lists = AsmSupport.transform(sr != null ? sr : classfileBuffer, loader, "SpriteRenderer mod drawing lists", ModDrawListsPatch::patchRenderer);
                if (lists != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer.pushFrameDown: recorded mod drawing put back in its place (JVM_ModDrawLists)");
                    sr = lists;
                }
                return sr;
            }
            if ("zombie/core/sprite/SpriteRendererStates".equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "SpriteRendererStates mod drawing lists", ModDrawListsPatch::patchStates);
            }
            if ("zombie/ZomboidFileSystem".equals(className) && classfileBuffer != null) {
                byte[] fs = AsmSupport.transform(classfileBuffer, loader, "ZomboidFileSystem relative file names", RelativePathFastPatch::patch);
                byte[] ids = AsmSupport.transform(fs != null ? fs : classfileBuffer, loader, "ZomboidFileSystem mod folder paths", RelativePathFastPatch::patchModIds);
                if (ids != null) fs = ids;
                if (fs != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ZomboidFileSystem.getRelativeFile: plain file names resolved without the disk");
                }
                return fs;
            }
            if ("zombie/core/textures/ImageData".equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "ImageData mipmaps by the row", FastMipsPatch::patch);
            }
            if ("zombie/asset/FileTask_LoadPackImage".equals(className) && classfileBuffer != null
                && TexturePackDiskCache.ENABLED) {
                String what = "texture pack page cache";
                if (ZombieBuddyCompat.keepClassShape("zombie/core/textures/PNGDecoder")
                    || ZombieBuddyCompat.keepClassShape("zombie/core/textures/ImageData")) {
                    ZombieBuddyCompat.recordStandDown(what, "a loaded mod patches the texture decoder");
                    return null;
                }
                byte[] cached = AsmSupport.transform(classfileBuffer, loader, what, TexturePackDiskCache::patchLoadTask);
                if (cached != null) PZOLogger.success("[PZO Agent] ASM-patched FileTask_LoadPackImage: compressed pack pages cached as BC3");
                return cached;
            }
            if ("zombie/core/textures/PNGDecoder".equals(className) && classfileBuffer != null
                && LaunchOptimization.ASSET_PIXEL_DECODE.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "PNG scanline decoding", AssetPixelDecode::patchPng);
            }
            if ("zombie/tileDepth/TileDepthTexture".equals(className) && classfileBuffer != null
                && LaunchOptimization.DEPTH_MAP_FAST.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "bulk tile depth conversion", DepthMapPixels::patch);
            }
            if ("zombie/tileDepth/TileDepthTextures$LoadTask".equals(className) && classfileBuffer != null) {
                byte[] dm = AsmSupport.transform(classfileBuffer, loader, "TileDepthTextures.LoadTask parallel", DepthMapParallel::patchLoadTask);
                if (dm != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched TileDepthTextures.LoadTask: depth maps decoded in parallel");
                }
                return dm;
            }
            if ("zombie/core/skinnedmodel/model/FileTask_AbstractLoadModel".equals(className) && classfileBuffer != null) {
                byte[] ac = AsmSupport.transform(classfileBuffer, loader, "FileTask_AbstractLoadModel animation cache", AnimImportCache::patchLoadModel);
                if (ac != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FileTask_AbstractLoadModel: imported animations kept between launches");
                }
                return ac;
            }
            if ("zombie/fileSystem/FileSystemImpl".equals(className) && classfileBuffer != null) {
                byte[] fsb = BytecodeRedirect.virtualToStatic(classfileBuffer,
                    "zombie/fileSystem/FileSystemImpl", "runAsync", "(Lzombie/fileSystem/FileSystemImpl$AsyncItem;)I",
                    "com/pzoptimizer/TextureDownscaleGovernor", "runAsync", "(Lzombie/fileSystem/FileSystemImpl;Ljava/lang/Object;)I");
                if (fsb != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched FileSystemImpl: tagged texture loads downscaled on the file worker");
                }
                byte[] q = AsmSupport.transform(fsb != null ? fsb : classfileBuffer, loader, "FileSystemImpl tasks in flight", TextureHandoff::patchFileSystem);
                if (q != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FileSystemImpl.updateAsyncTransactions: up to 64 file tasks in flight while loading");
                    fsb = q;
                }
                return fsb;
            }
            if (AhriCompositionPatch.SCREEN.equals(className) && classfileBuffer != null) {
                byte[] ease = LaunchOptimization.ZOOM_EASE.enabled()
                    ? AsmSupport.transform(classfileBuffer, loader, "MultiTextureFBO2 zoom ease", ZoomEasePatch::patch) : null;
                if (ease != null) PZOLogger.success("[PZO Agent] ASM-patched MultiTextureFBO2.update: manual zoom eases over 300 ms");
                byte[] composed = AhriCompositionPatch.ON
                    ? AhriCompositionPatch.transform(ease != null ? ease : classfileBuffer, loader) : null;
                return composed != null ? composed : ease;
            }
            if ("zombie/core/skinnedmodel/DeadBodyAtlas$RenderJob".equals(className) && classfileBuffer != null) {
                byte[] body = AsmSupport.transform(classfileBuffer, loader, "DeadBodyAtlas body sprite flush", BodySpriteFlush::patch);
                if (body != null) PZOLogger.success("[PZO Agent] ASM-patched DeadBodyAtlas.RenderJob: GL flushed before each body sprite on Intel integrated graphics");
                return body;
            }
            if ("zombie/ai/ZombieGroupManager".equals(className) && classfileBuffer != null
                    && LaunchOptimization.ZOMBIE_GROUP_TICK.enabled()) {
                byte[] group = AsmSupport.transform(classfileBuffer, loader, "Zombie group tick on slow tiers", ZombieGroupTickPatch::patchManager);
                if (group != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ZombieGroupManager: zombies on slow update tiers still take the group tick");
                }
                return group;
            }
            if ("zombie/MovingObjectUpdateScheduler".equals(className) && classfileBuffer != null) {
                byte[] sim = BytecodeRedirect.virtualToStatic(classfileBuffer,
                    "zombie/MovingObjectUpdateScheduler", "getUpdateSchedulerSimulationLevelForObject",
                    "(Lzombie/iso/IsoMovingObject;F)Lzombie/UpdateSchedulerSimulationLevel;",
                    "com/pzoptimizer/UnseenZombieSimGovernor", "level",
                    "(Lzombie/MovingObjectUpdateScheduler;Lzombie/iso/IsoMovingObject;F)Lzombie/UpdateSchedulerSimulationLevel;");
                if (sim != null) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched MovingObjectUpdateScheduler: unseen zombie simulation level routed through UnseenZombieSimGovernor");
                }
                byte[] batch = AsmSupport.transform(sim != null ? sim : classfileBuffer, loader, "MovingObjectUpdateScheduler bone batch",
                    AnimationThreadingPatches::patchScheduler);
                if (batch != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched MovingObjectUpdateScheduler.postupdate: bone batch runs when the loop ends");
                    return batch;
                }
                return sim;
            }
            if ("zombie/characters/IsoPlayer".equals(className) && classfileBuffer != null) {
                byte[] cur = BytecodeRedirect.virtualToStatic(classfileBuffer,
                    "java/util/Stack", "contains", "(Ljava/lang/Object;)Z",
                    "com/pzoptimizer/SpottedListGovernor", "contains", "(Ljava/util/Stack;Ljava/lang/Object;)Z");
                if (cur != null) {
                    byte[] added = BytecodeRedirect.virtualToStatic(cur,
                        "java/util/Stack", "add", "(Ljava/lang/Object;)Z",
                        "com/pzoptimizer/SpottedListGovernor", "add", "(Ljava/util/Stack;Ljava/lang/Object;)Z");
                    if (added != null) {
                        SharedPatchTakeover.noteInstalled("zombie/characters/IsoPlayer", java.util.Set.of("updateLOS"));
                        PZOLogger.success("[PZO Agent] Bytecode-patched IsoPlayer: spotted-list lookups routed through SpottedListGovernor");
                        cur = added;
                    } else {
                        cur = null;
                    }
                }
                if (!ServerSaveRepair.installed()) {
                    byte[] repair = AsmSupport.transform(cur != null ? cur : classfileBuffer, loader,
                        "save repair player clothing slots", WorldSaveRepair::patchSaveLoader);
                    if (repair != null) cur = repair;
                }
                if (LaunchOptimization.PLAYER_SIGHT_BATCH.enabled()) {
                    byte[] sight = AsmSupport.transform(cur != null ? cur : classfileBuffer, loader,
                        "parallel cached player visibility reads", PlayerSightBatch::patch);
                    if (sight != null) cur = sight;
                }
                byte[] memo = LightingMemoPatch.sites(className, classfileBuffer, cur == null ? classfileBuffer : cur, loader);
                if (memo != null) cur = memo;
                byte[] sleep = AsmSupport.transform(cur != null ? cur : classfileBuffer, loader,
                    "IsoPlayer.allPlayersAsleep awake check first", HotPathTrims::patchPlayer);
                if (sleep != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoPlayer.allPlayersAsleep: no health checks while nobody sleeps");
                    cur = sleep;
                }
                return cur;
            }
            if ("zombie/characters/ZombieVocalsManager".equals(className) && classfileBuffer != null) {
                return redirectCallSites(classfileBuffer, 0xB8, "zombie/core/math/PZMath", "min", "(II)I",
                    "com/pzoptimizer/ZombieVoiceLimit", "count", "(II)I",
                    "Bytecode-patched ZombieVocalsManager: horde voice limit armed");
            }
            if ("zombie/core/skinnedmodel/model/ModelSlotRenderData".equals(className) && classfileBuffer != null) {
                byte[] culled = patchModelAttachments(classfileBuffer, loader);
                if (LaunchOptimization.CHAR_DRAW_PREP.enabled()) {
                    byte[] prep = CharDrawPatch.transform(className, classfileBuffer, culled != null ? culled : classfileBuffer, loader);
                    if (prep != null) culled = prep;
                }
                if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) {
                    byte[] ordered = AsmSupport.transform(culled != null ? culled : classfileBuffer, loader,
                        "adjacent zombie draw runs", ZombieFramePalettePatch::patchOrderedSlot);
                    if (ordered != null) culled = ordered;
                    if (LaunchOptimization.ZOMBIE_BAKED_POSE.enabled()) {
                        byte[] baked = AsmSupport.transform(culled != null ? culled : classfileBuffer, loader,
                            "zombie baked pose snapshots", ZombieFramePalettePatch::patchSnapshot);
                        if (baked != null) culled = baked;
                    }
                }
                return culled;
            }
            if (CharDrawPatch.PART.equals(className) && LaunchOptimization.CHAR_DRAW_PREP.enabled()) {
                return CharDrawPatch.transform(className, classfileBuffer, classfileBuffer, loader);
            }
            if ("zombie/iso/IsoChunkLevel".equals(className) && classfileBuffer != null) {
                byte[] cl = AsmSupport.transform(classfileBuffer, loader, "IsoChunkLevel rain splashes",
                    RainSplashGovernor::patchChunkLevel);
                if (cl != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoChunkLevel.updateRainSplashes: non-blocking geometric splash RNG armed");
                    return cl;
                }
                return classfileBuffer;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderLevels".equals(className) && classfileBuffer != null) {
                byte[] rl = patchFBORenderLevels(classfileBuffer);
                byte[] stamp = AsmSupport.transform(rl != null ? rl : classfileBuffer, loader, "FBORenderLevels bake stamp", PuddleFrameCache::patchRenderLevels);
                if (stamp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderLevels.clearCachedSquares: puddle cache told of each bake");
                    rl = stamp;
                }
                if (LaunchOptimization.FAR_CHUNK_TARGETS.enabled()) {
                    byte[] far = AsmSupport.transform(rl != null ? rl : classfileBuffer, loader,
                        "far chunk target selection", FarChunkTargets::patchLevels);
                    if (far != null) return far;
                }
                // The stamp also fails when rl itself is unreadable; never hand the JVM bytes ASM can't parse
                if (rl != null) {
                    try {
                        new com.pzoptimizer.shaded.asm.ClassReader(rl).accept(new com.pzoptimizer.shaded.asm.tree.ClassNode(), 0);
                    } catch (Throwable t) {
                        PZOLogger.warn("[PZO Agent] FBORenderLevels boundary guards produced an unreadable class, left unchanged: " + t);
                        return null;
                    }
                }
                return rl;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderLevels$NLevels".equals(className) && classfileBuffer != null) {
                byte[] nl = AsmSupport.transform(classfileBuffer, loader, "FBORenderLevels$NLevels cached squares", ChunkBakeBudget::patchNLevels);
                if (nl != null) {
                    if (LaunchOptimization.BLOOD_TEXTURE_APPEND.enabled()) BloodTextureAppend.preservesLists = true;
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderLevels$NLevels.invalidate: held re-bakes keep their cached squares");
                }
                return nl;
            }
            if ("zombie/iso/IsoPuddles".equals(className) && classfileBuffer != null) {
                // Non-short-circuit: one missing target shouldn't cost the other its patch
                byte[] ip = AsmSupport.transform(classfileBuffer, loader, "IsoPuddles chunk texture record", PuddleRedraw::patchPuddles);
                if (ip != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoPuddles: bake records");
                }
                return ip;
            }
            if ("zombie/fileSystem/TexturePackDevice".equals(className) && classfileBuffer != null) {
                return patchTexturePackDevice(classfileBuffer);
            }
            if ("zombie/iso/ChunkSaveWorker".equals(className) && classfileBuffer != null) {
                return patchChunkSaveWorker(classfileBuffer);
            }
            if ("zombie/iso/WorldStreamer".equals(className) && classfileBuffer != null) {
                byte[] streamer = patchWorldStreamer(classfileBuffer);
                if (ChunkStagePatch.ENABLED) {
                    byte[] timed = AsmSupport.transform(streamer != null ? streamer : classfileBuffer, loader,
                        "WorldStreamer chunk stage JFR", ChunkStagePatch::patchStreamer);
                    if (timed != null) streamer = timed;
                }
                if (!LaunchOptimization.PARALLEL_CHUNK_RECALC.enabled()) return streamer;
                byte[] ordered = AsmSupport.transform(streamer != null ? streamer : classfileBuffer, loader,
                    "WorldStreamer ordered chunk hand-over", ChunkRecalcPoolPatch::patchStreamer);
                ChunkRecalcPoolPatch.streamerReady = ordered != null;
                return ordered != null ? ordered : streamer;
            }
            if ("zombie/iso/IsoChunk".equals(className) && classfileBuffer != null) {
                byte[] chunk = null;
                if (LaunchOptimization.PARALLEL_CHUNK_RECALC.enabled()) {
                    chunk = AsmSupport.transform(classfileBuffer, loader, "IsoChunk streamer recalc on workers", ChunkRecalcPoolPatch::patchChunk);
                    if (chunk != null) PZOLogger.success("[PZO Agent] ASM-patched IsoChunk.loadInWorldStreamerThread: chunk recalcs can run on FrameWorkers");
                }
                if (ChunkStagePatch.ENABLED) {
                    byte[] timed = AsmSupport.transform(chunk != null ? chunk : classfileBuffer, loader,
                        "IsoChunk chunk stages JFR", ChunkStagePatch::patchChunk);
                    if (timed != null) chunk = timed;
                }
                byte[] rooms = AsmSupport.transform(chunk != null ? chunk : classfileBuffer, loader,
                    "IsoChunk rooms without a building", RoomBuildingGuard::patchChunk);
                if (rooms != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoChunk.randomizeBuildingsEtc: no crash on a room without a building");
                    chunk = rooms;
                }
                return chunk;
            }
            if ("zombie/core/physics/WorldSimulation".equals(className) && classfileBuffer != null) {
                byte[] ws = AsmSupport.transform(classfileBuffer, loader, "WorldSimulation vehicle physics timing",
                    VehicleMotionSmoother::patchWorldSimulation);
                if (ws != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched WorldSimulation: VehicleMotionSmoother physics timing hooks armed");
                    return ws;
                }
                return classfileBuffer;
            }
            if ("zombie/iso/IsoMovingObject".equals(className) && classfileBuffer != null) {
                byte[] sep = AsmSupport.transform(classfileBuffer, loader, "IsoMovingObject.separate wall memo", CrowdEdgeMemo::patchMovingObject);
                if (sep != null) {
                    CrowdEdgeMemo.separateHooked = true;
                    PZOLogger.success("[PZO Agent] ASM-patched IsoMovingObject.separate: crowd wall answers kept for the frame");
                }
                if (LaunchOptimization.FIXED_SIMULATION.enabled()) {
                    byte[] outline = AsmSupport.transform(sep != null ? sep : classfileBuffer, loader,
                        "fixed simulation character outlines", FixedSimulationPatch::patchOutline);
                    if (outline != null) sep = outline;
                }
                return sep;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderObjectHighlight".equals(className) && classfileBuffer != null
                    && LaunchOptimization.FIXED_SIMULATION.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "fixed simulation object highlights", FixedSimulationPatch::patchHighlight);
            }
            if ("zombie/input/Mouse".equals(className) && classfileBuffer != null
                    && LaunchOptimization.FIXED_SIMULATION.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "fixed simulation reticle pointer sample", FixedSimulationPatch::patchMouse);
            }
            if ("zombie/characters/component/CharacterInputComponent".equals(className) && classfileBuffer != null
                    && LaunchOptimization.FIXED_SIMULATION.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "fixed simulation build button", FixedSimulationPatch::patchBuildButton);
            }
            if ("zombie/input/GameKeyboard".equals(className) && classfileBuffer != null
                    && LaunchOptimization.FIXED_SIMULATION.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "fixed simulation key presses", FixedSimulationPatch::patchKeyboard);
            }
            if ("zombie/iso/sprite/IsoReticle".equals(className) && classfileBuffer != null) {
                byte[] reticle = null;
                if (LaunchOptimization.FIXED_SIMULATION.enabled()) {
                    reticle = AsmSupport.transform(classfileBuffer, loader, "fixed simulation reticle coordinates", FixedSimulationPatch::patchReticle);
                    byte[] reset = AsmSupport.transform(reticle != null ? reticle : classfileBuffer, loader,
                        "fixed simulation reticle reset", FixedSimulationPatch::patchReticleReset);
                    if (reset != null) reticle = reset;
                }
                if (FixedSimulationPatch.TRACE_AIM) {
                    byte[] trace = AsmSupport.transform(reticle != null ? reticle : classfileBuffer, loader,
                        "fixed simulation aim trace", FixedSimulationPatch::patchAimTrace);
                    if (trace != null) return trace;
                }
                return reticle;
            }
            if ("zombie/pathfind/PolygonalMap2".equals(className) && classfileBuffer != null) {
                byte[] pm = AsmSupport.transform(classfileBuffer, loader, "PolygonalMap2 crowd wall memo reset", CrowdEdgeMemo::patchPathfinder);
                if (pm != null) CrowdEdgeMemo.pathfinderHooked = true;
                return pm;
            }
            if ("zombie/popman/ZombiePopulationManager".equals(className) && classfileBuffer != null) {
                byte[] zp = AsmSupport.transform(classfileBuffer, loader, "ZombiePopulationManager arrival pacing",
                    ZombieArrivalQueue::patchPopulationManager);
                if (zp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ZombiePopulationManager.updateMain: zombie arrivals paced over frames");
                }
                return zp;
            }
            if ("zombie/GameWindow".equals(className) && classfileBuffer != null) {
                byte[] gw = AsmSupport.transform(classfileBuffer, loader, "GameWindow vehicle motion smoothing",
                    VehicleMotionSmoother::patchGameWindow);
                if (gw != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched GameWindow: VehicleMotionSmoother transient render smoothing armed");
                }
                byte[] sv = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow.save zombie upkeep flush",
                    ZombieArrivalQueue::patchGameWindow);
                if (sv != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched GameWindow.save: queued zombie arrivals and travel statistics flushed before saving");
                    gw = sv;
                }
                byte[] lp = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow profiler update timing", LiveProfiler::patchLogic);
                if (lp != null) gw = lp;
                byte[] rp = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow profiler render timing", LiveProfiler::patchRender);
                if (rp != null) gw = rp;
                byte[] sp = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow profiler save marker", LiveProfiler::patchSave);
                if (sp != null) gw = sp;
                if (lp != null || rp != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched GameWindow: " + (lp != null ? "logic " : "") + (rp != null ? "renderInternal " : "")
                        + "timed while the profiler runs");
                }
                if (LaunchOptimization.FIXED_SIMULATION.enabled()) {
                    byte[] fixed = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader,
                        "fixed simulation and interpolated render", FixedSimulationPatch::patchWindow);
                    if (fixed != null) gw = fixed;
                }
                if (LaunchOptimization.FMOD_ASYNC.enabled() || LaunchOptimization.ANIM_SETS_AT_BOOT.enabled()) {
                    byte[] boot = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow boot work off the main thread", BootFastPatch::patchWindow);
                    if (boot != null) {
                        PZOLogger.success("[PZO Agent] ASM-patched GameWindow boot: FMOD start-up and/or animation sets moved off the main thread");
                        gw = boot;
                    }
                }
                byte[] lists = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader, "GameWindow mod drawing lists", ModDrawListsPatch::patchWindow);
                if (lists != null) gw = lists;
                byte[] prewarm = AsmSupport.transform(gw != null ? gw : classfileBuffer, loader,
                    "GameWindow body atlas prewarm", BodyAtlasPrewarmPatch::patchWindow);
                if (prewarm != null) gw = prewarm;
                if (LaunchOptimization.AHRI_GAME.enabled() && AhriFrameOverlap.enabled) {
                    byte[] overlap = AhriFrameOverlapPatch.transform(classfileBuffer, gw, loader);
                    if (overlap != null) gw = overlap;
                }
                return gw != null ? gw : classfileBuffer;
            }
            if ("zombie/iso/PlayerCamera".equals(className) && classfileBuffer != null) {
                byte[] pc = AsmSupport.transform(classfileBuffer, loader, "PlayerCamera subpixel precision",
                    DriveCameraGovernor::patchPlayerCamera);
                if (pc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched PlayerCamera: DriveCameraGovernor subpixel float precision armed");
                    return pc;
                }
                return classfileBuffer;
            }
            if ("zombie/iso/IsoWorld".equals(className) && classfileBuffer != null) {
                byte[] iw = patchIsoWorld(classfileBuffer);
                byte[] cm = AsmSupport.transform(iw != null ? iw : classfileBuffer, loader, "IsoWorld cull score memo", CullScoreMemo::patchSceneCull);
                if (cm != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoWorld.sceneCullZombies: cull score memo cleared per cull");
                }
                byte[] base = cm != null ? cm : iw != null ? iw : classfileBuffer;
                byte[] ax = AsmSupport.transform(base, loader, "IsoWorld animation skip exemptions", AnimSkipExempt::patch);
                if (ax != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoWorld.sceneCullZombies: listed mods' characters keep full animation at any distance");
                }
                byte[] dressed = AsmSupport.transform(ax != null ? ax : base, loader, "IsoWorld outfits ahead", ZombieOutfitsAhead::patch);
                if (dressed != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoWorld.sceneCullZombies: zombies about to come into view dressed ahead");
                    ax = dressed;
                }
                byte[] world = ax != null ? ax : cm != null ? cm : iw;
                byte[] memo = LightingMemoPatch.sites(className, classfileBuffer, world == null ? classfileBuffer : world, loader);
                if (memo != null) world = memo;
                if (LaunchOptimization.FIXED_SIMULATION.enabled()) {
                    byte[] fixed = AsmSupport.transform(world != null ? world : classfileBuffer, loader,
                        "fixed simulation cull gate", FixedSimulationPatch::patchWorld);
                    FixedSimulationPatch.worldHookReady = fixed != null;
                    if (fixed != null) world = fixed;
                }
                return world;
            }
            if ((LookupMemoPatch.ECS.equals(className) || LookupMemoPatch.OBJECT.equals(className))
                    && LaunchOptimization.ECS_COMPONENT_LOOKUP.enabled() && classfileBuffer != null) {
                return LookupMemoPatch.transform(className, classfileBuffer, classfileBuffer, loader);
            }
            if (LookupMemoPatch.SHADER.equals(className) && LaunchOptimization.SHADER_VECTOR_LOOKUP.enabled() && classfileBuffer != null) {
                return LookupMemoPatch.transform(className, classfileBuffer, classfileBuffer, loader);
            }
            if (LookupMemoPatch.ANIM.equals(className) && classfileBuffer != null) {
                byte[] ap = patchAnimationPlayer(classfileBuffer);
                byte[] bb = AsmSupport.transform(ap != null ? ap : classfileBuffer, loader, "AnimationPlayer bone batch",
                    AnimationThreadingPatches::patchAnimationPlayer);
                if (bb != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched AnimationPlayer: zombie bone math queued for the frame workers");
                    ap = bb;
                }
                byte[] rb = AsmSupport.transform(ap != null ? ap : classfileBuffer, loader, "AnimationPlayer.isBoneReparented loop",
                    HotPathTrims::patchAnimationPlayer);
                if (rb != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched AnimationPlayer.isBoneReparented: plain loop, no lambda per call");
                    ap = rb;
                }
                if (LaunchOptimization.BONE_INDEX_LOOKUP.enabled()) {
                    byte[] lookup = LookupMemoPatch.transform(className, classfileBuffer, ap != null ? ap : classfileBuffer, loader);
                    if (lookup != null) return lookup;
                }
                return ap;
            }
            if ("zombie/core/skinnedmodel/population/PopTemplateManager".equals(className) && classfileBuffer != null) {
                byte[] pt = AsmSupport.transform(classfileBuffer, loader, "PopTemplateManager.init", PopTemplateGuard::patchPopTemplateManager);
                if (pt != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched PopTemplateManager.init: skin lists no longer doubled by the early fill");
                }
                return pt;
            }
            if (PalettePatch.OWNER.equals(className) && classfileBuffer != null) {
                byte[] out = AsmSupport.transform(classfileBuffer, loader, "AnimatedModel render data palette", PalettePatch::patch);
                if (out != null) {
                    int p = PalettePatch.lastPatched;
                    PZOLogger.success("[PZO Agent] ASM-patched AnimatedModel render data: matrix palette copied whole ("
                        + ((p & 1) != 0 ? "store" : "") + (p == 3 ? ", " : "") + ((p & 2) != 0 ? "load" : "") + ")");
                }
                return out;
            }
            if ("zombie/Lua/LuaManager".equals(className) && classfileBuffer != null) {
                byte[] lm = AsmSupport.transform(classfileBuffer, loader, "LuaManager lookup trace", LuaLookupTrace::patchLuaManager);
                if (lm != null) {
                    PZOLogger.info("[PZO Agent] LuaManager.getFunctionObject: failed Vehicles.* lookups are traced with their thread and stack");
                }
                byte[] lc = AsmSupport.transform(lm != null ? lm : classfileBuffer, loader, "LuaManager compile cache", LuaCompileCache::patchLuaManager);
                if (lc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LuaManager.RunLuaInternal: compiled Lua kept between launches");
                    lm = lc;
                }
                byte[] li = AsmSupport.transform(lm != null ? lm : classfileBuffer, loader, "LuaManager init bind", LuaInitHook::patchLuaManager);
                if (li != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LuaManager.init: PZO globals bound into every new Lua state before mods load");
                    lm = li;
                }
                byte[] lr = AsmSupport.transform(lm != null ? lm : classfileBuffer, loader, "LuaManager loading report", LuaCostPatch::patchLuaInit);
                if (lr != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LuaManager.init: the profiler's loading report starts with each Lua load");
                    lm = lr;
                }
                byte[] cu = AsmSupport.transform(lm != null ? lm : classfileBuffer, loader, "LuaManager companion UI", LuaInitHook::patchLoadDirBase);
                if (cu != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched LuaManager.LoadDirBase: PZO panel loads on servers without the Lua mod");
                    lm = cu;
                }
                return lm;
            }
            if ("zombie/FliesSound$ChunkLevelData".equals(className) && classfileBuffer != null) {
                byte[] fs = AsmSupport.transform(classfileBuffer, loader, "FliesSound hasFlies toggle", FliesSoundFix::patchChunkLevelData);
                if (fs != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FliesSound: no hasFlies clear+set (and chunk re-bake) on an unchanged square");
                }
                return fs;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderCutaways".equals(className) && classfileBuffer != null) {
                byte[] cw = AsmSupport.transform(classfileBuffer, loader, "FBORenderCutaways re-bake filter", CutawayRebakeFilter::patchCutaways);
                if (cw != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCutaways.doCutawayVisitSquares: chunks re-baked only where a cutaway changed");
                }
                byte[] cm = AsmSupport.transform(cw != null ? cw : classfileBuffer, loader, "FBORenderCutaways collapse memo", CollapseMemoAsm::patchCutaways);
                if (cm != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCutaways.CalculateBuildingsToCollapse: reused while its inputs are unchanged");
                    cw = cm;
                }
                byte[] vt = AsmSupport.transform(cw != null ? cw : classfileBuffer, loader, "FBORenderCutaways visit trim", CutawayVisitTrimAsm::patchCutaways);
                if (vt != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderCutaways.doCutawayVisitSquares: walls walked once per frame, ones that can't cut skipped");
                    cw = vt;
                }
                return cw;
            }
            if ("zombie/buildingRooms/BuildingRoomsEditor".equals(className) && classfileBuffer != null) {
                byte[] be = AsmSupport.transform(classfileBuffer, loader, "BuildingRoomsEditor ID check", RoomIdCheckSkip::patchEditor);
                if (be != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched BuildingRoomsEditor.checkBuildingAndRoomIDs: log-only ID walk skipped outside debug");
                }
                return be;
            }
            if ("zombie/characters/animals/AnimalManagerMain".equals(className) && classfileBuffer != null) {
                byte[] am = AsmSupport.transform(classfileBuffer, loader, "AnimalManagerMain spawn facing guard", AnimalSpawnDirGuard::patchManager);
                if (am != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched AnimalManagerMain.fromWorker: no crash when a loaded animal gets a zero facing");
                }
                return am;
            }
            if ("zombie/iso/objects/IsoTree".equals(className) && classfileBuffer != null) {
                byte[] tr = AsmSupport.transform(classfileBuffer, loader, "IsoTree room guard", TreeRoomGuard::patchTree);
                if (tr != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoTree.isPlayerInsideARoom: no crash when the player's square has no room");
                }
                byte[] cutaway = AsmSupport.transform(tr != null ? tr : classfileBuffer, loader, "IsoTree crown cutaway", TreeCutaway::patchTree);
                if (cutaway != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoTree: smooth crown recovery and fewer cutaway visibility checks");
                }
                return cutaway != null ? cutaway : tr;
            }
            if ("zombie/iso/fboRenderChunk/FBORenderChunk".equals(className) && classfileBuffer != null) {
                byte[] mip = AsmSupport.transform(classfileBuffer, loader, "FBORenderChunk mip levels", ChunkMipLimit::patchRenderChunk);
                if (mip != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched FBORenderChunk.endRenderThread: chunk mip chain capped at " + ChunkMipLimit.maxLevel + " levels");
                }
                if (LaunchOptimization.CHUNK_COVERAGE_MASK.enabled()) {
                    byte[] mask = AsmSupport.transform(mip != null ? mip : classfileBuffer, loader,
                        "chunk coverage mask invalidation", ChunkCoverageMask::patchBake);
                    if (mask != null) mip = mask;
                }
                if (LaunchOptimization.FAR_CHUNK_TARGETS.enabled()) {
                    byte[] far = AsmSupport.transform(mip != null ? mip : classfileBuffer, loader,
                        "far chunk target dimensions", FarChunkTargets::patchChunk);
                    FarChunkTargets.chunkReady = far != null;
                    if (far != null) return far;
                }
                return mip;
            }
            if ("zombie/viewCone/ChunkRenderShader".equals(className) && classfileBuffer != null
                    && LaunchOptimization.CHUNK_COVERAGE_MASK.enabled()) {
                return AsmSupport.transform(classfileBuffer, loader, "chunk coverage composite", ChunkCoverageMask::patchDraw);
            }
            if ("zombie/Lua/LuaManager$GlobalObject".equals(className) && classfileBuffer != null) {
                byte[] go = AsmSupport.transform(classfileBuffer, loader, "LuaManager.GlobalObject network commands", LuaCostPatch::patchSendCommands);
                if (go != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched sendClientCommand / sendServerCommand: the profiler counts mods' network commands");
                }
                byte[] fw = AsmSupport.transform(go != null ? go : classfileBuffer, loader, "LuaManager.GlobalObject file writers",
                    DiskIOPacerPatch::patchFileWriters);
                if (fw != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched getFileWriter: rapid heartbeat file rewrites are throttled");
                }
                return fw != null ? fw : go;
            }
            if ("zombie/Lua/Event".equals(className) && classfileBuffer != null) {
                byte[] ev = AsmSupport.transform(classfileBuffer, loader, "Lua Event.trigger", LuaEventPatches::patchEvent);
                if (ev != null) {
                    LuaEventPatches.timing = BenchConfig.isConfigured();
                    PZOLogger.success("[PZO Agent] ASM-patched Lua Event.trigger: cached profiler labels, no rescan after each callback"
                        + (LuaEventPatches.timing ? ", handler timing on for this benchmark" : ""));
                }
                return ev;
            }
            if ("zombie/scripting/ScriptManager".equals(className) && classfileBuffer != null) {
                byte[] sm = AsmSupport.transform(classfileBuffer, loader, "ScriptManager.FindItem memo", ScriptLookupCache::patchScriptManager);
                if (sm != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched ScriptManager.FindItem: item lookups remembered until scripts reload");
                }
                return sm;
            }
            if ("zombie/iso/IsoDirections".equals(className) && classfileBuffer != null) {
                byte[] dv = AsmSupport.transform(classfileBuffer, loader, "IsoDirections.ToVector", DirectionVectorFix::patchIsoDirections);
                if (dv != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoDirections.ToVector: shared vector kept for the game thread only");
                }
                return dv;
            }
            if ("zombie/core/skinnedmodel/HelperFunctions".equals(className) && classfileBuffer != null) {
                byte[] hf = AsmSupport.transform(classfileBuffer, loader, "HelperFunctions worker matrices", AnimationThreadingPatches::patchHelperFunctions);
                if (hf != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched HelperFunctions: frame workers use their own matrix stacks");
                }
                return hf;
            }
            if ("zombie/debug/DebugLogStream".equals(className) && classfileBuffer != null) {
                byte[] dl = AsmSupport.transform(classfileBuffer, loader, "DebugLogStream repeated errors", RepeatedErrors::patchDebugLogStream);
                if (dl != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched DebugLogStream.printException: an error that repeats every frame can't wipe the logs");
                }
                return dl;
            }
            if ("zombie/FileGuidTable".equals(className) && classfileBuffer != null) {
                return patchFileGuidTable(classfileBuffer);
            }
            if ("zombie/core/skinnedmodel/advancedanimation/AnimationVariableHandlePool".equals(className) && classfileBuffer != null) {
                return patchAnimationVariableHandlePool(classfileBuffer);
            }
            if ("zombie/core/skinnedmodel/advancedanimation/AnimationVariableSlot".equals(className) && classfileBuffer != null) {
                return AsmSupport.transform(classfileBuffer, loader, "AnimationVariableSlot key sharing", ResourceInterner::patchAnimationSlot);
            }
            if ("zombie/core/properties/PropertyContainer".equals(className) && classfileBuffer != null) {
                return patchPropertyContainer(classfileBuffer);
            }
            if ("zombie/characters/IsoGameCharacter".equals(className) && classfileBuffer != null) {
                byte[] gc = patchIsoGameCharacter(classfileBuffer);
                byte[] smc = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter state machine cache",
                    GameThreadPatches::patchStateMachineComponent);
                if (smc != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.getStateMachineComponent: " + (GameThreadPatches.stateMachineInPlace
                        ? "component read straight from the component map (class keeps its stock shape)" : "component kept per character"));
                    gc = smc;
                }
                byte[] split = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter postupdate split",
                    ActionParallel::patchCharacter);
                if (split != null) {
                    ActionParallel.markPatched(ActionParallel.PATCH_CHARACTER);
                    gc = split;
                }
                byte[] quiet = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter silent zombie audio",
                    SilentZombieAudio::patchCharacter);
                if (quiet != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.updateEmitter: silent zombies skip sound parameter and emitter upkeep");
                    gc = quiet;
                }
                byte[] hidden = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter hidden zombie poses",
                    HiddenZombiePosesPatch::patchCharacter);
                if (hidden != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.updateModelSlot: zombies nobody can see posed every 4th update");
                    gc = hidden;
                }
                if (LaunchOptimization.ZOMBIE_IMPOSTORS.enabled()) {
                    byte[] flat = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter far zombie pictures",
                        ZombieImpostorPatch::patchCharacter);
                    if (flat != null) {
                        PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.render: far walking and idle zombies drawn as atlas pictures");
                        gc = flat;
                    }
                }
                byte[] items = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter inventory draw loops",
                    HotPathTrims::patchCharacterUpdaters);
                if (items != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.render/renderlast: empty inventory item draw loops skipped");
                    gc = items;
                }
                byte[] fall = AsmSupport.transform(gc != null ? gc : classfileBuffer, loader, "IsoGameCharacter animal fall guard",
                    AnimalFallGuard::patchCharacter);
                if (fall != null) {
                    PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.fallenOnKnees/addHole: no crash when an animal lands after a fall");
                    gc = fall;
                }
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] nearVeh = AhriSimPrepPatch.transformCharacter(classfileBuffer, gc, loader);
                    if (nearVeh != null) gc = nearVeh;
                }
                return gc;
            }
            if ("zombie/MovingObjectUpdateSchedulerUpdateBucket".equals(className) && classfileBuffer != null) {
                byte[] b = AsmSupport.transform(classfileBuffer, loader, "UpdateBucket postupdate flush", ActionParallel::patchBucket);
                if (b != null) ActionParallel.markPatched(ActionParallel.PATCH_BUCKET);
                if (LaunchOptimization.AHRI_GAME.enabled()) {
                    byte[] crowd = AhriSimPrepPatch.transformBucket(classfileBuffer, b, loader);
                    if (crowd != null) b = crowd;
                }
                return b;
            }
            if ("zombie/core/skinnedmodel/advancedanimation/AnimState".equals(className) && classfileBuffer != null) {
                byte[] s = AsmSupport.transform(classfileBuffer, loader, "AnimState node conditions", AnimConditionMemoPatch::patchAnimState);
                if (s != null) PZOLogger.success("[PZO Agent] ASM-patched AnimState.getAnimNodes: nodes other mods add for their own characters are passed over together");
                return s;
            }
            if ("zombie/characters/action/conditions/CharacterVariableCondition".equals(className) && classfileBuffer != null) {
                byte[] c = AsmSupport.transform(classfileBuffer, loader, "CharacterVariableCondition reads", ActionParallel::patchCondition);
                if (c != null) {
                    ActionParallel.markPatched(ActionParallel.PATCH_CONDITION);
                    PZOLogger.success("[PZO Agent] ASM-patched zombie postupdate: action-transition variables read on worker threads");
                }
                return c;
            }
            if ("zombie/characters/animals/IsoAnimal".equals(className) && classfileBuffer != null) {
                byte[] paced = patchIsoAnimal(classfileBuffer);
                if (!LaunchOptimization.ANIMAL_LOS_INDEX.enabled() || !AnimalLosIndex.supports(classfileBuffer)) return paced;
                byte[] indexed = AsmSupport.transform(paced != null ? paced : classfileBuffer, loader,
                    "animal LOS candidate index", AnimalLosIndex::patch);
                return indexed != null ? indexed : paced;
            }
            if ("zombie/pathfind/nativeCode/PathfindNativeThread".equals(className) && classfileBuffer != null) {
                return patchPathfindNativeThread(classfileBuffer);
            }
            if ("zombie/pathfind/nativeCode/PathfindNative".equals(className) && classfileBuffer != null) {
                return patchPathfindNative(classfileBuffer);
            }
            return null;
        }

        // calculateZExtentsForChunkMap loops chunksSwapA.length squared (169 x 169) to visit a 13 x 13 grid
        private byte[] patchIsoChunkMap(byte[] b, ClassLoader loader) {
            byte[] out = AsmSupport.transform(b, loader, "IsoChunkMap level extents loop", GameThreadPatches::patchZExtents);
            if (out != null) {
                PZOLogger.success("[PZO Agent] ASM-patched IsoChunkMap.calculateZExtentsForChunkMap: loops the chunk grid width, not the array length");
            }
            return out;
        }

        private byte[] patchSpriteConfig(byte[] b) {
            try {
                int cpCount = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
                int pos = 10;
                int[] tagOffsets = new int[cpCount];
                int[] tags = new int[cpCount];
                String[] utf8Strings = new String[cpCount];

                int i = 1;
                while (i < cpCount) {
                    tags[i] = b[pos] & 0xFF;
                    tagOffsets[i] = pos;
                    pos++;
                    int tag = tags[i];
                    if (tag == 1) {
                        int len = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        pos += 2;
                        utf8Strings[i] = new String(b, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                        pos += len;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        pos += 2;
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18) {
                        pos += 4;
                    } else if (tag == 3 || tag == 4) {
                        pos += 4;
                    } else if (tag == 5 || tag == 6) {
                        pos += 8;
                        i++;
                    } else if (tag == 15) {
                        pos += 3;
                    } else {
                        return null;
                    }
                    i++;
                }

                int warnRef = -1;
                int resetRef = -1;
                for (int k = 1; k < cpCount; k++) {
                    if (tags[k] == 10) { // Methodref
                        int p = tagOffsets[k] + 1;
                        int ntIdx = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
                        if (ntIdx > 0 && ntIdx < cpCount && tags[ntIdx] == 12) {
                            int ntp = tagOffsets[ntIdx] + 1;
                            int nIdx = ((b[ntp] & 0xFF) << 8) | (b[ntp + 1] & 0xFF);
                            int dIdx = ((b[ntp + 2] & 0xFF) << 8) | (b[ntp + 3] & 0xFF);
                            String name = (nIdx > 0 && nIdx < cpCount) ? utf8Strings[nIdx] : null;
                            String desc = (dIdx > 0 && dIdx < cpCount) ? utf8Strings[dIdx] : null;
                            if ("warn".equals(name) && "(Ljava/lang/Object;)V".equals(desc)) {
                                warnRef = k;
                            } else if ("resetObjectInfo".equals(name) && "()V".equals(desc)) {
                                resetRef = k;
                            }
                        }
                    }
                }

                if (warnRef == -1 || resetRef == -1) return null;

                byte warnHi = (byte) ((warnRef >> 8) & 0xFF);
                byte warnLo = (byte) (warnRef & 0xFF);
                byte resetHi = (byte) ((resetRef >> 8) & 0xFF);
                byte resetLo = (byte) (resetRef & 0xFF);

                byte[] copy = b.clone();
                int patched = 0;
                for (int k = pos; k < copy.length - 7; k++) {
                    if (copy[k] == (byte) 0xb6 && copy[k + 1] == warnHi && copy[k + 2] == warnLo &&
                        copy[k + 3] == 0x2a && copy[k + 4] == (byte) 0xb6 && copy[k + 5] == resetHi && copy[k + 6] == resetLo) {
                        copy[k] = 0x58; // pop2
                        copy[k + 1] = 0x00; // nop
                        copy[k + 2] = 0x00; // nop
                        patched++;
                    }
                }

                if (patched > 0) {
                    PZOLogger.success(String.format("[PZO Agent] Bytecode-patched SpriteConfig.initObjectInfo: neutralized %d warn disk log calls", patched));
                    return copy;
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during SpriteConfig bytecode transform: " + t.getMessage());
            }
            return null;
        }

        private byte[] patchIsoGridSquare(byte[] b) {
            try {
                int cpCount = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
                int pos = 10;
                int[] tagOffsets = new int[cpCount];
                int[] tags = new int[cpCount];
                String[] utf8Strings = new String[cpCount];

                int i = 1;
                while (i < cpCount) {
                    tags[i] = b[pos] & 0xFF;
                    tagOffsets[i] = pos;
                    pos++;
                    int tag = tags[i];
                    if (tag == 1) {
                        int len = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        pos += 2;
                        utf8Strings[i] = new String(b, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                        pos += len;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        pos += 2;
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18) {
                        pos += 4;
                    } else if (tag == 3 || tag == 4) {
                        pos += 4;
                    } else if (tag == 5 || tag == 6) {
                        pos += 8;
                        i++;
                    } else if (tag == 15) {
                        pos += 3;
                    } else {
                        return null;
                    }
                    i++;
                }

                byte[] copy = b.clone();
                int mpos = pos + 6; // access_flags (2), this_class (2), super_class (2)
                int ifaces = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                mpos += 2 + ifaces * 2;

                int fields = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                mpos += 2;
                for (int f = 0; f < fields; f++) {
                    mpos += 6;
                    int attrs = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                    mpos += 2;
                    for (int a = 0; a < attrs; a++) {
                        int alen = ((b[mpos + 2] & 0xFF) << 24) | ((b[mpos + 3] & 0xFF) << 16) | ((b[mpos + 4] & 0xFF) << 8) | (b[mpos + 5] & 0xFF);
                        mpos += 6 + alen;
                    }
                }

                int methods = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                mpos += 2;
                int patched = 0;

                for (int m = 0; m < methods; m++) {
                    int nameIdx = ((b[mpos + 2] & 0xFF) << 8) | (b[mpos + 3] & 0xFF);
                    int descIdx = ((b[mpos + 4] & 0xFF) << 8) | (b[mpos + 5] & 0xFF);
                    String mname = (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : "";
                    String mdesc = (descIdx > 0 && descIdx < cpCount) ? utf8Strings[descIdx] : "";
                    mpos += 6;
                    int attrs = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                    mpos += 2;
                    for (int a = 0; a < attrs; a++) {
                        int anameIdx = ((b[mpos] & 0xFF) << 8) | (b[mpos + 1] & 0xFF);
                        String aname = (anameIdx > 0 && anameIdx < cpCount) ? utf8Strings[anameIdx] : "";
                        int alen = ((b[mpos + 2] & 0xFF) << 24) | ((b[mpos + 3] & 0xFF) << 16) | ((b[mpos + 4] & 0xFF) << 8) | (b[mpos + 5] & 0xFF);
                        mpos += 6;
                        if ("Code".equals(aname) && "isWallTo".equals(mname) && "(Lzombie/iso/IsoGridSquare;I)Z".equals(mdesc)) {
                            int codeLen = ((b[mpos + 4] & 0xFF) << 24) | ((b[mpos + 5] & 0xFF) << 16) | ((b[mpos + 6] & 0xFF) << 8) | (b[mpos + 7] & 0xFF);
                            int cstart = mpos + 8;
                            if (codeLen >= 8 && copy[cstart] == 28 && copy[cstart + 1] == 16 && copy[cstart + 6] == 3 && copy[cstart + 7] == 62) {
                                // Swap istore_3 (0x3E) for ireturn (0xAC) so it returns false when it hits the
                                // recursion depth limit
                                copy[cstart + 7] = (byte) 0xAC;
                                patched++;
                            }
                        }
                        mpos += alen;
                    }
                }

                if (patched > 0) {
                    PZOLogger.success(String.format("[PZO Agent] Bytecode-patched IsoGridSquare: %d sites armed", patched));
                    return copy;
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during IsoGridSquare bytecode transform: " + t.getMessage());
            }
            return null;
        }
        // Stock 42.21 bodies, -1 = constant pool index byte
        private static final int[] STOCK_IS_ON_SCREEN = {
            0x2a, 0x1b, 0xb6, -1, -1, 0xb4, -1, -1, 0xac };
        private static final int[] STOCK_INDEX_FOR_LEVEL = {
            0x10, 0xe0, 0xb8, -1, -1, 0x3d, 0x1b, 0xb8, -1, -1, 0x1c, 0x64, 0x05, 0x6c, 0xac };

        /** Whether the Code attribute at attrPos holds exactly this body, with no exception table. */
        private static boolean isStockCode(byte[] b, int attrPos, int[] expected) {
            int codePos = attrPos + 14;
            if (codePos + expected.length + 2 > b.length) return false;
            int codeLen = ((b[attrPos + 10] & 0xFF) << 24) | ((b[attrPos + 11] & 0xFF) << 16)
                | ((b[attrPos + 12] & 0xFF) << 8) | (b[attrPos + 13] & 0xFF);
            if (codeLen != expected.length) return false;
            for (int k = 0; k < expected.length; k++) {
                if (expected[k] >= 0 && (b[codePos + k] & 0xFF) != expected[k]) return false;
            }
            return b[codePos + codeLen] == 0 && b[codePos + codeLen + 1] == 0;
        }

        private static byte[] patchModelShadersAhead(byte[] original, ClassLoader loader) {
            byte[] patched = AsmSupport.transform(original, loader, "Model.CreateShader made ahead", ModelShadersAhead::patchModel);
            if (patched != null) {
                PZOLogger.success("[PZO Agent] ASM-patched Model.CreateShader: shaders made ahead are taken without waiting for the render thread");
            }
            return patched;
        }

        private static byte[] patchModelAttachments(byte[] original, ClassLoader loader) {
            byte[] patched = AsmSupport.transform(original, loader, "ModelSlotRenderData attachment cull", AttachmentCull::patchRenderData);
            if (patched != null) {
                PZOLogger.success("[PZO Agent] ASM-patched ModelSlotRenderData.initModelInst: distant zombie attachment models skipped");
            }
            return patched;
        }

        private byte[] patchFBORenderLevels(byte[] b) {
            try {
                int cpCount = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
                int pos = 10;
                String[] utf8Strings = new String[cpCount];
                int stackmapUtf8Idx = -1;
                int i = 1;
                while (i < cpCount) {
                    int tag = b[pos] & 0xFF;
                    pos++;
                    if (tag == 1) {
                        int len = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        pos += 2;
                        utf8Strings[i] = new String(b, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                        if ("StackMapTable".equals(utf8Strings[i])) {
                            stackmapUtf8Idx = i;
                        }
                        pos += len;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        pos += 2;
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18 || tag == 3 || tag == 4) {
                        pos += 4;
                    } else if (tag == 5 || tag == 6) {
                        pos += 8;
                        i++;
                    } else if (tag == 15) {
                        pos += 3;
                    } else {
                        return null;
                    }
                    i++;
                }

                if (stackmapUtf8Idx == -1) return null;

                pos += 6; // access, this, super
                int ifaces = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                pos += 2 + ifaces * 2;

                int fields = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                pos += 2;
                for (int f = 0; f < fields; f++) {
                    pos += 6;
                    int attrs = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                    pos += 2;
                    for (int a = 0; a < attrs; a++) {
                        int alen = ((b[pos + 2] & 0xFF) << 24) | ((b[pos + 3] & 0xFF) << 16) | ((b[pos + 4] & 0xFF) << 8) | (b[pos + 5] & 0xFF);
                        pos += 6 + alen;
                    }
                }

                int methods = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                pos += 2;

                byte[] result = new byte[b.length + 256];
                int rpos = 0;
                System.arraycopy(b, 0, result, 0, pos);
                rpos = pos;

                int patched = 0;

                for (int m = 0; m < methods; m++) {
                    int nameIdx = ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
                    int descIdx = ((b[pos + 4] & 0xFF) << 8) | (b[pos + 5] & 0xFF);
                    String mname = (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : "";
                    String mdesc = (descIdx > 0 && descIdx < cpCount) ? utf8Strings[descIdx] : "";

                    System.arraycopy(b, pos, result, rpos, 6);
                    rpos += 6;
                    pos += 6;
                    int attrs = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                    result[rpos] = b[pos];
                    result[rpos + 1] = b[pos + 1];
                    rpos += 2;
                    pos += 2;

                    for (int a = 0; a < attrs; a++) {
                        int anameIdx = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        String aname = (anameIdx > 0 && anameIdx < cpCount) ? utf8Strings[anameIdx] : "";
                        int alen = ((b[pos + 2] & 0xFF) << 24) | ((b[pos + 3] & 0xFF) << 16) | ((b[pos + 4] & 0xFF) << 8) | (b[pos + 5] & 0xFF);

                        boolean isOnScreen = "Code".equals(aname) && "isOnScreen".equals(mname) && "(I)Z".equals(mdesc);
                        boolean indexForLevel = "Code".equals(aname) && "indexForLevel".equals(mname) && "(I)I".equals(mdesc);
                        // The rewrite reads the stock body's constant pool indices at fixed offsets. Once another mod's
                        // advice is woven in (a ZombieBuddy mod patches isOnScreen) those bytes are its code, so I leave it alone.
                        if ((isOnScreen && !isStockCode(b, pos, STOCK_IS_ON_SCREEN))
                                || (indexForLevel && !isStockCode(b, pos, STOCK_INDEX_FOR_LEVEL))) {
                            PZOLogger.info("[PZO Agent] FBORenderLevels." + mname + " was changed by another mod, boundary guard skipped");
                            isOnScreen = false;
                            indexForLevel = false;
                        }

                        if (isOnScreen) {
                            byte origGetNLevelsHi = b[pos + 17];
                            byte origGetNLevelsLo = b[pos + 18];
                            byte origOnScreenHi = b[pos + 20];
                            byte origOnScreenLo = b[pos + 21];

                            byte[] newCode = new byte[] {
                                0x1b,                      // 0: iload_1
                                0x10, (byte) 0xe0,         // 1: bipush -32
                                (byte) 0xa1, 0x00, 0x09,  // 3: if_icmplt +9 -> 12
                                0x1b,                      // 6: iload_1
                                0x10, 0x1f,                // 7: bipush 31
                                (byte) 0xa4, 0x00, 0x05,  // 9: if_icmple +5 -> 14
                                0x03,                      // 12: iconst_0
                                (byte) 0xac,               // 13: ireturn
                                0x2a,                      // 14: aload_0
                                0x1b,                      // 15: iload_1
                                (byte) 0xb6, origGetNLevelsHi, origGetNLevelsLo, // 16: invokevirtual getNLevels
                                (byte) 0xb4, origOnScreenHi, origOnScreenLo,     // 19: getfield onScreen
                                (byte) 0xac                // 22: ireturn
                            };

                            byte[] stackmapAttr = new byte[] {
                                (byte) ((stackmapUtf8Idx >> 8) & 0xFF), (byte) (stackmapUtf8Idx & 0xFF),
                                0x00, 0x00, 0x00, 0x04,
                                0x00, 0x02,
                                0x0c,                      // same_frame offset 12
                                0x01                       // same_frame offset 14 (14 - 12 - 1 = 1)
                            };

                            int codeAttrBodyLen = 8 + newCode.length + 2 + 2 + stackmapAttr.length;
                            result[rpos] = b[pos];
                            result[rpos + 1] = b[pos + 1];
                            result[rpos + 2] = (byte) ((codeAttrBodyLen >> 24) & 0xFF);
                            result[rpos + 3] = (byte) ((codeAttrBodyLen >> 16) & 0xFF);
                            result[rpos + 4] = (byte) ((codeAttrBodyLen >> 8) & 0xFF);
                            result[rpos + 5] = (byte) (codeAttrBodyLen & 0xFF);
                            rpos += 6;

                            result[rpos++] = 0x00; result[rpos++] = 0x02; // max_stack
                            result[rpos++] = 0x00; result[rpos++] = 0x02; // max_locals
                            result[rpos++] = 0x00; result[rpos++] = 0x00;
                            result[rpos++] = 0x00; result[rpos++] = (byte) newCode.length;
                            System.arraycopy(newCode, 0, result, rpos, newCode.length);
                            rpos += newCode.length;
                            result[rpos++] = 0x00; result[rpos++] = 0x00; // exception_table_length
                            result[rpos++] = 0x00; result[rpos++] = 0x01; // attributes_count (1: StackMapTable)
                            System.arraycopy(stackmapAttr, 0, result, rpos, stackmapAttr.length);
                            rpos += stackmapAttr.length;
                            patched++;
                        } else if (indexForLevel) {
                            byte calcMinHi = b[pos + 17];
                            byte calcMinLo = b[pos + 18];

                            byte[] newCode = new byte[] {
                                0x1b,                      // 0: iload_1
                                0x10, (byte) 0xe0,         // 1: bipush -32
                                (byte) 0xa2, 0x00, 0x05,  // 3: if_icmpge +5 -> 8
                                0x03,                      // 6: iconst_0
                                (byte) 0xac,               // 7: ireturn
                                0x1b,                      // 8: iload_1
                                0x10, 0x1f,                // 9: bipush 31
                                (byte) 0xa4, 0x00, 0x06,  // 11: if_icmple +6 -> 17
                                0x10, 0x1f,                // 14: bipush 31
                                (byte) 0xac,               // 16: ireturn
                                0x1b,                      // 17: iload_1
                                (byte) 0xb8, calcMinHi, calcMinLo, // 18: invokestatic calculateMinLevel
                                0x10, 0x20,                // 21: bipush 32
                                0x60,                      // 23: iadd
                                0x05,                      // 24: iconst_2
                                0x6c,                      // 25: idiv
                                (byte) 0xac                // 26: ireturn
                            };

                            byte[] stackmapAttr = new byte[] {
                                (byte) ((stackmapUtf8Idx >> 8) & 0xFF), (byte) (stackmapUtf8Idx & 0xFF),
                                0x00, 0x00, 0x00, 0x04,
                                0x00, 0x02,
                                0x08,                      // same_frame offset 8
                                0x08                       // same_frame offset 17 (17 - 8 - 1 = 8)
                            };

                            int codeAttrBodyLen = 8 + newCode.length + 2 + 2 + stackmapAttr.length;
                            result[rpos] = b[pos];
                            result[rpos + 1] = b[pos + 1];
                            result[rpos + 2] = (byte) ((codeAttrBodyLen >> 24) & 0xFF);
                            result[rpos + 3] = (byte) ((codeAttrBodyLen >> 16) & 0xFF);
                            result[rpos + 4] = (byte) ((codeAttrBodyLen >> 8) & 0xFF);
                            result[rpos + 5] = (byte) (codeAttrBodyLen & 0xFF);
                            rpos += 6;

                            result[rpos++] = 0x00; result[rpos++] = 0x02; // max_stack
                            result[rpos++] = 0x00; result[rpos++] = 0x02; // max_locals
                            result[rpos++] = 0x00; result[rpos++] = 0x00;
                            result[rpos++] = 0x00; result[rpos++] = (byte) newCode.length;
                            System.arraycopy(newCode, 0, result, rpos, newCode.length);
                            rpos += newCode.length;
                            result[rpos++] = 0x00; result[rpos++] = 0x00; // exception_table_length
                            result[rpos++] = 0x00; result[rpos++] = 0x01; // attributes_count (1: StackMapTable)
                            System.arraycopy(stackmapAttr, 0, result, rpos, stackmapAttr.length);
                            rpos += stackmapAttr.length;
                            patched++;
                        } else {
                            System.arraycopy(b, pos, result, rpos, 6 + alen);
                            rpos += 6 + alen;
                        }
                        pos += 6 + alen;
                    }
                }

                int remaining = b.length - pos;
                if (remaining > 0) {
                    System.arraycopy(b, pos, result, rpos, remaining);
                    rpos += remaining;
                }

                if (patched > 0) {
                    byte[] trimmed = new byte[rpos];
                    System.arraycopy(result, 0, trimmed, 0, rpos);
                    PZOLogger.success("[PZO Agent] Bytecode-patched FBORenderLevels: boundary guards installed on " + patched + " of 2 methods (isOnScreen, indexForLevel)");
                    return trimmed;
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during FBORenderLevels bytecode transform: " + t.getMessage());
            }
            return null;
        }

        private byte[] patchTexturePackDevice(byte[] b) {
            try {
                int cpCount = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
                int pos = 10;

                int[] tagOffsets = new int[cpCount];
                int[] tags = new int[cpCount];
                String[] utf8Strings = new String[cpCount];

                int i = 1;
                while (i < cpCount) {
                    int tag = b[pos] & 0xFF;
                    tags[i] = tag;
                    tagOffsets[i] = pos;
                    pos++;
                    if (tag == 1) { // Utf8
                        int len = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        pos += 2;
                        utf8Strings[i] = new String(b, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                        pos += len;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        pos += 2;
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18 || tag == 3 || tag == 4) {
                        pos += 4;
                    } else if (tag == 5 || tag == 6) {
                        pos += 8;
                        i++;
                    } else if (tag == 15) {
                        pos += 3;
                    } else {
                        return null;
                    }
                    i++;
                }

                int targetMethodRef = -1;
                int targetNat = -1;

                for (int k = 1; k < cpCount; k++) {
                    if (tags[k] == 10) { // Methodref
                        int p = tagOffsets[k] + 1;
                        int ntIdx = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
                        if (ntIdx > 0 && ntIdx < cpCount && tags[ntIdx] == 12) { // NameAndType
                            int ntp = tagOffsets[ntIdx] + 1;
                            int nIdx = ((b[ntp] & 0xFF) << 8) | (b[ntp + 1] & 0xFF);
                            int dIdx = ((b[ntp + 2] & 0xFF) << 8) | (b[ntp + 3] & 0xFF);
                            String name = (nIdx > 0 && nIdx < cpCount) ? utf8Strings[nIdx] : null;
                            String desc = (dIdx > 0 && dIdx < cpCount) ? utf8Strings[dIdx] : null;
                            if ("readIntByte".equals(name) && "(Ljava/io/InputStream;)I".equals(desc)) {
                                targetMethodRef = k;
                                targetNat = ntIdx;
                                break;
                            }
                        }
                    }
                }

                if (targetMethodRef == -1 || targetNat == -1) return null;

                byte oldHi = (byte) ((targetMethodRef >> 8) & 0xFF);
                byte oldLo = (byte) (targetMethodRef & 0xFF);

                byte[] utf8Bytes = "com/pzoptimizer/PackPageScanner".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ByteArrayOutputStream baos = new ByteArrayOutputStream(b.length + 64);
                DataOutputStream dos = new DataOutputStream(baos);

                dos.write(b, 0, 8); // Magic, minor, major
                dos.writeShort(cpCount + 3); // New cpCount
                dos.write(b, 10, pos - 10); // Original constant pool

                // Entry 1: Utf8
                dos.writeByte(1);
                dos.writeShort(utf8Bytes.length);
                dos.write(utf8Bytes);

                // Entry 2: Class
                dos.writeByte(7);
                dos.writeShort(cpCount);

                // Entry 3: Methodref
                dos.writeByte(10);
                dos.writeShort(cpCount + 1);
                dos.writeShort(targetNat);

                int newMethodRef = cpCount + 2;
                byte newHi = (byte) ((newMethodRef >> 8) & 0xFF);
                byte newLo = (byte) (newMethodRef & 0xFF);

                byte[] rest = new byte[b.length - pos];
                System.arraycopy(b, pos, rest, 0, rest.length);

                int patched = 0;
                for (int k = 0; k < rest.length - 2; k++) {
                    if (rest[k] == (byte) 0xB8 && rest[k + 1] == oldHi && rest[k + 2] == oldLo) {
                        rest[k + 1] = newHi;
                        rest[k + 2] = newLo;
                        patched++;
                    }
                }

                if (patched == 0) return null;

                dos.write(rest);
                dos.flush();
                PZOLogger.success(String.format("[PZO Agent] Bytecode-patched TexturePackDevice.readPage: PackPageScanner block terminator search (%d call sites)", patched));
                return baos.toByteArray();
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during TexturePackDevice bytecode transform: " + t.getMessage());
            }
            return null;
        }

        private static void copyVerificationTypeInfo(DataInputStream dis, DataOutputStream dos) throws IOException {
            int tag = dis.readUnsignedByte();
            dos.writeByte(tag);
            if (tag == 7 || tag == 8) {
                dos.writeShort(dis.readUnsignedShort());
            }
        }

        private static int getInstructionLength(byte[] arr, int cstart, int pc) {
            int op = arr[cstart + pc] & 0xFF;
            switch (op) {
                case 0x10: case 0x12: case 0x15: case 0x16: case 0x17: case 0x18: case 0x19:
                case 0x36: case 0x37: case 0x38: case 0x39: case 0x3A: case 0xA9: case 0xBC:
                    return 2;
                case 0x11: case 0x13: case 0x14: case 0x84:
                case 0x99: case 0x9A: case 0x9B: case 0x9C: case 0x9D: case 0x9E:
                case 0x9F: case 0xA0: case 0xA1: case 0xA2: case 0xA3: case 0xA4:
                case 0xA5: case 0xA6: case 0xA7: case 0xA8:
                case 0xB2: case 0xB3: case 0xB4: case 0xB5: case 0xB6: case 0xB7: case 0xB8:
                case 0xBB: case 0xBD: case 0xC0: case 0xC1: case 0xC6: case 0xC7:
                    return 3;
                case 0xC5:
                    return 4;
                case 0xB9: case 0xBA: case 0xC8: case 0xC9:
                    return 5;
                case 0xC4: { // wide
                    int subOp = arr[cstart + pc + 1] & 0xFF;
                    return (subOp == 0x84) ? 6 : 4;
                }
                case 0xAA: { // tableswitch
                    int aligned = (pc + 4) & ~3;
                    int low = ((arr[cstart + aligned + 4] & 0xFF) << 24) | ((arr[cstart + aligned + 5] & 0xFF) << 16)
                            | ((arr[cstart + aligned + 6] & 0xFF) << 8) | (arr[cstart + aligned + 7] & 0xFF);
                    int high = ((arr[cstart + aligned + 8] & 0xFF) << 24) | ((arr[cstart + aligned + 9] & 0xFF) << 16)
                            | ((arr[cstart + aligned + 10] & 0xFF) << 8) | (arr[cstart + aligned + 11] & 0xFF);
                    return (aligned - pc) + 12 + (high - low + 1) * 4;
                }
                case 0xAB: { // lookupswitch
                    int aligned = (pc + 4) & ~3;
                    int npairs = ((arr[cstart + aligned + 4] & 0xFF) << 24) | ((arr[cstart + aligned + 5] & 0xFF) << 16)
                            | ((arr[cstart + aligned + 6] & 0xFF) << 8) | (arr[cstart + aligned + 7] & 0xFF);
                    return (aligned - pc) + 8 + npairs * 8;
                }
                default:
                    return 1;
            }
        }

        /**
         * Byte-level call-site redirector. Turns targetOpcode (0xB6 invokevirtual, 0xB8 invokestatic or 0xB9
         * invokeinterface) calls of targetOwner.targetMethodName(targetMethodDesc) into invokestatic calls of
         * govClassName.govMethodName(govMethodDesc), which takes the receiver (if any) first. invokeinterface is 5
         * bytes, so it becomes invokestatic + 2 nops; offsets, exception tables and StackMapTable frames all stay put.
         */
        private byte[] redirectCallSites(
                byte[] b,
                int targetOpcode,
                String targetOwner,
                String targetMethodName,
                String targetMethodDesc,
                String govClassName,
                String govMethodName,
                String govMethodDesc,
                String logTag) {
            try {
                int cpCount = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
                int pos = 10;

                int[] tagOffsets = new int[cpCount];
                int[] tags = new int[cpCount];
                String[] utf8Strings = new String[cpCount];

                int i = 1;
                while (i < cpCount) {
                    int tag = b[pos] & 0xFF;
                    tags[i] = tag;
                    tagOffsets[i] = pos;
                    pos++;
                    if (tag == 1) {
                        int len = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
                        pos += 2;
                        utf8Strings[i] = new String(b, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                        pos += len;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        pos += 2;
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18 || tag == 3 || tag == 4) {
                        pos += 4;
                    } else if (tag == 5 || tag == 6) {
                        pos += 8;
                        i++;
                    } else if (tag == 15) {
                        pos += 3;
                    } else {
                        return null;
                    }
                    i++;
                }

                int targetMethodRef = -1;
                for (int k = 1; k < cpCount; k++) {
                    if (tags[k] == 10 || tags[k] == 11) {
                        int p = tagOffsets[k] + 1;
                        int ownerIdx = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
                        int ntIdx = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
                        if (!targetOwner.equals(classNameAt(b, tags, tagOffsets, utf8Strings, cpCount, ownerIdx))) {
                            continue;
                        }
                        if (ntIdx > 0 && ntIdx < cpCount && tags[ntIdx] == 12) {
                            int ntp = tagOffsets[ntIdx] + 1;
                            int nIdx = ((b[ntp] & 0xFF) << 8) | (b[ntp + 1] & 0xFF);
                            int dIdx = ((b[ntp + 2] & 0xFF) << 8) | (b[ntp + 3] & 0xFF);
                            String name = (nIdx > 0 && nIdx < cpCount) ? utf8Strings[nIdx] : null;
                            String desc = (dIdx > 0 && dIdx < cpCount) ? utf8Strings[dIdx] : null;
                            if (targetMethodName.equals(name) && targetMethodDesc.equals(desc)) {
                                targetMethodRef = k;
                                break;
                            }
                        }
                    }
                }

                if (targetMethodRef == -1) {
                    if (logTag != null) {
                        PZOLogger.warn(String.format("[PZO Agent] Redirect target not found: %s.%s%s (game update?) - %s inactive",
                            targetOwner, targetMethodName, targetMethodDesc, govClassName));
                    }
                    return null;
                }

                byte oldHi = (byte) ((targetMethodRef >> 8) & 0xFF);
                byte oldLo = (byte) (targetMethodRef & 0xFF);

                ByteArrayOutputStream cpExtBaos = new ByteArrayOutputStream(128);
                DataOutputStream cpExtDos = new DataOutputStream(cpExtBaos);
                // cpCount: Utf8 govClassName
                cpExtDos.writeByte(1);
                cpExtDos.writeUTF(govClassName);
                // cpCount + 1: Class
                cpExtDos.writeByte(7);
                cpExtDos.writeShort(cpCount);
                // cpCount + 2: Utf8 govMethodName
                cpExtDos.writeByte(1);
                cpExtDos.writeUTF(govMethodName);
                // cpCount + 3: Utf8 govMethodDesc
                cpExtDos.writeByte(1);
                cpExtDos.writeUTF(govMethodDesc);
                // cpCount + 4: NameAndType
                cpExtDos.writeByte(12);
                cpExtDos.writeShort(cpCount + 2);
                cpExtDos.writeShort(cpCount + 3);
                // cpCount + 5: Methodref
                cpExtDos.writeByte(10);
                cpExtDos.writeShort(cpCount + 1);
                cpExtDos.writeShort(cpCount + 4);
                cpExtDos.flush();

                int newMethodRef = cpCount + 5;
                byte newHi = (byte) ((newMethodRef >> 8) & 0xFF);
                byte newLo = (byte) (newMethodRef & 0xFF);

                byte[] rest = new byte[b.length - pos];
                System.arraycopy(b, pos, rest, 0, rest.length);

                int thisClassIdx = ((rest[2] & 0xFF) << 8) | (rest[3] & 0xFF);
                // Skip only the target method's own body (recursion guard), and only if it lives in this class
                boolean ownerIsThisClass = targetOwner.equals(classNameAt(b, tags, tagOffsets, utf8Strings, cpCount, thisClassIdx));

                int mpos = 6; // skip access_flags, this_class, super_class
                int ifaces = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                mpos += 2 + ifaces * 2;

                int fields = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                mpos += 2;
                for (int f = 0; f < fields; f++) {
                    mpos += 6;
                    int attrs = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                    mpos += 2;
                    for (int a = 0; a < attrs; a++) {
                        int alen = ((rest[mpos + 2] & 0xFF) << 24) | ((rest[mpos + 3] & 0xFF) << 16)
                                | ((rest[mpos + 4] & 0xFF) << 8) | (rest[mpos + 5] & 0xFF);
                        mpos += 6 + alen;
                    }
                }

                int methods = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                mpos += 2;
                int patched = 0;

                for (int m = 0; m < methods; m++) {
                    int nameIdx = ((rest[mpos + 2] & 0xFF) << 8) | (rest[mpos + 3] & 0xFF);
                    int descIdx = ((rest[mpos + 4] & 0xFF) << 8) | (rest[mpos + 5] & 0xFF);
                    String mName = (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : "";
                    String mDesc = (descIdx > 0 && descIdx < cpCount) ? utf8Strings[descIdx] : "";
                    mpos += 6;
                    int attrs = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                    mpos += 2;
                    for (int a = 0; a < attrs; a++) {
                        int anameIdx = ((rest[mpos] & 0xFF) << 8) | (rest[mpos + 1] & 0xFF);
                        String aname = (anameIdx > 0 && anameIdx < cpCount) ? utf8Strings[anameIdx] : "";
                        int alen = ((rest[mpos + 2] & 0xFF) << 24) | ((rest[mpos + 3] & 0xFF) << 16)
                                | ((rest[mpos + 4] & 0xFF) << 8) | (rest[mpos + 5] & 0xFF);
                        mpos += 6;
                        boolean isTargetBody = ownerIsThisClass && targetMethodName.equals(mName) && targetMethodDesc.equals(mDesc);
                        if ("Code".equals(aname) && !isTargetBody) {
                            int codeLen = ((rest[mpos + 4] & 0xFF) << 24) | ((rest[mpos + 5] & 0xFF) << 16)
                                    | ((rest[mpos + 6] & 0xFF) << 8) | (rest[mpos + 7] & 0xFF);
                            int cstart = mpos + 8;
                            int pc = 0;
                            while (pc < codeLen) {
                                int op = rest[cstart + pc] & 0xFF;
                                int step = getInstructionLength(rest, cstart, pc);
                                if (step <= 0) break;
                                if (op == (targetOpcode & 0xFF)
                                        && (step == 3 || (op == 0xB9 && step == 5))
                                        && rest[cstart + pc + 1] == oldHi
                                        && rest[cstart + pc + 2] == oldLo) {
                                    rest[cstart + pc] = (byte) 0xB8; // invokestatic
                                    rest[cstart + pc + 1] = newHi;
                                    rest[cstart + pc + 2] = newLo;
                                    if (step == 5) {
                                        rest[cstart + pc + 3] = 0x00; // nop
                                        rest[cstart + pc + 4] = 0x00; // nop
                                    }
                                    patched++;
                                }
                                pc += step;
                            }
                        }
                        mpos += alen;
                    }
                }

                if (patched == 0) {
                    if (logTag != null) {
                        PZOLogger.warn(String.format("[PZO Agent] No %s call sites matched (opcode 0x%02X) - %s inactive",
                            targetMethodName, targetOpcode, govClassName));
                    }
                    return null;
                }

                ByteArrayOutputStream outBaos = new ByteArrayOutputStream(b.length + 128);
                DataOutputStream outDos = new DataOutputStream(outBaos);
                outDos.write(b, 0, 8);
                outDos.writeShort(cpCount + 6);
                outDos.write(b, 10, pos - 10);
                outDos.write(cpExtBaos.toByteArray());
                outDos.write(rest);
                outDos.flush();

                if (logTag != null) {
                    PZOLogger.success(String.format("[PZO Agent] %s (%d call sites)", logTag, patched));
                }
                return outBaos.toByteArray();
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during call-site bytecode redirect (" + targetMethodName + "): " + t.getMessage());
            }
            return null;
        }

        private static String classNameAt(byte[] b, int[] tags, int[] tagOffsets, String[] utf8Strings, int cpCount, int classIdx) {
            if (classIdx <= 0 || classIdx >= cpCount || tags[classIdx] != 7) return null;
            int p = tagOffsets[classIdx] + 1;
            int nameIdx = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
            return (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : null;
        }

        /** Applies redirects in order, each on top of the last. Null if none of them applied. */
        private byte[] chain(byte[] original, java.util.function.UnaryOperator<byte[]>... steps) {
            byte[] current = original;
            boolean changed = false;
            for (java.util.function.UnaryOperator<byte[]> step : steps) {
                byte[] next = step.apply(current);
                if (next != null) {
                    current = next;
                    changed = true;
                }
            }
            return changed ? current : null;
        }

        private byte[] patchChunkSaveWorker(byte[] b) {
            // HotsaveAncilliarySystems is a private instance method (invokevirtual with Java 11+ nestmates)
            return redirectCallSites(
                b,
                0xB6,
                "zombie/iso/ChunkSaveWorker",
                "HotsaveAncilliarySystems",
                "()V",
                "com/pzoptimizer/HotSaveGovernor",
                "hotsaveAncilliarySystems",
                "(Ljava/lang/Object;)V",
                "Bytecode-patched ChunkSaveWorker: HotSaveGovernor mid-travel hot-save throttle armed"
            );
        }

        private byte[] patchWorldStreamer(byte[] b) {
            // Deferred hot-saves get flushed on the WorldStreamer thread, the same one vanilla saves on
            byte[] b1 = redirectCallSites(
                b,
                0xB6,
                "zombie/iso/ChunkSaveWorker",
                "Update",
                "(Lzombie/iso/IsoChunk;)V",
                "com/pzoptimizer/HotSaveGovernor",
                "update",
                "(Ljava/lang/Object;Ljava/lang/Object;)V",
                "Bytecode-patched WorldStreamer: HotSaveGovernor deferred hot-save flush armed"
            );
            byte[] base = b1 != null ? b1 : b;

            // StreamerWake: swap the fixed Thread.sleep for an idle park that can be woken
            byte[] b2 = redirectCallSites(
                base,
                0xB8,
                "java/lang/Thread",
                "sleep",
                "(J)V",
                "com/pzoptimizer/StreamerWake",
                "idle",
                "(J)V",
                "Bytecode-patched WorldStreamer: StreamerWake zero-latency park armed"
            );
            base = b2 != null ? b2 : base;

            // StreamerWake: hook jobQueue.add so the streamer thread is woken right away
            byte[] b3 = redirectCallSites(
                base,
                0xB6,
                "java/util/concurrent/ConcurrentLinkedQueue",
                "add",
                "(Ljava/lang/Object;)Z",
                "com/pzoptimizer/StreamerWake",
                "enqueueChunk",
                "(Ljava/util/concurrent/ConcurrentLinkedQueue;Ljava/lang/Object;)Z",
                "Bytecode-patched WorldStreamer: StreamerWake instantaneous enqueue signal armed"
            );
            return b3 != null ? b3 : base;
        }

        private byte[] redirectRecalcPropertiesIfNeeded(byte[] b) {
            return redirectCallSites(
                b,
                0xB6,
                "zombie/iso/IsoGridSquare",
                "RecalcPropertiesIfNeeded",
                "()V",
                "com/pzoptimizer/ChunkHandoffRecalcGovernor",
                "recalcPropertiesIfNeededFast",
                "(Ljava/lang/Object;)V",
                "Bytecode-patched IsoGridSquare: ChunkHandoffRecalcGovernor clean-square recalc gate armed"
            );
        }

        @SuppressWarnings("unchecked")
        private byte[] patchFileGuidTable(byte[] b) {
            return chain(b,
                cur -> redirectCallSites(cur, 0xB9, "java/util/Map", "get",
                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                    "com/pzoptimizer/LookupMemoGovernor", "mapGetFast",
                    "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;",
                    "Bytecode-patched FileGuidTable: LookupMemoGovernor O(1) GUID hash memo armed"),
                cur -> redirectCallSites(cur, 0xB9, "java/util/Map", "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    "com/pzoptimizer/LookupMemoGovernor", "mapPutFast",
                    "(Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    "Bytecode-patched FileGuidTable: LookupMemoGovernor put invalidation armed"),
                cur -> redirectCallSites(cur, 0xB9, "java/util/Map", "clear", "()V",
                    "com/pzoptimizer/LookupMemoGovernor", "mapClearFast", "(Ljava/util/Map;)V",
                    "Bytecode-patched FileGuidTable: LookupMemoGovernor clear invalidation armed"));
        }

        @SuppressWarnings("unchecked")
        private byte[] patchAnimationVariableHandlePool(byte[] b) {
            return chain(b,
                cur -> redirectCallSites(cur, 0xB9, "java/util/Map", "get",
                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                    "com/pzoptimizer/LookupMemoGovernor", "mapGetFast",
                    "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;",
                    "Bytecode-patched AnimationVariableHandlePool: LookupMemoGovernor O(1) handle memo armed"),
                cur -> redirectCallSites(cur, 0xB9, "java/util/Map", "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    "com/pzoptimizer/LookupMemoGovernor", "mapPutFast",
                    "(Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    "Bytecode-patched AnimationVariableHandlePool: LookupMemoGovernor put invalidation armed"));
        }

        private byte[] patchPropertyContainer(byte[] b) {
            return redirectCallSites(
                b,
                0xB6,
                "zombie/core/TilePropertyAliasMap",
                "getIDFromPropertyName",
                "(Ljava/lang/String;)I",
                "com/pzoptimizer/PropIdCacheGovernor",
                "getIDFromPropertyNameFast",
                "(Ljava/lang/Object;Ljava/lang/String;)I",
                "Bytecode-patched PropertyContainer: PropIdCacheGovernor property-ID fast cache armed"
            );
        }

        private byte[] patchIsoWorld(byte[] b) {
            // The alias map is rebuilt in place on every world load, so the cache has to be rebuilt after it
            return redirectCallSites(
                b,
                0xB6,
                "zombie/core/TilePropertyAliasMap",
                "Generate",
                "(Ljava/util/HashMap;)V",
                "com/pzoptimizer/PropIdCacheGovernor",
                "generate",
                "(Ljava/lang/Object;Ljava/util/HashMap;)V",
                "Bytecode-patched IsoWorld: PropIdCacheGovernor alias-map regeneration hook armed"
            );
        }

        private byte[] patchAnimationPlayer(byte[] b) {
            byte[] withAlloc = redirectCallSites(b, 0xB8, "zombie/core/physics/RagdollController", "alloc",
                "()Lzombie/core/physics/RagdollController;",
                "com/pzoptimizer/RagdollGateGovernor", "allocController",
                "()Lzombie/core/physics/RagdollController;",
                "Bytecode-patched AnimationPlayer: RagdollGateGovernor controller alloc tracking armed");
            if (withAlloc == null) return null;
            byte[] withRelease = redirectCallSites(withAlloc, 0xB8, "zombie/util/Pool", "tryRelease",
                "(Lzombie/util/IPooledObject;)Lzombie/util/IPooledObject;",
                "com/pzoptimizer/RagdollGateGovernor", "releaseController",
                "(Lzombie/util/IPooledObject;)Lzombie/util/IPooledObject;",
                "Bytecode-patched AnimationPlayer: RagdollGateGovernor controller release tracking armed");
            // Half-installed tracking would undercount live ragdolls, so ship neither unless both apply
            if (withRelease == null) return null;
            RagdollGateGovernor.markTrackingInstalled();
            return withRelease;
        }

        private byte[] patchIsoGameCharacter(byte[] b) {
            try {
                DataInputStream dis = new DataInputStream(new ByteArrayInputStream(b));
                int magic = dis.readInt();
                int minor = dis.readUnsignedShort();
                int major = dis.readUnsignedShort();
                int cpCount = dis.readUnsignedShort();

                ByteArrayOutputStream cpBaos = new ByteArrayOutputStream();
                DataOutputStream cpDos = new DataOutputStream(cpBaos);

                String[] utf8Strings = new String[cpCount + 8];
                int i = 1;
                while (i < cpCount) {
                    int tag = dis.readUnsignedByte();
                    cpDos.writeByte(tag);
                    if (tag == 1) {
                        String s = dis.readUTF();
                        cpDos.writeUTF(s);
                        utf8Strings[i] = s;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        cpDos.writeShort(dis.readUnsignedShort());
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18 || tag == 3 || tag == 4) {
                        cpDos.writeInt(dis.readInt());
                    } else if (tag == 5 || tag == 6) {
                        cpDos.writeLong(dis.readLong());
                        i++;
                    } else if (tag == 15) {
                        cpDos.writeByte(dis.readUnsignedByte());
                        cpDos.writeShort(dis.readUnsignedShort());
                    } else {
                        return null;
                    }
                    i++;
                }

                // Append RagdollGateGovernor.isRagdollFast(Object)Z
                int govClassUtf8 = cpCount;
                cpDos.writeByte(1); cpDos.writeUTF("com/pzoptimizer/RagdollGateGovernor");
                int govClass = cpCount + 1;
                cpDos.writeByte(7); cpDos.writeShort(govClassUtf8);
                int govMethodNameUtf8 = cpCount + 2;
                cpDos.writeByte(1); cpDos.writeUTF("isRagdollFast");
                int govMethodDescUtf8 = cpCount + 3;
                cpDos.writeByte(1); cpDos.writeUTF("(Ljava/lang/Object;)Z");
                int govNat = cpCount + 4;
                cpDos.writeByte(12); cpDos.writeShort(govMethodNameUtf8); cpDos.writeShort(govMethodDescUtf8);
                int govMethodRef = cpCount + 5;
                cpDos.writeByte(10); cpDos.writeShort(govClass); cpDos.writeShort(govNat);

                int newCpCount = cpCount + 6;

                ByteArrayOutputStream outBaos = new ByteArrayOutputStream(b.length + 64);
                DataOutputStream outDos = new DataOutputStream(outBaos);
                outDos.writeInt(magic);
                outDos.writeShort(minor);
                outDos.writeShort(major);
                outDos.writeShort(newCpCount);
                outDos.write(cpBaos.toByteArray());

                outDos.writeShort(dis.readUnsignedShort());
                outDos.writeShort(dis.readUnsignedShort());
                outDos.writeShort(dis.readUnsignedShort());

                int ifaces = dis.readUnsignedShort();
                outDos.writeShort(ifaces);
                for (int k = 0; k < ifaces; k++) outDos.writeShort(dis.readUnsignedShort());

                int fields = dis.readUnsignedShort();
                outDos.writeShort(fields);
                for (int f = 0; f < fields; f++) {
                    outDos.writeShort(dis.readUnsignedShort());
                    outDos.writeShort(dis.readUnsignedShort());
                    outDos.writeShort(dis.readUnsignedShort());
                    int attrs = dis.readUnsignedShort();
                    outDos.writeShort(attrs);
                    for (int a = 0; a < attrs; a++) {
                        outDos.writeShort(dis.readUnsignedShort());
                        int len = dis.readInt();
                        outDos.writeInt(len);
                        outDos.write(dis.readNBytes(len));
                    }
                }

                int methods = dis.readUnsignedShort();
                outDos.writeShort(methods);
                boolean patched = false;

                for (int m = 0; m < methods; m++) {
                    int access = dis.readUnsignedShort();
                    int nameIdx = dis.readUnsignedShort();
                    int descIdx = dis.readUnsignedShort();
                    outDos.writeShort(access);
                    outDos.writeShort(nameIdx);
                    outDos.writeShort(descIdx);

                    String mName = (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : "";
                    String mDesc = (descIdx > 0 && descIdx < cpCount) ? utf8Strings[descIdx] : "";

                    int attrs = dis.readUnsignedShort();
                    outDos.writeShort(attrs);

                    for (int a = 0; a < attrs; a++) {
                        int anameIdx = dis.readUnsignedShort();
                        int alen = dis.readInt();
                        String aname = (anameIdx > 0 && anameIdx < cpCount) ? utf8Strings[anameIdx] : "";

                        if ("Code".equals(aname) && "isRagdoll".equals(mName) && "()Z".equals(mDesc)) {
                            int maxStack = dis.readUnsignedShort();
                            int maxLocals = dis.readUnsignedShort();
                            int codeLen = dis.readInt();
                            dis.readNBytes(codeLen);
                            int exTableLen = dis.readUnsignedShort();
                            dis.readNBytes(exTableLen * 8);
                            int codeAttrs = dis.readUnsignedShort();
                            for (int ca = 0; ca < codeAttrs; ca++) {
                                dis.readUnsignedShort();
                                int calen = dis.readInt();
                                dis.readNBytes(calen);
                            }

                            byte refHi = (byte) ((govMethodRef >> 8) & 0xFF);
                            byte refLo = (byte) (govMethodRef & 0xFF);
                            byte[] fastCode = new byte[] {
                                0x2A,                       // aload_0
                                (byte) 0xB8, refHi, refLo,  // invokestatic RagdollGateGovernor.isRagdollFast(Object)Z
                                (byte) 0xAC                 // ireturn
                            };

                            ByteArrayOutputStream caBaos = new ByteArrayOutputStream(32);
                            DataOutputStream caDos = new DataOutputStream(caBaos);
                            caDos.writeShort(Math.max(maxStack, 1));
                            caDos.writeShort(Math.max(maxLocals, 1));
                            caDos.writeInt(fastCode.length);
                            caDos.write(fastCode);
                            caDos.writeShort(0); // exTableLen = 0
                            caDos.writeShort(0); // codeAttrs = 0 (branchless body needs no StackMapTable)
                            caDos.flush();

                            byte[] caBytes = caBaos.toByteArray();
                            outDos.writeShort(anameIdx);
                            outDos.writeInt(caBytes.length);
                            outDos.write(caBytes);
                            patched = true;
                        } else {
                            outDos.writeShort(anameIdx);
                            outDos.writeInt(alen);
                            outDos.write(dis.readNBytes(alen));
                        }
                    }
                }

                int cattrs = dis.readUnsignedShort();
                outDos.writeShort(cattrs);
                for (int ca = 0; ca < cattrs; ca++) {
                    outDos.writeShort(dis.readUnsignedShort());
                    int len = dis.readInt();
                    outDos.writeInt(len);
                    outDos.write(dis.readNBytes(len));
                }

                if (patched) {
                    PZOLogger.success("[PZO Agent] Bytecode-patched IsoGameCharacter.isRagdoll: RagdollGateGovernor direct field gate armed (ModelManager lookup bypassed)");
                    return outBaos.toByteArray();
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during IsoGameCharacter bytecode transform: " + t.getMessage());
            }
            return null;
        }

        private byte[] patchIsoAnimal(byte[] b) {
            byte[] out = prefixSkipIfTrue(b, "updateLOS", "()V", "com/pzoptimizer/AnimalLosSkipGovernor", "shouldSkipUpdateLOS");
            if (out != null) {
                PZOLogger.success("[PZO Agent] Bytecode-patched IsoAnimal.updateLOS: AnimalLosSkipGovernor distant calm-animal LOS skip armed");
            }
            return out;
        }

        private byte[] patchPathfindNativeThread(byte[] b) {
            byte[] out = prefixSkipIfTrue(b, "updateThread", "()V", "com/pzoptimizer/PathfindGovernor", "updateThread");
            if (out != null) {
                PZOLogger.success("[PZO Agent] Bytecode-patched PathfindNativeThread.updateThread: PathfindGovernor request budget and square merge armed");
            }
            return out;
        }

        private byte[] patchPathfindNative(byte[] b) {
            return redirectCallSites(b, 0xB6, "zombie/pathfind/nativeCode/VehicleState", "check", "()Z",
                "com/pzoptimizer/PathfindGovernor", "vehicleCheck", "(Ljava/lang/Object;)Z",
                "Bytecode-patched PathfindNative.updateMain: PathfindGovernor vehicle navmesh throttle armed");
        }

        /** Prepends "if (gov(this)) return;" to a no-arg void instance method. gov is a static (Object)Z method. */
        private byte[] prefixSkipIfTrue(byte[] b, String targetName, String targetDesc, String govClassName, String govMethodName) {
            try {
                DataInputStream dis = new DataInputStream(new ByteArrayInputStream(b));
                int magic = dis.readInt();
                int minor = dis.readUnsignedShort();
                int major = dis.readUnsignedShort();
                int cpCount = dis.readUnsignedShort();

                ByteArrayOutputStream cpBaos = new ByteArrayOutputStream();
                DataOutputStream cpDos = new DataOutputStream(cpBaos);

                String[] utf8Strings = new String[cpCount + 16];
                int i = 1;
                while (i < cpCount) {
                    int tag = dis.readUnsignedByte();
                    cpDos.writeByte(tag);
                    if (tag == 1) {
                        String s = dis.readUTF();
                        cpDos.writeUTF(s);
                        utf8Strings[i] = s;
                    } else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
                        cpDos.writeShort(dis.readUnsignedShort());
                    } else if (tag == 9 || tag == 10 || tag == 11 || tag == 12 || tag == 17 || tag == 18 || tag == 3 || tag == 4) {
                        cpDos.writeInt(dis.readInt());
                    } else if (tag == 5 || tag == 6) {
                        cpDos.writeLong(dis.readLong());
                        i++;
                    } else if (tag == 15) {
                        cpDos.writeByte(dis.readUnsignedByte());
                        cpDos.writeShort(dis.readUnsignedShort());
                    } else {
                        return null;
                    }
                    i++;
                }

                int govClassUtf8 = cpCount;
                cpDos.writeByte(1); cpDos.writeUTF(govClassName);
                int govClass = cpCount + 1;
                cpDos.writeByte(7); cpDos.writeShort(govClassUtf8);
                int govMethodNameUtf8 = cpCount + 2;
                cpDos.writeByte(1); cpDos.writeUTF(govMethodName);
                int govMethodDescUtf8 = cpCount + 3;
                cpDos.writeByte(1); cpDos.writeUTF("(Ljava/lang/Object;)Z");
                int govNat = cpCount + 4;
                cpDos.writeByte(12); cpDos.writeShort(govMethodNameUtf8); cpDos.writeShort(govMethodDescUtf8);
                int govMethodRef = cpCount + 5;
                cpDos.writeByte(10); cpDos.writeShort(govClass); cpDos.writeShort(govNat);

                int newCpCount = cpCount + 6;

                ByteArrayOutputStream outBaos = new ByteArrayOutputStream(b.length + 128);
                DataOutputStream outDos = new DataOutputStream(outBaos);
                outDos.writeInt(magic);
                outDos.writeShort(minor);
                outDos.writeShort(major);
                outDos.writeShort(newCpCount);
                outDos.write(cpBaos.toByteArray());

                outDos.writeShort(dis.readUnsignedShort());
                outDos.writeShort(dis.readUnsignedShort());
                outDos.writeShort(dis.readUnsignedShort());

                int ifaces = dis.readUnsignedShort();
                outDos.writeShort(ifaces);
                for (int k = 0; k < ifaces; k++) outDos.writeShort(dis.readUnsignedShort());

                int fields = dis.readUnsignedShort();
                outDos.writeShort(fields);
                for (int f = 0; f < fields; f++) {
                    outDos.writeShort(dis.readUnsignedShort());
                    outDos.writeShort(dis.readUnsignedShort());
                    outDos.writeShort(dis.readUnsignedShort());
                    int attrs = dis.readUnsignedShort();
                    outDos.writeShort(attrs);
                    for (int a = 0; a < attrs; a++) {
                        outDos.writeShort(dis.readUnsignedShort());
                        int len = dis.readInt();
                        outDos.writeInt(len);
                        outDos.write(dis.readNBytes(len));
                    }
                }

                int methods = dis.readUnsignedShort();
                outDos.writeShort(methods);
                boolean patched = false;

                for (int m = 0; m < methods; m++) {
                    int access = dis.readUnsignedShort();
                    int nameIdx = dis.readUnsignedShort();
                    int descIdx = dis.readUnsignedShort();
                    outDos.writeShort(access);
                    outDos.writeShort(nameIdx);
                    outDos.writeShort(descIdx);

                    String mName = (nameIdx > 0 && nameIdx < cpCount) ? utf8Strings[nameIdx] : "";
                    String mDesc = (descIdx > 0 && descIdx < cpCount) ? utf8Strings[descIdx] : "";

                    int attrs = dis.readUnsignedShort();
                    outDos.writeShort(attrs);

                    for (int a = 0; a < attrs; a++) {
                        int anameIdx = dis.readUnsignedShort();
                        int alen = dis.readInt();
                        String aname = (anameIdx > 0 && anameIdx < cpCount) ? utf8Strings[anameIdx] : "";

                        if ("Code".equals(aname) && targetName.equals(mName) && targetDesc.equals(mDesc) && (access & 0x0008) == 0) {
                            int maxStack = dis.readUnsignedShort();
                            int maxLocals = dis.readUnsignedShort();
                            int codeLen = dis.readInt();
                            byte[] origCode = dis.readNBytes(codeLen);
                            int exTableLen = dis.readUnsignedShort();
                            byte[] exTable = dis.readNBytes(exTableLen * 8);
                            int codeAttrs = dis.readUnsignedShort();

                            byte refHi = (byte) ((govMethodRef >> 8) & 0xFF);
                            byte refLo = (byte) (govMethodRef & 0xFF);
                            byte[] prefix = new byte[] {
                                0x2A,                       // 0: aload_0
                                (byte) 0xB8, refHi, refLo,  // 1: invokestatic gov(Object)Z
                                (byte) 0x99, 0x00, 0x04,    // 4: ifeq +4 -> offset 8
                                (byte) 0xB1                 // 7: return
                            };

                            // Shift the exception table PCs by 8 if there are any
                            for (int ex = 0; ex < exTableLen; ex++) {
                                int base = ex * 8;
                                int startPc = (((exTable[base] & 0xFF) << 8) | (exTable[base + 1] & 0xFF)) + prefix.length;
                                int endPc = (((exTable[base + 2] & 0xFF) << 8) | (exTable[base + 3] & 0xFF)) + prefix.length;
                                int handlerPc = (((exTable[base + 4] & 0xFF) << 8) | (exTable[base + 5] & 0xFF)) + prefix.length;
                                exTable[base] = (byte) ((startPc >> 8) & 0xFF);
                                exTable[base + 1] = (byte) (startPc & 0xFF);
                                exTable[base + 2] = (byte) ((endPc >> 8) & 0xFF);
                                exTable[base + 3] = (byte) (endPc & 0xFF);
                                exTable[base + 4] = (byte) ((handlerPc >> 8) & 0xFF);
                                exTable[base + 5] = (byte) (handlerPc & 0xFF);
                            }

                            byte[] newCode = new byte[prefix.length + origCode.length];
                            System.arraycopy(prefix, 0, newCode, 0, prefix.length);
                            System.arraycopy(origCode, 0, newCode, prefix.length, origCode.length);

                            ByteArrayOutputStream caBaos = new ByteArrayOutputStream();
                            DataOutputStream caDos = new DataOutputStream(caBaos);
                            caDos.writeShort(Math.max(maxStack, 1));
                            caDos.writeShort(maxLocals);
                            caDos.writeInt(newCode.length);
                            caDos.write(newCode);
                            caDos.writeShort(exTableLen);
                            caDos.write(exTable);

                            List<Integer> retainedAttrNames = new ArrayList<>();
                            List<byte[]> retainedAttrPayloads = new ArrayList<>();

                            for (int ca = 0; ca < codeAttrs; ca++) {
                                int canameIdx = dis.readUnsignedShort();
                                int calen = dis.readInt();
                                byte[] cadata = dis.readNBytes(calen);
                                String caname = (canameIdx > 0 && canameIdx < cpCount) ? utf8Strings[canameIdx] : "";

                                if ("LocalVariableTable".equals(caname) || "LocalVariableTypeTable".equals(caname) || "LineNumberTable".equals(caname)) {
                                    continue;
                                }

                                if ("StackMapTable".equals(caname)) {
                                    DataInputStream smDis = new DataInputStream(new ByteArrayInputStream(cadata));
                                    int numEntries = smDis.readUnsignedShort();
                                    ByteArrayOutputStream smBaos = new ByteArrayOutputStream();
                                    DataOutputStream smDos = new DataOutputStream(smBaos);
                                    smDos.writeShort(numEntries + 1);
                                    smDos.writeByte(0x08); // same_frame at offset 8

                                    if (numEntries > 0) {
                                        int firstTag = smDis.readUnsignedByte();
                                        // A first frame at offset 0 can't be shifted behind the inserted one
                                        if (firstTag == 0 || firstTag == 64) return null;
                                        if (firstTag >= 0 && firstTag <= 63) {
                                            smDos.writeByte(firstTag - 1);
                                        } else if (firstTag >= 64 && firstTag <= 127) {
                                            smDos.writeByte(firstTag - 1);
                                            copyVerificationTypeInfo(smDis, smDos);
                                        } else if (firstTag == 247) {
                                            smDos.writeByte(247);
                                            int delta = smDis.readUnsignedShort();
                                            smDos.writeShort(delta - 1);
                                            copyVerificationTypeInfo(smDis, smDos);
                                        } else if (firstTag >= 248 && firstTag <= 251) {
                                            smDos.writeByte(firstTag);
                                            int delta = smDis.readUnsignedShort();
                                            smDos.writeShort(delta - 1);
                                        } else if (firstTag == 252 || firstTag == 253 || firstTag == 254) {
                                            smDos.writeByte(firstTag);
                                            int delta = smDis.readUnsignedShort();
                                            smDos.writeShort(delta - 1);
                                            int numLocals = firstTag - 251;
                                            for (int l = 0; l < numLocals; l++) copyVerificationTypeInfo(smDis, smDos);
                                        } else if (firstTag == 255) {
                                            smDos.writeByte(255);
                                            int delta = smDis.readUnsignedShort();
                                            smDos.writeShort(delta - 1);
                                            int numL = smDis.readUnsignedShort();
                                            smDos.writeShort(numL);
                                            for (int l = 0; l < numL; l++) copyVerificationTypeInfo(smDis, smDos);
                                            int numS = smDis.readUnsignedShort();
                                            smDos.writeShort(numS);
                                            for (int s = 0; s < numS; s++) copyVerificationTypeInfo(smDis, smDos);
                                        } else {
                                            smDos.writeByte(firstTag);
                                            int delta = smDis.readUnsignedShort();
                                            smDos.writeShort(delta - 1);
                                        }
                                        byte[] remainingSm = smDis.readAllBytes();
                                        smDos.write(remainingSm);
                                    }
                                    retainedAttrNames.add(canameIdx);
                                    retainedAttrPayloads.add(smBaos.toByteArray());
                                } else {
                                    retainedAttrNames.add(canameIdx);
                                    retainedAttrPayloads.add(cadata);
                                }
                            }

                            caDos.writeShort(retainedAttrNames.size());
                            for (int k = 0; k < retainedAttrNames.size(); k++) {
                                caDos.writeShort(retainedAttrNames.get(k));
                                caDos.writeInt(retainedAttrPayloads.get(k).length);
                                caDos.write(retainedAttrPayloads.get(k));
                            }

                            byte[] caBytes = caBaos.toByteArray();
                            outDos.writeShort(anameIdx);
                            outDos.writeInt(caBytes.length);
                            outDos.write(caBytes);
                            patched = true;
                        } else {
                            outDos.writeShort(anameIdx);
                            outDos.writeInt(alen);
                            outDos.write(dis.readNBytes(alen));
                        }
                    }
                }

                int cattrs = dis.readUnsignedShort();
                outDos.writeShort(cattrs);
                for (int ca = 0; ca < cattrs; ca++) {
                    outDos.writeShort(dis.readUnsignedShort());
                    int len = dis.readInt();
                    outDos.writeInt(len);
                    outDos.write(dis.readNBytes(len));
                }

                if (patched) {
                    return outBaos.toByteArray();
                }
            } catch (Throwable t) {
                PZOLogger.warn("[PZO Agent] Non-fatal notice during " + targetName + " prefix transform: " + t.getMessage());
            }
            return null;
        }
    }

    private static byte[] patchRingBuffer(byte[] classfileBuffer, ClassLoader loader) {
        byte[] rb = LaunchOptimization.SPRITE_OPENGL_BACKEND.enabled()
            ? SpriteOpenGLBackendPatch.transform(classfileBuffer, loader) : null;
        if (rb != null && LaunchOptimization.AHRI_SPRITE_PACKING.enabled()) {
            byte[] packed = SpriteQuadWriterPatch.transformAhri(rb, loader);
            if (packed != null) {
                PZOLogger.info("[Ahri] Native sprite packing armed");
                return packed;
            }
        }
        if (rb == null) {
            rb = AsmSupport.transform(classfileBuffer, loader, "SpriteRenderer ring persistent", PersistentSpriteVboAsm::patchRingBuffer);
            if (rb != null) {
                PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer$RingBuffer.create: ring buffers registered for persistent mapping");
            }
        }
        if (LaunchOptimization.SPRITE_QUAD_WRITER.enabled()) {
            byte[] quad = AsmSupport.transform(rb != null ? rb : classfileBuffer, loader, "SpriteRenderer quad writes", SpriteQuadWriterPatch::patch);
            if (quad != null) {
                PZOLogger.success("[PZO Agent] ASM-patched SpriteRenderer$RingBuffer.add: sprite vertices written with one position update");
                rb = quad;
            }
        }
        return rb;
    }
}
