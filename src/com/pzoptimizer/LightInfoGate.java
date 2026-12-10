package com.pzoptimizer;

import zombie.iso.IsoCamera;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.LightingJNI;

/**
 * JVM_LightInfoChunkGate. Before a chunk level is drawn into its texture, the renderer refreshes the light of all 64
 * squares, and each refresh asks the lighting engine (a native call) whether that square changed. The engine can also
 * answer for the whole chunk level in one call, which stock already uses to decide whether to refresh a level's
 * lighting. Now that one question comes first: if nothing in the level changed, the squares keep the light they have.
 * A square that never had its light filled in is always refreshed, or it would be left out of the texture.
 */
public final class LightInfoGate {
    private static final boolean ACTIVE = LaunchOptimization.LIGHT_INFO_CHUNK_GATE.enabled();

    private static IsoChunk lastChunk;
    private static int lastLevel, lastPlayer;
    private static long lastTick = Long.MIN_VALUE;
    private static boolean lastDirty;
    public static long gatedSquares;

    private LightInfoGate() {}

    /** Replaces square.cacheLightInfo() in FBORenderCell.prepareChunkForUpdating. */
    public static void cache(IsoGridSquare square) {
        int p = IsoCamera.frameState.playerIndex;
        IsoChunk chunk = square.getChunk();
        long tick = FrameStamp.tick();
        if (!ACTIVE || chunk == null || tick < 0 || p < 0 || square.getLightInfo(p) == null || !FrameStamp.onGameThread()) {
            square.cacheLightInfo();
            return;
        }
        int level = square.getZ();
        if (chunk != lastChunk || level != lastLevel || p != lastPlayer || tick != lastTick) {
            lastChunk = chunk;
            lastLevel = level;
            lastPlayer = p;
            lastTick = tick;
            lastDirty = LightingJNI.getChunkDirty(p, chunk.wx, chunk.wy, level + 32);
        }
        if (lastDirty) square.cacheLightInfo();
        else gatedSquares++;
    }
}
