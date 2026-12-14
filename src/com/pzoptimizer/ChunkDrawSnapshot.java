package com.pzoptimizer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.WeakHashMap;
import zombie.characters.IsoPlayer;
import zombie.debug.DebugOptions;
import zombie.iso.IsoCamera;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.network.GameClient;
import zombie.network.GameServer;

public final class ChunkDrawSnapshot {
    record Input(int wx, int wy, int minLevel, int topLevel, int treeHeight, int width, int height, boolean highRes,
                 boolean combined, float offX, float offY, float zoom, float fixX, float fixY) {
        Bounds build() {
            float worldX = wx * 8;
            float worldY = wy * 8;
            float x = (0f + worldX * 64f) - worldY * 64f;
            float y = (0f + worldY * 32f) + worldX * 32f + (0f - minLevel) * 192f;
            float w = width, h = height;
            if (highRes) {
                w /= 2f;
                h /= 2f;
            }
            y -= 192 * (topLevel - minLevel + 1);
            y -= treeHeight;
            x -= offX;
            y -= offY;
            if (!combined) {
                x /= zoom;
                y /= zoom;
                w /= zoom;
                h /= zoom;
            }
            x -= w / 2f;
            if (!combined) {
                x += fixX;
                y += fixY;
            }
            return new Bounds(x, y, w, h);
        }
    }

    public record Bounds(float x, float y, float width, float height) {}

    private record Sample(Input input, Bounds stock) {}
    private record Camera(int player, boolean combined, float offX, float offY, float zoom, float fixX, float fixY) {
        static Camera capture() {
            var state = IsoCamera.frameState;
            var camera = IsoCamera.cameras[state.playerIndex];
            return new Camera(state.playerIndex, DebugOptions.instance.fboRenderChunk.combinedFbo.getValue(),
                IsoCamera.getOffX(), IsoCamera.getOffY(), state.zoom, camera.fixJigglyModelsX, camera.fixJigglyModelsY);
        }

        boolean current() {
            var state = IsoCamera.frameState;
            if (player != state.playerIndex || zoom != state.zoom) return false;
            var camera = IsoCamera.cameras[player];
            return combined == DebugOptions.instance.fboRenderChunk.combinedFbo.getValue()
                && offX == IsoCamera.getOffX() && offY == IsoCamera.getOffY()
                && fixX == camera.fixJigglyModelsX && fixY == camera.fixJigglyModelsY;
        }
    }

    private static final WeakHashMap<FBORenderChunk, Input> previous = new WeakHashMap<>();
    private static final IdentityHashMap<FBORenderChunk, Input> frame = new IdentityHashMap<>();
    private static Camera frameCamera;
    private static ArrayList<Sample> capture;
    private static FrameWorkers.Job check;
    private static int frames;
    private static int matched;
    private static volatile boolean mismatch;

    private ChunkDrawSnapshot() {}

    public static void begin(FBORenderChunkManager manager) {
        frame.clear();
        frameCamera = null;
        capture = null;
        if (mismatch || GameClient.client || GameServer.server || IsoPlayer.numPlayers != 1 || ViewpointStanddownGovernor.ownViewNow()) return;
        if (ChunkDrawSnapshotPatch.CHECK && ++frames % 120 == 0 && (check == null || check.isDone())) capture = new ArrayList<>();
        if (capture == null
                || !DebugOptions.instance.fboRenderChunk.renderChunkTextures.getValue() || manager.toRenderThisFrame.isEmpty()) return;
        try {
            var camera = Camera.capture();
            for (var chunk : manager.toRenderThisFrame) {
                if (chunk.getRenderLevels().getPlayerIndex() == camera.player) frame.put(chunk, prepareInput(chunk, camera));
            }
            frameCamera = camera;
        } catch (RuntimeException | LinkageError unavailable) {
            frame.clear();
            capture = null;
            mismatch = true;
            PZOLogger.warn("[World draw snapshot] Chunk inputs unavailable: " + unavailable);
        }
    }

    public static void draw(FBORenderChunk chunk) {
        var samples = capture;
        var input = frame.get(chunk);
        if (input == null || samples == null || !frameCamera.current()) {
            chunk.renderInWorldMainThread();
            return;
        }
        if (input.wx != chunk.chunk.wx || input.wy != chunk.chunk.wy || input.minLevel != chunk.getMinLevel()
                || input.topLevel != chunk.getTopLevel() || input.width != chunk.w || input.height != chunk.h
                || input.highRes != chunk.highRes) {
            chunk.renderInWorldMainThread();
            return;
        }
        chunk.renderInWorldMainThread();
        var bounds = new Bounds(chunk.renderX, chunk.renderY, chunk.renderW, chunk.renderH);
        samples.add(new Sample(input, bounds));
    }

    private static Input prepareInput(FBORenderChunk chunk, Camera camera) {
        int minLevel = chunk.getMinLevel(), topLevel = chunk.getTopLevel();
        int wx = chunk.chunk.wx, wy = chunk.chunk.wy;
        int treeHeight = FBORenderLevels.extraHeightForJumboTrees(minLevel, topLevel);
        Input input = previous.get(chunk);
        if (input == null || input.wx != wx || input.wy != wy || input.minLevel != minLevel || input.topLevel != topLevel
                || input.treeHeight != treeHeight || input.width != chunk.w || input.height != chunk.h
                || input.highRes != chunk.highRes || input.combined != camera.combined || input.offX != camera.offX
                || input.offY != camera.offY || input.zoom != camera.zoom || input.fixX != camera.fixX || input.fixY != camera.fixY) {
            input = new Input(wx, wy, minLevel, topLevel, treeHeight, chunk.w, chunk.h, chunk.highRes,
                camera.combined, camera.offX, camera.offY, camera.zoom, camera.fixX, camera.fixY);
            previous.put(chunk, input);
        }
        return input;
    }

    static void disable(Input input, Bounds actual) {
        if (mismatch) return;
        mismatch = true;
        PZOLogger.warn("[World draw snapshot] Chunk projection differs, keeping stock chunk bounds: " + input + " actual=" + actual);
    }

    public static void finish() {
        frame.clear();
        frameCamera = null;
        var samples = capture;
        capture = null;
        if (samples == null || samples.isEmpty()) return;
        // The worker sees only scalar render inputs and expected bounds. The game still owns the chunk's picking bounds.
        check = FrameWorkers.submit(1, unused -> {
            for (Sample sample : samples) {
                Bounds actual = sample.input.build();
                if (!actual.equals(sample.stock)) {
                    mismatch = true;
                    PZOLogger.warn("[World draw snapshot] Chunk bounds differ: " + sample.input
                        + " stock=" + sample.stock + " snapshot=" + actual);
                    return;
                }
            }
            if (++matched == 1) PZOLogger.info("[World draw snapshot] Matched " + samples.size() + " chunk bounds");
        });
    }
}
