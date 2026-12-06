package com.pzoptimizer;

import java.time.Instant;
import java.util.concurrent.atomic.LongAdder;
import zombie.core.Core;

/** Debug session totals for work executed by PZO's parallel paths. */
public final class ThreadingDiagnostics {
    public enum Phase {
        DEPTH_MAPS, BONE_UPDATES, ACTION_READS,
        PUDDLES, PLAYER_SIGHT;

        private Counts counts() {
            return DebugCounts.PHASES[ordinal()];
        }

        private boolean configured() {
            return switch (this) {
                case DEPTH_MAPS -> DepthMapParallel.active;
                case BONE_UPDATES -> BoneBatch.isActive();
                case ACTION_READS -> ActionParallel.isActive();
                case PUDDLES -> PuddleFrameCache.active && PuddleFrameCache.useWorkers;
                case PLAYER_SIGHT -> LaunchOptimization.PLAYER_SIGHT_BATCH.enabled();
            };
        }

        public void completed(boolean worker) {
            if (enabled()) counts().completed(worker);
        }

        public void failed() {
            if (enabled()) counts().failed.increment();
        }

        public void fallback() {
            if (enabled()) counts().fallbacks.increment();
        }
    }

    private static final class Counts {
        private final LongAdder worker = new LongAdder();
        private final LongAdder caller = new LongAdder();
        private final LongAdder failed = new LongAdder();
        private final LongAdder fallbacks = new LongAdder();

        private void completed(boolean onWorker) {
            (onWorker ? worker : caller).increment();
        }
    }

    private static final class DebugCounts {
        private static final Counts[] PHASES = new Counts[Phase.values().length];

        static {
            for (int i = 0; i < PHASES.length; i++) PHASES[i] = new Counts();
        }
    }

    private ThreadingDiagnostics() {}

    private static boolean enabled() {
        return Core.debug;
    }

    static FrameWorkers.Task track(Phase phase, FrameWorkers.Task task) {
        if (!enabled()) return task;
        Counts counts = phase.counts();
        Thread caller = Thread.currentThread();
        return index -> {
            try {
                task.run(index);
                counts.completed(Thread.currentThread() != caller);
            } catch (Throwable failure) {
                counts.failed.increment();
                throw failure;
            }
        };
    }

    static String summary(boolean finalReport) {
        StringBuilder out = new StringBuilder()
            .append('[').append(Instant.now()).append("] PZO threading ")
            .append(finalReport ? "final totals" : "session totals")
            .append(" (completed jobs by thread; caller is the game or server thread for frame jobs)");
        for (Phase phase : Phase.values()) {
            Counts c = phase.counts();
            out.append(System.lineSeparator()).append("  ").append(phase.name())
                .append(" worker=").append(c.worker.sum())
                .append(" caller=").append(c.caller.sum())
                .append(" failed=").append(c.failed.sum())
                .append(" fallback=").append(c.fallbacks.sum())
                .append(" configured=").append(phase.configured());
        }
        return out.toString();
    }
}
