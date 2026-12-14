package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicLong;
import zombie.iso.IsoGridSquare;
import zombie.iso.LightingJNI;
import zombie.iso.LightingJNI.JNILighting;

public final class SightMemo {
    private static final int PLAYERS = 4;
    private static final int SITES = 8;
    private static final int SLOTS = 2048;
    private static final int COULD = 4;
    private static final int CAN = 2;
    private static final int PROVE = Math.max(1, Integer.getInteger("pzo.sightMemo.prove", 4096));
    private static final Object[] squares = new Object[SITES * PLAYERS * SLOTS];
    private static final long[] answers = new long[squares.length];
    private static final int[] cursors = new int[SITES * PLAYERS];
    private static final AtomicLong version = new AtomicLong(1);
    private static volatile Thread owner;
    private static boolean broken;
    private static int checked, sample;
    static long hits;

    private SightMemo() {}

    public static void begin(int group) {
        var thread = Thread.currentThread();
        if (owner == null) owner = thread;
        if (owner == thread) {
            int start = group * 2 * PLAYERS;
            Arrays.fill(cursors, start, start + 2 * PLAYERS, 0);
        }
    }

    public static void storeCounter(int[] counters, int player, int counter) {
        int previous = counters[player];
        counters[player] = counter;
        if (previous != counter) invalidate();
    }

    public static void invalidate() {
        version.incrementAndGet();
    }

    public static boolean could(IsoGridSquare square, int player, int site) {
        return ask(square, player, site, COULD);
    }

    public static boolean can(IsoGridSquare square, int player, int site) {
        return ask(square, player, site, CAN);
    }

    public static boolean couldAfterBatch(IsoGridSquare square, int player, Iterator<?> iterator, int site) {
        int flags = PlayerSightBatch.cachedFlags(square, player, iterator);
        return flags < 0 ? could(square, player, site) : (flags & COULD) != 0;
    }

    public static boolean canAfterBatch(IsoGridSquare square, int player, Iterator<?> iterator, int site) {
        int flags = PlayerSightBatch.cachedFlags(square, player, iterator);
        return flags < 0 ? can(square, player, site) : (flags & CAN) != 0;
    }

    private static boolean ask(IsoGridSquare square, int player, int site, int bit) {
        if (!LightingMemoPatch.countersArmed || !LightingMemoPatch.resetsArmed || Thread.currentThread() != owner || broken
                || square == null || player < 0 || player >= PLAYERS) return stock(square, player, bit);
        int lane = site * PLAYERS + player;
        int slot = lane * SLOTS + (cursors[lane]++ & (SLOTS - 1));
        long generation = version.get();
        long entry = answers[slot];
        if (squares[slot] == square && (entry >>> 3) == generation) {
            boolean answer = (entry & bit) != 0;
            if (checked >= PROVE && (++sample & 1023) != 0) {
                hits++;
                return answer;
            }
            boolean actual = stock(square, player, bit);
            if (version.get() != generation) return actual;
            if (actual != answer) {
                broken = true;
                PZOLogger.warn("[SightMemo] Stock visibility differed. Returning to stock for this session.");
            } else if (checked < PROVE && ++checked == PROVE) {
                PZOLogger.info("[SightMemo] " + PROVE + " stock visibility checks matched. Using memo answers.");
            }
            return actual;
        }

        boolean result = stock(square, player, bit);
        int flags = state(square, player);
        if (flags >= 0 && generation == version.get() && ((flags & bit) != 0) == result) {
            squares[slot] = square;
            answers[slot] = generation << 3 | flags;
        } else if (squares[slot] == square) {
            squares[slot] = null;
        }
        return result;
    }

    private static int state(IsoGridSquare square, int player) {
        if (Fields.VIS == null || Fields.TICK == null || Fields.PLAYER == null
                || !(square.lighting[player] instanceof JNILighting light)
                || (int) Fields.PLAYER.get(light) != player) return -1;
        int counter = LightingJNI.getUpdateCounter(player);
        return counter != -1 && (int) Fields.TICK.get(light) != counter ? -1 : (byte) Fields.VIS.get(light) & 6;
    }

    private static boolean stock(IsoGridSquare square, int player, int bit) {
        return bit == COULD ? square.isCouldSee(player) : square.isCanSee(player);
    }

    private static final class Fields {
        static final VarHandle VIS = field("vis", byte.class);
        static final VarHandle TICK = field("updateTick", int.class);
        static final VarHandle PLAYER = field("playerIndex", int.class);

        private static VarHandle field(String name, Class<?> type) {
            try {
                return MethodHandles.privateLookupIn(JNILighting.class, MethodHandles.lookup()).findVarHandle(JNILighting.class, name, type);
            } catch (ReflectiveOperationException failure) {
                return null;
            }
        }
    }
}
