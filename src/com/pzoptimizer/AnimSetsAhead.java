package com.pzoptimizer;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Animals' animations read while the save loads (JVM_AnimSetsAhead).
 *
 * The game reads a character's animation set (every state folder under media/AnimSets/<set>, one XML each) and its
 * action group the first time a character of that kind is made. Players and zombies are made while the world loads,
 * but an animal kind that isn't near the player then gets read in the frame the first one shows up: a hitch the first
 * time you meet a deer, a pig or a rat. Every animal definition's set and group are now read at the end of the
 * loading screen, by the same names and on the same loading thread the game uses, so the result is the same. That happens while
 * the loading thread waits for the file workers, and SendDone only reads them if that wait never came.
 */
public final class AnimSetsAhead {

    public static volatile boolean active = true;
    private static volatile int lastCount;
    private static volatile long lastNanos;

    private AnimSetsAhead() {}

    private static volatile boolean readThisLoad;

    static void loadStarted() {
        readThisLoad = false;
    }

    /**
     * The loading thread has queued the last assets and waits for the file workers (often 10 s or more). The world and
     * the animal definitions are in by then, so I read the sets during that wait.
     */
    static void assetsWait() {
        worldLoaded();
    }

    /** GameLoadingState.SendDone / Done, through ModelShadersAhead.worldLoaded; nothing left if assetsWait ran. */
    static void worldLoaded() {
        if (!active || readThisLoad) return;
        // These tables are plain HashMaps the loading thread fills while a save loads; any other caller stays out
        if (!"GameLoadingThread".equals(Thread.currentThread().getName())) return;
        try {
            long t0 = System.nanoTime();
            Set<String> names = new LinkedHashSet<>();
            for (zombie.characters.animals.AnimalDefinitions def : zombie.characters.animals.AnimalDefinitions.getAnimalDefsArray()) {
                if (def != null && def.animset != null && !def.animset.isEmpty()) names.add(def.animset);
            }
            for (String n : names) {
                zombie.core.skinnedmodel.advancedanimation.AnimationSet.GetAnimationSet(n, false);
                zombie.characters.action.ActionGroup.getActionGroup(n);
            }
            readThisLoad = true;
            lastCount = names.size();
            lastNanos = System.nanoTime() - t0;
            PZOLogger.info(String.format("[AnimSetsAhead] %d animal animation sets read with the save in %.0f ms", lastCount, lastNanos / 1e6));
        } catch (Throwable t) {
            PZOLogger.warn("[AnimSetsAhead] left to the game: " + t);
        }
    }

    public static String summary() {
        return "sets=" + lastCount + " ms=" + (lastNanos / 1_000_000L);
    }
}
