package com.pzoptimizer;

import java.lang.reflect.Field;
import java.util.Random;
import sun.misc.Unsafe;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.LightingJNI;
import zombie.iso.LightingJNI.JNILighting;
import zombie.iso.LosUtil.TestResults;

public final class LightingMemoCheck {
    private static final IsoGridSquare[][][] grid = new IsoGridSquare[12][12][2];

    public static void main(String[] args) {
        try {
            for (String owner : LightingMemoAgent.TARGETS) {
                Class.forName(owner.replace('/', '.'), false, LightingMemoCheck.class.getClassLoader());
            }
            require(LightingMemoAgent.visionCalls == 3 && LightingMemoAgent.counterWrites == 3,
                "lighting hook count changed");
            require(LightingMemoAgent.playerSites == 2 && LightingMemoAgent.worldSites == 1,
                "a stock visibility site was missed");
            int expectedBatched = LaunchOptimization.PLAYER_SIGHT_BATCH.enabled() ? 2 : 0;
            require(LightingMemoAgent.batchedSites == expectedBatched, "player-sight batch fallback was not preserved");
            require(LightingMemoPatch.countersArmed && LightingMemoPatch.resetsArmed, "sight invalidation is not armed");
            var unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
            IsoWorld.instance.currentCell = (IsoCell) unsafe.allocateInstance(IsoCell.class);
            var chunk = (IsoChunk) unsafe.allocateInstance(IsoChunk.class);
            checkEdges(chunk);
            checkSight();
            System.out.println("PASS: stock lighting parity across chunk edits, counter changes and square resets");
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    public static IsoGridSquare square(int x, int y, int z) {
        int sx = x + 2, sy = y + 2;
        return sx >= 0 && sx < 12 && sy >= 0 && sy < 12 && z >= 0 && z < 2 ? grid[sx][sy][z] : null;
    }

    private static void checkEdges(IsoChunk chunk) {
        var random = new Random(4223);
        for (int x = -2; x < 10; x++) for (int y = -2; y < 10; y++) for (int z = 0; z < 2; z++) {
            grid[x + 2][y + 2][z] = new IsoGridSquare(null, null, x, y, z);
        }
        var edited = square(2, 2, 0);
        LightMemo.begin(chunk);
        require(LightMemo.vision(edited, 1, 0, 0, true, false) == TestResults.Clear, "fixture edge should start clear");
        edited.visionMatrix = -1;
        LightMemo.begin(chunk);
        require(LightMemo.vision(edited, 1, 0, 0, true, false) == TestResults.Blocked, "chunk edit did not invalidate");
        var replacement = new IsoGridSquare(null, null, 2, 2, 0);
        grid[4][4][0] = replacement;
        require(LightMemo.vision(replacement, 1, 0, 0, true, false) == TestResults.Clear,
            "a square replacement reused the old edge");

        for (int pass = 0; pass < 20; pass++) {
            for (var column : grid) for (var stack : column) for (var tile : stack) {
                tile.visionMatrix = random.nextBoolean() ? random.nextInt() : 0;
            }
            LightMemo.begin(chunk);
            for (int z = 0; z < 2; z++) for (int x = -1; x < 9; x++) for (int y = -1; y < 9; y++) {
                var tile = square(x, y, z);
                for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
                    checkEdge(tile, dx, dy, 0, true, false);
                }
                checkEdge(tile, 0, 0, -1, true, false);
                checkEdge(tile, 0, 0, 1, true, false);
                checkEdge(tile, 1, 1, 0, false, true);
            }
            checkEdge(square(-2, -2, 0), 0, 1, 0, true, false);
        }
    }

    private static void checkEdge(IsoGridSquare tile, int dx, int dy, int dz, boolean diagonal, boolean ignore) {
        var stock = tile.testVisionAdjacent(dx, dy, dz, diagonal, ignore);
        require(stock == LightMemo.vision(tile, dx, dy, dz, diagonal, ignore), "vision answer differed from stock");
    }

    private static void checkSight() throws Exception {
        var counters = (int[]) field(LightingJNI.class, "updateCounter").get(null);
        var vis = field(JNILighting.class, "vis");
        var tick = field(JNILighting.class, "updateTick");
        var tile = square(4, 3, 0);
        var light = new JNILighting(0, tile);
        tile.lighting[0] = light;
        SightMemo.storeCounter(counters, 0, 17);
        tick.setInt(light, 17);
        vis.setByte(light, (byte)4);
        long hits = SightMemo.hits;
        for (int i = 0; i < 4; i++) checkVisibility(tile);
        require(SightMemo.hits > hits, "no visibility answer was served from the memo");
        hits = SightMemo.hits;
        SightMemo.storeCounter(counters, 0, 17);
        light.bSeen(true);
        checkVisibility(tile);
        require(SightMemo.hits == hits + 2, "an unchanged counter invalidated visibility");

        SightMemo.storeCounter(counters, 0, 18);
        tick.setInt(light, 18);
        vis.setByte(light, (byte)2);
        hits = SightMemo.hits;
        checkVisibility(tile);
        require(SightMemo.hits == hits, "a changed counter did not invalidate visibility");
        SightMemo.storeCounter(counters, 0, 17);
        tick.setInt(light, 17);
        vis.setByte(light, (byte)6);
        checkVisibility(tile);

        LightingJNI.stop();
        require(LightingJNI.getUpdateCounter(0) == -1, "patched stock stop did not store the counter");
        checkVisibility(tile);
        light.reset();
        checkVisibility(tile);
        require(!tile.isCouldSee(0) && !tile.isCanSee(0), "stock reset did not clear visibility");

        var other = square(4, 4, 0);
        other.lighting[0].bCanSee(true);
        checkVisibility(other);
        checkVisibility(tile);
    }

    private static void checkVisibility(IsoGridSquare tile) {
        SightMemo.begin(0);
        require(SightMemo.could(tile, 0, 0) == tile.isCouldSee(0), "could-see answer differed from stock");
        require(SightMemo.can(tile, 0, 1) == tile.isCanSee(0), "can-see answer differed from stock");
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
