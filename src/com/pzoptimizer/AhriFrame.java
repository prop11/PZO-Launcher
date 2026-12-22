package com.pzoptimizer;

import java.util.Collection;
import zombie.GameTime;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.vehicles.BaseVehicle;

/**
 * What moved in one frame: each player's camera and every character and vehicle near the screen. Taken on the game
 * thread right after the world is queued, read on the render thread with the finished image.
 *
 * The game's view has no perspective, so between two frames everything that stands still moves by the same shift and
 * zoom, whatever its depth. A pixel p of a player's view shows the iso position cameraX + p.x * zoom,
 * cameraY + p.y * zoom (y down from the top of the view).
 */
final class AhriFrame {
    static final int PLAYERS = 4;
    // Past the view by about one vehicle, so something driving in has a match in the frame before
    private static final float MARGIN = 512f;
    static final int CHARACTER = 0, VEHICLE = 1;

    long number, builtNs;
    boolean paused;
    int players;
    final int[] left = new int[PLAYERS], top = new int[PLAYERS], width = new int[PLAYERS], height = new int[PLAYERS];
    final float[] cameraX = new float[PLAYERS], cameraY = new float[PLAYERS], zoom = new float[PLAYERS];

    int movers;
    private final java.util.HashMap<Integer, Integer> places = new java.util.HashMap<>();
    int[] moverId = new int[256], moverKind = new int[256];
    float[] moverX = new float[256], moverY = new float[256];

    void capture(long frameNumber) {
        number = frameNumber;
        builtNs = System.nanoTime();
        paused = GameTime.isGamePaused();
        players = 0;
        movers = 0;
        Core core = Core.getInstance();
        for (int i = 0; i < PLAYERS && i < IsoPlayer.numPlayers; i++) {
            if (IsoPlayer.players[i] == null) continue;
            var camera = IsoCamera.cameras[i];
            int n = players++;
            left[n] = IsoCamera.getScreenLeft(i);
            top[n] = IsoCamera.getScreenTop(i);
            width[n] = IsoCamera.getScreenWidth(i);
            height[n] = IsoCamera.getScreenHeight(i);
            zoom[n] = core.getZoom(i);
            cameraX[n] = camera.getOffX();
            cameraY[n] = camera.getOffY();
        }
        IsoWorld world = IsoWorld.instance;
        IsoCell cell = world == null ? null : world.currentCell;
        if (cell == null || players == 0) return;
        addAll(cell.getObjectList(), CHARACTER, AhriFrameOverlap.currentProjection());
        addAll(cell.getVehicles(), VEHICLE, null);
    }

    private void addAll(Collection<? extends IsoMovingObject> objects, int kind, AhriFrameOverlap.PrepResult prepared) {
        int index = 0;
        for (IsoMovingObject object : objects) {
            if (object == null) continue;
            int slot = index++;
            if (kind == CHARACTER ? !(object instanceof IsoGameCharacter) : !(object instanceof BaseVehicle)) continue;
            float ox = object.getX(), oy = object.getY(), oz = object.getZ();
            float x, y;
            if (AhriFrameOverlap.matchesProjection(prepared, slot, object, ox, oy, oz)) {
                x = prepared.worldX[slot];
                y = prepared.worldY[slot];
                AhriFrameOverlap.consumedProjections++;
            } else {
                x = IsoUtils.XToScreen(ox, oy, oz, 0);
                y = IsoUtils.YToScreen(ox, oy, oz, 0);
            }
            if (seen(x, y)) add(object.getID(), kind, x, y);
        }
    }

    private boolean seen(float x, float y) {
        for (int i = 0; i < players; i++) {
            float sx = x - cameraX[i], sy = y - cameraY[i];
            if (sx > -MARGIN && sy > -MARGIN && sx < width[i] * zoom[i] + MARGIN && sy < height[i] * zoom[i] + MARGIN) return true;
        }
        return false;
    }

