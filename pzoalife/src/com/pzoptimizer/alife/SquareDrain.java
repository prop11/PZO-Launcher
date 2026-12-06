package com.pzoptimizer.alife;

import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;

/**
 * SquareLoad.drain hands every newly loaded square to A-Life's consumers, but after the first square of a chunk most
 * of them want nothing from it: the chunk is already done, or there is no body or building there. This takes those
 * squares off the queue without entering the Lua loop, and stops where A-Life wants to check its time budget.
 */
final class SquareDrain {
    private SquareDrain() {}

    /** skip(SquareLoad, done, minPerFrame, checkEvery): how many squares at the head of the queue needed nothing. */
    static int skip(LuaCallFrame frame, int n) {
        if (n != 4 || !(frame.get(0) instanceof KahluaTable load) || !(frame.get(1) instanceof Double done)
                || !(frame.get(2) instanceof Double minimum) || !(frame.get(3) instanceof Double every)) return 0;
        try {
            return frame.push(Double.valueOf(skip(load, done.intValue(), minimum, every.intValue())));
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    private static int skip(KahluaTable load, int done, double minimum, int every) {
        KahluaTable ring = ALifeGate.table(load, "ring"), consumers = ALifeGate.table(load, "consumers");
        KahluaTable metrics = ALifeGate.table(load, "metrics");
        if (ring == null || consumers == null || metrics == null || every < 1
                || load.rawget("current") != null || load.rawget("bodyList") != null || load.rawget("chunk") != null
                || !(load.rawget("head") instanceof Double first) || !(load.rawget("count") instanceof Double queued)
                || !(load.rawget("capacity") instanceof Double size) || !(load.rawget("round") instanceof Double round)
                || !(load.rawget("consumerCount") instanceof Double rowCount)
                || !(metrics.rawget("stale") instanceof Double staleBefore)) return 0;
        KahluaTable[] rows = new KahluaTable[rowCount.intValue()];
        for (int i = 0; i < rows.length; i++) {
            if (!(consumers.rawget(i + 1) instanceof KahluaTable row)) return 0;
            rows[i] = row;
        }
        boolean bodiesFast = load.rawget("bodiesFast") == Boolean.TRUE;
        ALifeGate.Host host = ALifeGate.host();
        int head = first.intValue(), count = queued.intValue(), capacity = size.intValue();
        int skipped = 0, stale = 0;
        try {
            while (count > 0) {
                Object square = ring.rawget(head);
                if (!host.isSquare(square)) break;
                Object chunk = host.chunk(square);
                if (chunk != null && !idle(host, rows, square, chunk, round, bodiesFast)) break;
                if (chunk == null) stale++;
                ring.rawset(head, null);
                head = head % capacity + 1;
                count--;
                skipped++;
                int total = done + skipped;
                if (total >= minimum && total % every == 0) break;
            }
        } finally {
            if (skipped > 0) {
                load.rawset("head", Double.valueOf(head));
                load.rawset("count", Double.valueOf(count));
                if (stale > 0) metrics.rawset("stale", staleBefore + stale);
            }
        }
        return skipped;
    }

    // SquareLoad.runGated without a single consumer to call
    private static boolean idle(ALifeGate.Host host, KahluaTable[] rows, Object square, Object chunk, double round,
                                boolean bodiesFast) {
        for (KahluaTable row : rows) {
            if (row.rawget("skipChunk") == chunk && row.rawget("skipRound") instanceof Double r && r == round) continue;
            Object need = row.rawget("need");
            if ("body".equals(need)) {
                if (host.hasBodies(square, bodiesFast)) return false;
            } else if (!"building".equals(need) || host.hasBuilding(square)) {
                return false;
            }
        }
        return true;
    }
}
