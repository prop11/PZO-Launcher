package com.pzoptimizer;

import fmod.fmod.FMODManager;
import fmod.fmod.FMODSoundBank;
import zombie.AmbientStreamManager;
import zombie.BaseAmbientStreamManager;
import zombie.BaseSoundManager;
import zombie.DummyAmbientStreamManager;
import zombie.DummySoundManager;
import zombie.SoundManager;
import zombie.audio.BaseSoundBank;
import zombie.audio.DummySoundBank;
import zombie.core.Core;
import zombie.core.skinnedmodel.advancedanimation.AnimationSet;
import zombie.gameStates.TISLogoState;

/**
 * Boot and loading-screen time savers, each its own launch option:
 *
 * JVM_FmodAsync: FMOD's start-up (the sound system plus its bank files, about 1.6 s) runs on its own thread while the
 * game loads fonts, mods, translations and Lua. The sound managers read parameters and volume controls out of those
 * banks when they're built, so until FMOD is ready they're the game's own silent stand-ins, and the real ones are built
 * right before the scripts load, the first thing that needs sound.
 *
 * JVM_AnimSetsAtBoot: the player and zombie animation sets (about 1.1 s of XML) are read on a thread once the scripts
 * have loaded, instead of on the loading thread when the first character is made. Anything that asks for an animation
 * set, or clears them, waits for that thread first.
 *
 * JVM_SkipLogos, JVM_NoLoadFade (no fade to black after the loading screen or the main menu) and JVM_NoIntroWait
 * (a new game offers "click to start" when loading is done, not after the 33 s intro text).
 */
public final class BootFast {
    private static final String[] ANIM_SETS = {"player", "zombie", "player-vehicle", "zombie-crawler"};

    private static volatile Thread fmod;
    private static volatile Throwable fmodFailure;
    private static boolean managersDeferred;
    private static volatile Thread animSets;
    private static long fmodStarted;

    private BootFast() {}

    /** Replaces FMODManager.instance.init() in GameWindow.mainThreadInit. */
    public static void startFmod(FMODManager ignored) {
        if (!LaunchOptimization.FMOD_ASYNC.enabled()) {
            FMODManager.instance.init();
            return;
        }
        fmodStarted = System.nanoTime();
        Thread t = new Thread(() -> {
            try {
                FMODManager.instance.init();
            } catch (Throwable e) {
                fmodFailure = e;
            }
        }, "PZO-FMOD-Init");
        t.setDaemon(true);
        fmod = t;
        t.start();
    }

    public static BaseSoundManager soundManager() {
        if (fmod == null) return new SoundManager();
        managersDeferred = true;
        return new DummySoundManager();
    }

    public static BaseAmbientStreamManager ambientManager() {
        if (fmod == null) return new AmbientStreamManager();
        managersDeferred = true;
        return new DummyAmbientStreamManager();
    }

    public static BaseSoundBank soundBank() {
        if (fmod == null) return new FMODSoundBank();
        managersDeferred = true;
        return new DummySoundBank();
    }

    /** Start of GameWindow.initShared, before the scripts load. */
    public static void joinFmod() {
        Thread t = fmod;
        if (t == null) return;
        long waitStart = System.nanoTime();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        fmod = null;
        if (fmodFailure != null) {
            // Stock would have thrown this from mainThreadInit
            Throwable f = fmodFailure;
            fmodFailure = null;
            if (f instanceof RuntimeException r) throw r;
            if (f instanceof Error e) throw e;
            throw new RuntimeException(f);
        }
        if (managersDeferred) {
            managersDeferred = false;
            SoundManager.instance = new SoundManager();
            AmbientStreamManager.instance = new AmbientStreamManager();
            BaseSoundBank.instance = new FMODSoundBank();
            Core core = Core.getInstance();
            SoundManager.instance.setSoundVolume(core.getOptionSoundVolume() / 10.0F);
            SoundManager.instance.setMusicVolume(core.getOptionMusicVolume() / 10.0F);
            SoundManager.instance.setAmbientVolume(core.getOptionAmbientVolume() / 10.0F);
            SoundManager.instance.setVehicleEngineVolume(core.getOptionVehicleEngineVolume() / 10.0F);
        }
        PZOLogger.info(String.format("[BootFast] FMOD started alongside the boot (%.0f ms, waited %.0f ms)",
            (System.nanoTime() - fmodStarted) / 1e6, (System.nanoTime() - waitStart) / 1e6));
    }

    /** After ScriptManager.instance.Load() in GameWindow.initShared. */
    public static void startAnimSets() {
        if (!LaunchOptimization.ANIM_SETS_AT_BOOT.enabled() || animSets != null) return;
        long t0 = System.nanoTime();
        Thread t = new Thread(() -> {
            for (String name : ANIM_SETS) {
                try {
                    AnimationSet.GetAnimationSet(name, false);
                } catch (Throwable e) {
                    PZOLogger.warn("[BootFast] Animation set " + name + " left to the game: " + e);
                }
            }
            PZOLogger.info(String.format("[BootFast] Player and zombie animation sets read at boot in %.0f ms", (System.nanoTime() - t0) / 1e6));
        }, "PZO-AnimSets");
        t.setDaemon(true);
        animSets = t;
        t.start();
    }

    /** Start of AnimationSet.GetAnimationSet and AnimationSet.Reset: the map is a plain HashMap. */
    public static void awaitAnimSets() {
        Thread t = animSets;
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        animSets = null;
    }

    /** Start of TISLogoState.update: straight to the end of the logos. */
    public static void skipLogos(TISLogoState state) {
        state.stage = 3;
        state.alpha = 0f;
    }

    /** Stands in for this.time where GameLoadingState decides whether a new game may offer "click to start". */
    public static float introTime(float time) {
        return Math.max(time, 33.0f);
    }
}
