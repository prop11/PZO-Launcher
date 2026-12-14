package com.pzoptimizer.alife;

import java.util.ArrayList;
import se.krka.kahlua.vm.KahluaArray;
import se.krka.kahlua.vm.LuaCallFrame;
import zombie.characters.IsoZombie;

final class NearbyZombies {
    private NearbyZombies() {}

    static int query(LuaCallFrame frame, int n) {
        if (n != 6 || !(frame.get(0) instanceof ArrayList<?> zombies) || !(frame.get(1) instanceof Double x)
                || !(frame.get(2) instanceof Double y) || !(frame.get(3) instanceof Double z)
                || !(frame.get(4) instanceof Double radiusSquared) || !(frame.get(5) instanceof Double height)
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Double.isFinite(radiusSquared) || radiusSquared < 0 || !(height > 0)) return 0;

        KahluaArray result = new KahluaArray();
        int size = zombies.size(), count = 0;
        try {
            for (int i = 0; i < size; i++) {
                Object candidate = zombies.get(i);
                if (candidate == null) continue;
                if (!(candidate instanceof IsoZombie zombie)) return 0;
                if (!(Math.abs((double) zombie.getZ() - z) < height)) continue;
                double dx = (double) zombie.getX() - x, dy = (double) zombie.getY() - y;
                if (dx * dx + dy * dy <= radiusSquared) result.rawset(++count, zombie);
            }
        } catch (IndexOutOfBoundsException ignored) {
            return 0;
        }
        return frame.push(result);
    }
}
