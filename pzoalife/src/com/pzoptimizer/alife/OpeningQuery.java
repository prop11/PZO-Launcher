package com.pzoptimizer.alife;

import se.krka.kahlua.vm.LuaCallFrame;
import zombie.core.Core;
import zombie.core.GameVersion;
import zombie.iso.areas.IsoBuilding;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;

final class OpeningQuery {
    private OpeningQuery() {}

    static int opening(LuaCallFrame frame, int n) {
        if (n != 6 || !(frame.get(0) instanceof IsoCell cell)
                || !(frame.get(1) instanceof Double x) || !(frame.get(2) instanceof Double y)
                || !(frame.get(3) instanceof Double z) || !(frame.get(4) instanceof IsoBuilding building)
                || !(frame.get(5) instanceof Double radius)) return 0;
        try {
            if (!supported(x, y, z, radius)) return 0;
            return frame.push(find(x, y, radius, (sx, sy) -> cell.getGridSquare(sx, sy, z.intValue()),
                (a, b) -> (a.getBuilding() == building) != (b.getBuilding() == building)
                    && (a.getDoorTo(b) != null || a.getWindowTo(b) != null || a.getWindowFrameTo(b) != null)));
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    private static boolean supported(double x, double y, double z, double radius) {
        GameVersion version = Core.getInstance().getGameVersion();
        return version.getMajor() == 42 && (version.getMinor() == 22 || version.getMinor() == 23)
            && Math.abs(x) < 10_000_000 && Math.abs(y) < 10_000_000
            && z == (int) z && radius >= 0 && radius <= 128;
    }

    interface SquareLookup<T> { T get(int x, int y); }
    interface EdgeTest<T> { boolean isOpening(T from, T to); }

    static <T> boolean find(double x, double y, double r, SquareLookup<T> squares, EdgeTest<T> edges) {
        double limit = r * r;
        int maxX = (int) Math.floor(x + r);
        int maxY = (int) Math.floor(y + r);
        for (int sx = (int) Math.floor(x - r); sx <= maxX; sx++) {
            for (int sy = (int) Math.floor(y - r); sy <= maxY; sy++) {
                double eastX = sx + 1.0 - x;
                double eastY = sy + 0.5 - y;
                double southX = sx + 0.5 - x;
                double southY = sy + 1.0 - y;
                boolean east = Math.pow(eastX, 2) + Math.pow(eastY, 2) <= limit;
                boolean south = Math.pow(southX, 2) + Math.pow(southY, 2) <= limit;
                if (!east && !south) continue;
                T from = squares.get(sx, sy);
                if (from == null) continue;
                if (east && test(from, squares.get(sx + 1, sy), edges)) return true;
                if (south && test(from, squares.get(sx, sy + 1), edges)) return true;
            }
        }
        return false;
    }

    private static <T> boolean test(T a, T b, EdgeTest<T> edges) {
        return b != null && edges.isOpening(a, b);
    }
}
