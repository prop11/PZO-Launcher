package com.pzoptimizer.alife;

import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;

/** The walks over A-Life's remembered noises that run for every sound in the world (ALifeInvestigation). */
final class NoiseMarks {
    private KahluaTable[] rows = new KahluaTable[64];

    /**
     * Investigation.note's clean-up loop: sweep(marks, now, kind, x, y, z, region) drops expired marks and older
     * noises on the same spot. Returns how many are left in the region and the newest one it replaced, or nothing
     * (and no change) when a value isn't what A-Life normally stores.
     */
    int sweep(LuaCallFrame frame, int n) {
        if (n != 7 || !(frame.get(0) instanceof KahluaTable marks) || !(frame.get(1) instanceof Double now)
                || !(frame.get(2) instanceof String kind) || !(frame.get(3) instanceof Double x)
                || !(frame.get(4) instanceof Double y) || !(frame.get(5) instanceof Double z)) return 0;
        Object region = frame.get(6);
        int size = read(marks);
        if (size < 0) return 0;
        try {
            boolean merges = !kind.equals("contact") && !kind.equals("shout");
            int count = 0, kept = size;
            Object inherited = null;
            // Filled from the end, so what stays ends up in rows[kept..size)
            for (int i = size - 1; i >= 0; i--) {
                KahluaTable old = rows[i];
                if (now >= (Double) old.rawget("untilMs")) continue;
                if (merges && !"contact".equals(old.rawget("kind")) && !"shout".equals(old.rawget("kind")) && at(old, x, y, z)) {
                    if (inherited == null) inherited = old;
                    continue;
                }
                if (same(old.rawget("region"), region)) count++;
                rows[--kept] = old;
            }
            int left = size - kept;
            if (left < size) {
                for (int i = 0; i < left; i++) {
                    if (marks.rawget(i + 1) != rows[kept + i]) marks.rawset(i + 1, rows[kept + i]);
                }
                for (int i = size; i > left; i--) marks.rawset(i, null);
            }
            return frame.push(Double.valueOf(count), inherited);
        } finally {
            java.util.Arrays.fill(rows, 0, size, null);
        }
    }

    /** Investigation.onWorldSound: did an NPC group make a noise on this spot in the last half second? */
    int echo(LuaCallFrame frame, int n) {
        if (n != 5 || !(frame.get(0) instanceof KahluaTable marks) || !(frame.get(1) instanceof Double now)
                || !(frame.get(2) instanceof Double x) || !(frame.get(3) instanceof Double y)
                || !(frame.get(4) instanceof Double z)) return 0;
        for (int i = 1; ; i++) {
            Object value = marks.rawget(i);
            if (value == null) return frame.push(Boolean.FALSE);
            if (!(value instanceof KahluaTable mark)) return 0;
            if (!at(mark, x, y, z) || mark.rawget("group") == null || !"noise".equals(mark.rawget("kind"))) continue;
            if (!(mark.rawget("atMs") instanceof Double atMs)) return 0;
            if (now >= atMs && now - atMs < 500) return frame.push(Boolean.TRUE);
        }
    }

    private int read(KahluaTable marks) {
        int size = marks.len();
        if (size > rows.length) rows = new KahluaTable[size + 64];
        for (int i = 0; i < size; i++) {
            if (!(marks.rawget(i + 1) instanceof KahluaTable row) || !(row.rawget("untilMs") instanceof Double)) {
                java.util.Arrays.fill(rows, 0, i, null);
                return -1;
            }
            rows[i] = row;
        }
        return size;
    }

    private static boolean at(KahluaTable mark, double x, double y, double z) {
        return mark.rawget("x") instanceof Double mx && mx == x && mark.rawget("y") instanceof Double my && my == y
            && mark.rawget("z") instanceof Double mz && mz == z;
    }

    // Lua equality: 0 and -0 are the same number
    private static boolean same(Object a, Object b) {
        if (a instanceof Double p && b instanceof Double q) return p.doubleValue() == q.doubleValue();
        return a == b || a != null && a.equals(b);
    }
}
