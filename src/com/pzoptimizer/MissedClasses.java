package com.pzoptimizer;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A game class that loads while another class is being patched never reaches the transformer (the JVM skips nested
 * loads), so it runs stock with no trace in the log. FBORenderChunk did this on 42.23, which left PZOE's lighting and
 * blood hooks out. The -pzo_fsr recheck caused it: retransforming a class verifies it, and the classes the verifier
 * loads skip every transformer (209 of them offline). After that recheck, once the world is loaded and 30 s later I
 * retransform every game class the transformer never saw, which puts body-only patches in; ones that add members fail
 * and stay stock, as they would have anyway.
 */
final class MissedClasses {
    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    static volatile boolean armed;
    private static boolean laterQueued;

    private MissedClasses() {}

    static void seen(String internalName) {
        if (internalName != null && internalName.startsWith("zombie/")) SEEN.add(internalName);
    }

    /** GameLoadingState.SendDone / Done. Sweeps now and once more after the first frames have drawn. */
    static synchronized void worldLoaded() {
        sweep("world loaded");
        if (laterQueued) return;
        laterQueued = true;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                return;
            }
            sweep("30 s in");
        }, "PZO missed class sweep");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void sweep(String when) {
        Instrumentation inst = PZOptimAgent.getInstrumentation();
        if (!armed || inst == null || !inst.isRetransformClassesSupported()) return;
        long start = System.nanoTime();
        List<String> fixed = new ArrayList<>(), failed = new ArrayList<>();
        int rounds = 0;
        try {
            // Retransforming verifies each class, which can load more classes past the transformer, so go again
            // until nothing new turns up
            while (rounds < 8) {
                List<Class<?>> missed = new ArrayList<>();
                for (Class<?> c : inst.getAllLoadedClasses()) {
                    String name = c.getName();
                    if (!name.startsWith("zombie.") || c.isArray()) continue;
                    String internal = name.replace('.', '/');
                    if (SEEN.contains(internal) || !inst.isModifiableClass(c)) continue;
                    // Marked first, so a class that can't be retransformed isn't tried again
                    SEEN.add(internal);
                    missed.add(c);
                }
                if (missed.isEmpty()) break;
                rounds++;
                try {
                    inst.retransformClasses(missed.toArray(new Class<?>[0]));
                    for (Class<?> c : missed) fixed.add(c.getName());
                } catch (Throwable batch) {
                    // One class that can't change fails the whole batch
                    for (Class<?> c : missed) {
                        try {
                            inst.retransformClasses(c);
                            fixed.add(c.getName());
                        } catch (Throwable t) {
                            failed.add(c.getName() + " (" + t.getClass().getSimpleName() + ")");
                        }
                    }
                }
            }
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Agent] Missed class sweep (" + when + ") stopped: " + t);
            return;
        }
        if (fixed.isEmpty() && failed.isEmpty()) return;
        long ms = (System.nanoTime() - start) / 1_000_000;
        PZOLogger.info("[PZO Agent] Missed class sweep (" + when + ", " + ms + " ms, " + rounds + " rounds): "
            + fixed.size() + " game classes loaded without passing the transformer were retransformed"
            + (failed.isEmpty() ? "" : ", " + failed.size() + " left stock"));
        PZOLogger.info("[PZO Agent] Missed class sweep (" + when + ") retransformed: " + String.join(", ", fixed));
        if (!failed.isEmpty()) PZOLogger.info("[PZO Agent] Missed class sweep (" + when + ") left stock: " + String.join(", ", failed));
    }
}
