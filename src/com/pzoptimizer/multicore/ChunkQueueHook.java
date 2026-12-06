package com.pzoptimizer.multicore;

import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.StreamerWake;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentLinkedQueue;
import zombie.iso.IsoChunk;
import zombie.iso.WorldStreamer;

/**
 * Swaps WorldStreamer's job queue for one that wakes the streamer thread as soon as a chunk is requested, instead of
 * leaving it in its 140 ms sleep. The chunks themselves still load on that one thread: it's mostly idle, and the game
 * parses chunks under a single lock anyway.
 */
final class ChunkQueueHook {
    private ChunkQueueHook() {}

    public static final class WakingQueue extends ConcurrentLinkedQueue<IsoChunk> {
        @Override
        public boolean offer(IsoChunk chunk) {
            if (chunk == null) return false;
            boolean added = super.offer(chunk);
            if (added) StreamerWake.signal();
            return added;
        }

        @Override
        public boolean add(IsoChunk chunk) {
            return offer(chunk);
        }
    }

    // The field is final, so this needs Unsafe
    @SuppressWarnings({"unchecked", "removal"})
    static void install() {
        try {
            Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            access.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) access.get(null);
            WorldStreamer streamer = WorldStreamer.instance;
            long offset = unsafe.objectFieldOffset(WorldStreamer.class.getDeclaredField("jobQueue"));
            var old = (ConcurrentLinkedQueue<IsoChunk>) unsafe.getObject(streamer, offset);
            WakingQueue queue = new WakingQueue();
            if (old != null) {
                for (IsoChunk c; (c = old.poll()) != null; ) queue.add(c);
            }
            unsafe.putObject(streamer, offset, queue);
            if (streamer.worldStreamer != null) StreamerWake.register(streamer.worldStreamer);
            PZOLogger.success("[ChunkQueueHook] Chunk requests wake the world streamer at once");
        } catch (Throwable t) {
            PZOLogger.warn("[ChunkQueueHook] Chunk requests wait for the streamer's own timer: " + t);
        }
    }
}
