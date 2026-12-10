package com.pzoptimizer;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import zombie.characters.animals.pathfind.AnimalPathfind;
import zombie.core.logger.ExceptionLogger;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.network.GameClient;
import zombie.util.CappedConcurrentQueue;

/**
 * JVM_ParallelChunkRecalc. The world streamer loads a chunk and then works out collision, pathing and vision for every
 * square of it, one chunk at a time. That second part only ever reads and writes the chunk's own squares (its neighbour
 * lookups go through a getter that returns null outside the chunk), so I hand it to FrameWorkers and let the streamer
 * get on with reading the next chunk from disk. The per-square property pass stays on the streamer: it is the one that
 * creates squares and fills the zone outline cache, so the workers only ever read those.
 *
 * Chunks still reach the game thread in the order the streamer loaded them: each one waits in line behind any chunk
 * before it that is still being worked out.
 */
public final class ChunkRecalcPool {
    private static final boolean ENABLED = LaunchOptimization.PARALLEL_CHUNK_RECALC.enabled();
    private static final int IN_FLIGHT = Math.max(2, Math.min(6, FrameWorkers.workerCount()));

    private static final class Pending {
        final IsoChunk chunk;
        volatile boolean done;
        Pending(IsoChunk chunk, boolean done) { this.chunk = chunk; this.done = done; }
    }

    private static final Semaphore slots = new Semaphore(IN_FLIGHT);
    private static final ArrayDeque<Pending> line = new ArrayDeque<>();
    private static final IdentityHashMap<IsoChunk, Pending> working = new IdentityHashMap<>();
    private static volatile int pending;
    private static boolean warmed, logged;
    private static long offloaded;

    private ChunkRecalcPool() {}

    /** Called in IsoChunk.loadInWorldStreamerThread after the property pass; true means the rest runs on a worker. */
    public static boolean offload(IsoChunk chunk) {
        if (!ENABLED || !ChunkRecalcPoolPatch.streamerReady || GameClient.client || !"World Streamer".equals(Thread.currentThread().getName())) return false;
        if (!warmed) {
            // Lazy singleton the property pass can reach; built here so two workers can't both build it
            AnimalPathfind.getInstance();
            warmed = true;
        }
        try {
            // If the workers stall I'd rather do this one here than hold the streamer
            if (!slots.tryAcquire(2, TimeUnit.SECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        Pending p = new Pending(chunk, false);
        synchronized (line) {
            working.put(chunk, p);
            pending = working.size() + line.size();
        }
        try {
            FrameWorkers.background(1, i -> finish(p));
        } catch (Throwable t) {
            synchronized (line) {
                working.remove(chunk);
                pending = working.size() + line.size();
            }
            slots.release();
            return false;
        }
        offloaded++;
        if (!logged) {
            logged = true;
            PZOLogger.info("[ChunkRecalcPool] Chunk recalcs running on " + IN_FLIGHT + " workers, published in load order");
        }
        return true;
    }

    private static void finish(Pending p) {
        try {
            recalc(p.chunk);
        } catch (Throwable t) {
            ExceptionLogger.logException(t);
        } finally {
            p.done = true;
            slots.release();
            drain();
        }
    }

    // Stock loadInWorldStreamerThread from the roof pass on, with a getter of my own (stock's is one shared static)
    private static void recalc(IsoChunk chunk) {
        int min = chunk.getMinLevel(), max = chunk.getMaxLevel();
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                for (int z = max; z > 0; z--) {
                    IsoGridSquare sq = chunk.getGridSquare(x, y, z);
                    if (sq != null && sq.hasRainBlockingTile()) {
                        z--;
                        for (; z >= min; z--) {
                            sq = chunk.getGridSquare(x, y, z);
                            if (sq != null && !sq.haveRoof) {
                                sq.haveRoof = true;
                                sq.getProperties().unset(IsoFlagType.exterior);
                            }
                        }
                        break;
                    }
                }
            }
        }
        Getter getter = new Getter(chunk);
        for (int z = min; z <= max; z++) {
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    IsoGridSquare sq = chunk.getGridSquare(x, y, z);
                    if (sq != null) sq.RecalcAllWithNeighbours(true, getter);
                }
            }
        }
        for (int z = min; z <= max; z++) {
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    IsoGridSquare sq = chunk.getGridSquare(x, y, z);
                    if (sq != null) sq.propertiesDirty = true;
                }
            }
        }
    }

    private static final class Getter implements IsoGridSquare.GetSquare {
        private final IsoChunk chunk;
        Getter(IsoChunk chunk) { this.chunk = chunk; }

        @Override
        public IsoGridSquare getGridSquare(int x, int y, int z) {
            x -= chunk.wx * 8;
            y -= chunk.wy * 8;
            return x >= 0 && x < 8 && y >= 0 && y < 8 && z >= -32 && z <= 31 ? chunk.getGridSquare(x, y, z) : null;
        }
    }

    /** Stands in for CappedConcurrentQueue.add in WorldStreamer; only the chunk hand-over queue waits in line. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean publish(CappedConcurrentQueue queue, Object item) {
        if (queue != IsoChunk.loadGridSquare || !(item instanceof IsoChunk chunk)) return queue.add(item);
        synchronized (line) {
            Pending p = working.remove(chunk);
            if (p == null) {
                if (line.isEmpty()) return queue.add(item);
                p = new Pending(chunk, true);
            }
            line.addLast(p);
        }
        drain();
        return true;
    }

    private static void drain() {
        synchronized (line) {
            while (!line.isEmpty() && line.peekFirst().done) IsoChunk.loadGridSquare.add(line.pollFirst().chunk);
            pending = working.size() + line.size();
        }
    }

    /** Folded into WorldStreamer.isBusy so loading waits for chunks still being worked out. */
    public static boolean busy(boolean stock) {
        return stock || pending > 0;
    }

    public static long offloaded() {
        return offloaded;
    }
}
