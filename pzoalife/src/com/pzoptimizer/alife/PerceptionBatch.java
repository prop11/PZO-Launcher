package com.pzoptimizer.alife;

import gnu.trove.map.hash.TLongIntHashMap;
import java.util.Arrays;
import se.krka.kahlua.vm.KahluaArray;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;

final class PerceptionBatch {
    private static final int CELL_SIZE = 16;
    private static final double LIMIT = 10_000_000;
    private Packed packed;

    int shortlist(LuaCallFrame frame, int n) {
        if (n != 7 || !(frame.get(0) instanceof KahluaTable snapshot)
                || !(frame.get(2) instanceof Double ox) || !(frame.get(3) instanceof Double oy)
                || !(frame.get(4) instanceof Double oz) || !(frame.get(5) instanceof Double range)
                || !(frame.get(6) instanceof Double cap)) return 0;
        if (!(Math.abs(ox) + range < LIMIT && Math.abs(oy) + range < LIMIT
                && range >= 0 && Double.isFinite(oz) && cap >= 8 && cap <= 128 && cap == cap.intValue())) return 0;
        try {
            Packed data = read(snapshot);
            if (data == null) return 0;
            int count = data.select(frame.get(1), ox, oy, oz, range, cap.intValue());
            KahluaArray result = new KahluaArray();
            for (int i = 0; i < count; i++) {
                result.rawset(2 * i + 1, data.bodies[data.selected[i]]);
                result.rawset(2 * i + 2, Double.valueOf(data.distances[i]));
            }
            return frame.push(result);
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    private Packed read(KahluaTable snapshot) {
        Object revision = snapshot.rawget("pzoAmodRevision");
        if (revision == null || !(snapshot.rawget("bodies") instanceof KahluaTable rows)) return null;
        if (packed != null && packed.revision == revision && packed.rows == rows) return packed;
        int size = rows.len();
        Packed data = packed != null && size <= packed.bodies.length ? packed
            : new Packed(null, Math.max(64, size + size / 4));
        packed = null;
        data.reset(revision, rows, size);
        for (int i = 0; i < size; i++) {
            if (!(rows.rawget(i + 1) instanceof KahluaTable row)) return null;
            Object body = row.rawget("body");
            if (body == null || body instanceof Number || body instanceof String || body instanceof Boolean
                    || !(row.rawget("x") instanceof Double x) || !(Math.abs(x) < LIMIT)
                    || !(row.rawget("y") instanceof Double y) || !(Math.abs(y) < LIMIT)
                    || !(row.rawget("z") instanceof Double z) || !Double.isFinite(z)) return null;
            data.put(i, body, x, y, z);
        }
        packed = data;
        return data;
    }

    static final class Packed {
        Object revision;
        KahluaTable rows;
        int size;
        boolean indexed;
        final Object[] bodies;
        final double[] x, y, z;
        final int[] next, order;
        final int[] selected = new int[129];
        final double[] distances = new double[129];
        final TLongIntHashMap heads = new TLongIntHashMap(64, 0.5f, 0, -1);

        Packed(Object revision, int size) {
            this.revision = revision;
            this.size = size;
            bodies = new Object[size];
            x = new double[size];
            y = new double[size];
            z = new double[size];
            next = new int[size];
            order = new int[size];
        }

        void reset(Object revision, KahluaTable rows, int size) {
            if (size < this.size) Arrays.fill(bodies, size, this.size, null);
            this.revision = revision;
            this.rows = rows;
            this.size = size;
            indexed = false;
        }

        void put(int slot, Object body, double x, double y, double z) {
            bodies[slot] = body;
            this.x[slot] = x;
            this.y[slot] = y;
            this.z[slot] = z;
        }

        int select(Object shell, double ox, double oy, double oz, double range, int cap) {
            int nearby = nearby(ox, oy, range);
            int steps = nearby < 0 ? size : nearby;
            int count = 0;
            double worst = range * range;
            for (int step = 0; step < steps; step++) {
                int i = nearby < 0 ? step : order[step];
                if (bodies[i] == shell) continue;
                double dx = x[i] - ox, dy = y[i] - oy, dz = z[i] - oz;
                double distance = dx * dx + dy * dy + dz * dz;
                if (distance > worst) continue;
                selected[count] = i;
                distances[count] = distance;
                if (count < cap) {
                    count++;
                    continue;
                }

                // Lua evicts the first farthest slot, then moves the new row into that slot.
                int farthest = 0;
                for (int j = 1; j <= count; j++) {
                    if (distances[j] > distances[farthest]) farthest = j;
                }
                worst = distances[farthest];
                selected[farthest] = i;
                distances[farthest] = distance;
            }
            return count;
        }

        private int nearby(double ox, double oy, double range) {
            // Include boundary cells even if floating-point addition rounds toward the centre.
            double reach = range + 1;
            int x1 = cell(ox - reach), x2 = cell(ox + reach);
            int y1 = cell(oy - reach), y2 = cell(oy + reach);
            if ((long) (x2 - x1 + 1) * (y2 - y1 + 1) > size) return -1;
            if (!indexed) {
                heads.clear();
                for (int i = 0; i < size; i++) next[i] = heads.put(key(cell(x[i]), cell(y[i])), i);
                indexed = true;
            }
            int count = 0;
            for (int cx = x1; cx <= x2; cx++) {
                for (int cy = y1; cy <= y2; cy++) {
                    for (int i = heads.get(key(cx, cy)); i >= 0; i = next[i]) {
                        if (count >= size / 2) return -1;
                        order[count++] = i;
                    }
                }
            }
            Arrays.sort(order, 0, count);
            return count;
        }

        private static int cell(double position) {
            return (int) Math.floor(position / CELL_SIZE);
        }

        private static long key(int x, int y) {
            return (long) x << 32 | Integer.toUnsignedLong(y);
        }
    }
}
