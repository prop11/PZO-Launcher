package com.pzoptimizer;

import java.util.Arrays;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.LosUtil.TestResults;
import zombie.network.GameServer;

public final class LightMemo {
    private static final int SIDE = 10;
    private static final int DIRECTIONS = 9;
    private static final ThreadLocal<ChunkMemo> MEMO = ThreadLocal.withInitial(ChunkMemo::new);

    private LightMemo() {}

    public static void begin(IsoChunk chunk) {
        var memo = MEMO.get();
        memo.x = chunk.wx * 8 - 1;
        memo.y = chunk.wy * 8 - 1;
        Arrays.fill(memo.squares, null);
    }

    public static TestResults vision(IsoGridSquare square, int dx, int dy, int dz, boolean diagonal, boolean ignoreDoors) {
        if (dz != 0 || !diagonal || ignoreDoors || dx < -1 || dx > 1 || dy < -1 || dy > 1) {
            return square.testVisionAdjacent(dx, dy, dz, diagonal, ignoreDoors);
        }
        var memo = MEMO.get();
        if (dx == 0 || dy == 0) return memo.edge(square, dx, dy);
        var result = memo.diagonal(square, dx, dy);
        if (!GameServer.server && passable(result)) {
            var other = square.getCell().getGridSquare(square.x + dx, square.y + dy, square.z);
            if (other != null) result = memo.diagonal(other, -dx, -dy);
        }
        return result;
    }

    private static boolean passable(TestResults result) {
        return result == TestResults.Clear || result == TestResults.ClearThroughWindow
            || result == TestResults.ClearThroughOpenDoor || result == TestResults.ClearThroughClosedDoor;
    }

    private static final class ChunkMemo {
        final IsoGridSquare[] squares = new IsoGridSquare[SIDE * SIDE];
        final TestResults[] edges = new TestResults[SIDE * SIDE * DIRECTIONS];
        int x, y;

        TestResults diagonal(IsoGridSquare square, int dx, int dy) {
            var first = edge(square, dx, 0);
            if (first == TestResults.Blocked) return first;
            var second = edge(square, 0, dy);
            if (second == TestResults.Blocked) return second;
            if (first == TestResults.ClearThroughWindow || second == TestResults.ClearThroughWindow) {
                return TestResults.ClearThroughWindow;
            }
            return edge(square, dx, dy);
        }

        TestResults edge(IsoGridSquare square, int dx, int dy) {
            int sx = square.x - x, sy = square.y - y;
            if (sx < 0 || sx >= SIDE || sy < 0 || sy >= SIDE) return square.testVisionAdjacent(dx, dy, 0, false, false);
            int position = sx + sy * SIDE;
            int start = position * DIRECTIONS;
            // I also check square identity because the same x/y slot is used on each level.
            if (squares[position] != square) {
                squares[position] = square;
                Arrays.fill(edges, start, start + DIRECTIONS, null);
            }
            int index = start + dx + 1 + (dy + 1) * 3;
            var result = edges[index];
            if (result == null) edges[index] = result = square.testVisionAdjacent(dx, dy, 0, false, false);
            return result;
        }
    }
}