    void add(int id, int kind, float x, float y) {
        if (movers == moverId.length) {
            int size = movers * 2;
            moverId = java.util.Arrays.copyOf(moverId, size);
            moverKind = java.util.Arrays.copyOf(moverKind, size);
            moverX = java.util.Arrays.copyOf(moverX, size);
            moverY = java.util.Arrays.copyOf(moverY, size);
        }
        moverId[movers] = id;
        moverKind[movers] = kind;
        moverX[movers] = x;
        moverY[movers++] = y;
    }

    /**
     * Fills this with the moment t frames after now. next holds where everything really goes, or is null while the game
     * is still working that out: then all of it keeps moving as it did since last. Movers keep their place in now's list.
     */
    void after(AhriFrame last, AhriFrame now, AhriFrame next, float t) {
        copyFrom(now);
        for (int i = 0; i < players; i++) {
            zoom[i] = next != null ? mix(now.zoom[i], next.zoom[i], t) : mix(now.zoom[i], now.zoom[i] * 2 - last.zoom[i], t);
            cameraX[i] = next != null ? mix(now.cameraX[i], next.cameraX[i], t) : mix(now.cameraX[i], now.cameraX[i] * 2 - last.cameraX[i], t);
            cameraY[i] = next != null ? mix(now.cameraY[i], next.cameraY[i], t) : mix(now.cameraY[i], now.cameraY[i] * 2 - last.cameraY[i], t);
        }
        AhriFrame other = next != null ? next : last;
        places.clear();
        for (int i = 0; i < other.movers; i++) places.put(other.moverId[i] * 2 + other.moverKind[i], i);
        for (int i = 0; i < movers; i++) {
            Integer at = places.get(moverId[i] * 2 + moverKind[i]);
            if (at == null) continue;
            float dx = other.moverX[at] - moverX[i], dy = other.moverY[at] - moverY[i];
            // A teleport is not a motion
            if (Math.abs(dx) > 512f || Math.abs(dy) > 512f) continue;
            float way = next != null ? t : -t;
            moverX[i] += dx * way;
            moverY[i] += dy * way;
        }
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    void copyFrom(AhriFrame from) {
        number = from.number;
        builtNs = from.builtNs;
        paused = from.paused;
        players = from.players;
        for (int i = 0; i < players; i++) {
            left[i] = from.left[i];
            top[i] = from.top[i];
            width[i] = from.width[i];
            height[i] = from.height[i];
            zoom[i] = from.zoom[i];
            cameraX[i] = from.cameraX[i];
            cameraY[i] = from.cameraY[i];
        }
        movers = 0;
        for (int i = 0; i < from.movers; i++) add(from.moverId[i], from.moverKind[i], from.moverX[i], from.moverY[i]);
    }

    /** True when both frames show the same views, so one can be moved onto the other. */
    boolean sameViews(AhriFrame other) {
        if (players == 0 || players != other.players) return false;
        for (int i = 0; i < players; i++) {
            if (left[i] != other.left[i] || top[i] != other.top[i] || width[i] != other.width[i] || height[i] != other.height[i]
                    || !(zoom[i] > 0f) || !(other.zoom[i] > 0f)) return false;
        }
        return true;
    }

    /** False after a jump (teleport, another floor, a big zoom step): nothing in between ever existed. */
    boolean follows(AhriFrame last) {
        for (int i = 0; i < players; i++) {
            float ratio = zoom[i] / last.zoom[i];
            if (ratio > 1.25f || ratio < 0.8f || Math.abs(cameraX[i] - last.cameraX[i]) > width[i] * zoom[i] / 3f
                    || Math.abs(cameraY[i] - last.cameraY[i]) > height[i] * zoom[i] / 3f) return false;
        }
        return true;
    }

    /**
     * Where a still pixel of this frame was in another one: there = here * out[0] + (out[1], out[2]), in pixels from the
     * top left of the player's view.
     */
    void still(AhriFrame other, int player, float[] out) {
        out[0] = zoom[player] / other.zoom[player];
        out[1] = (cameraX[player] - other.cameraX[player]) / other.zoom[player];
        out[2] = (cameraY[player] - other.cameraY[player]) / other.zoom[player];
    }
}
