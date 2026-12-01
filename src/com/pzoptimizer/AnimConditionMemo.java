package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicLong;
import zombie.core.skinnedmodel.advancedanimation.AnimCondition;
import zombie.core.skinnedmodel.advancedanimation.AnimNode;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableHandle;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableReference;
import zombie.core.skinnedmodel.advancedanimation.IAnimationVariableSlot;
import zombie.core.skinnedmodel.advancedanimation.IAnimationVariableSource;
import zombie.core.math.PZMath;
import zombie.util.StringUtils;

/**
 * AnimState.getAnimNodes checks every node of the state, in priority order, every frame for every character, and
 * each condition looks its variable up again through the character (action context, then the character's own
 * variables) and reads its value again. A zombie walking state has 22 nodes and 27 conditions on 5 variables.
 *
 * Nothing can write a variable during one getAnimNodes call (one thread, no setters on the way), so within a call I
 * resolve each variable once and read its value once, then check every condition against that. A value is only
 * reused when reading it is side-effect free: plain variable slots, and callbacks the purity audit proved (the same
 * rule ActionParallel uses for its worker reads). Sub-source variables ($source.name), missing variables and
 * anything else go through AnimCondition.check as stock. The node order, the early break and every comparison are
 * the stock ones.
 *
 * One call in CHECK_EVERY is also evaluated the stock way and compared; MAX_MISMATCHES differences turn this off for
 * the session.
 */
public final class AnimConditionMemo {
    // Off by default: offline (map-backed variables, game's zombie states) the bookkeeping cost more than the reads it
    // saved, 117 vs 81 ns per getAnimNodes. Exact (0 differences in 93800 picks), so it stays for an in-game test.
    public static volatile boolean active = false;

    // Game thread only, so plain counters (an atomic add per condition costs more than the read it saves)
    public static long calls, reused;
    public static final AtomicLong checks = new AtomicLong(), mismatches = new AtomicLong();

    private static final int CHECK_EVERY = 64, MAX_MISMATCHES = 3;

    private static final VarHandle COND_REF, REF_HANDLE, REF_SUB;
    private static final boolean bound;

    static {
        VarHandle cond = null, handle = null, sub = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            cond = MethodHandles.privateLookupIn(AnimCondition.class, l)
                .findVarHandle(AnimCondition.class, "variableReference", AnimationVariableReference.class);
            MethodHandles.Lookup avr = MethodHandles.privateLookupIn(AnimationVariableReference.class, l);
            handle = avr.findVarHandle(AnimationVariableReference.class, "variableHandle", AnimationVariableHandle.class);
            sub = avr.findVarHandle(AnimationVariableReference.class, "subVariableSourceName", String.class);
            ok = true;
        } catch (Throwable t) {
            PZOLogger.warn("[AnimConditionMemo] fields not found, conditions stay stock: " + t);
        }
        COND_REF = cond;
        REF_HANDLE = handle;
        REF_SUB = sub;
        bound = ok;
    }

    private static Thread gameThread;
    // The source of the getAnimNodes call in progress (null: none, or not memoising this one)
    private static IAnimationVariableSource current;
    private static int epoch, sinceCheck;
    private static boolean checking, auditAsked;

    // Per handle index: stamped with the epoch that filled it
    private static int[] slotStamp = new int[256], stringStamp = new int[256], floatStamp = new int[256],
        boolStamp = new int[256];
    private static IAnimationVariableSlot[] slots = new IAnimationVariableSlot[256];
    private static boolean[] pure = new boolean[256];
    private static String[] strings = new String[256];
    private static float[] floats = new float[256];
    private static boolean[] bools = new boolean[256];

    private AnimConditionMemo() {}

    /** Start of AnimState.getAnimNodes. */
    public static void begin(IAnimationVariableSource source) {
        current = null;
        if (!active || !bound || source == null) return;
        Thread t = Thread.currentThread();
        if (gameThread == null) gameThread = t;
        if (t != gameThread) return;
        if (!auditAsked) {
            auditAsked = true;
            ActionParallel.ensureAuditStarted();
        }
        if (++epoch == 0) {
            java.util.Arrays.fill(slotStamp, 0);
            java.util.Arrays.fill(stringStamp, 0);
            java.util.Arrays.fill(floatStamp, 0);
            java.util.Arrays.fill(boolStamp, 0);
            epoch = 1;
        }
        current = source;
        calls++;
        checking = ++sinceCheck >= CHECK_EVERY;
        if (checking) sinceCheck = 0;
    }

    /** Replaces node.checkConditions(source) in AnimState.getAnimNodes. */
    public static boolean check(AnimNode node, IAnimationVariableSource source) {
        if (source != current || Thread.currentThread() != gameThread) return node.checkConditions(source);
        boolean result = pass(node.conditions, source);
        if (checking) {
            checks.incrementAndGet();
            if (result != node.checkConditions(source)) {
                long m = mismatches.incrementAndGet();
                if (m <= 3) PZOLogger.warn("[AnimConditionMemo] node " + node.name + " differs from stock");
                if (m >= MAX_MISMATCHES) {
                    active = false;
                    PZOLogger.warn("[AnimConditionMemo] " + m + " differences from stock, off for this session");
                }
                return !result;
            }
        }
        return result;
    }

    // AnimCondition.pass with check() below
    private static boolean pass(AnimCondition[] conditions, IAnimationVariableSource source) {
        boolean valid = true;
        for (AnimCondition condition : conditions) {
            if (condition.type == AnimCondition.Type.OR) {
                if (valid) break;
                valid = true;
            } else {
                valid = valid && check(condition, source);
            }
        }
        return valid;
    }

    // AnimCondition.check with the slot and its value memoised per call
    private static boolean check(AnimCondition c, IAnimationVariableSource source) {
        AnimCondition.Type type = c.type;
        if (type == AnimCondition.Type.OR) return false;
        AnimationVariableReference ref = (AnimationVariableReference) COND_REF.get(c);
        if (ref == null || REF_SUB.get(ref) != null) return c.check(source);
        AnimationVariableHandle h = (AnimationVariableHandle) REF_HANDLE.get(ref);
        // Allocated on the first lookup, and null for a blank name
        if (h == null) return c.check(source);
        int i = h.getVariableIndex();
        if (i < 0) return c.check(source);
        if (i >= slots.length) grow(i);
        int e = epoch;
        IAnimationVariableSlot slot;
        if (slotStamp[i] == e) {
            slot = slots[i];
            reused++;
        } else {
            slot = ref.getVariable(source);
            slots[i] = slot;
            pure[i] = slot != null && ActionParallel.pureForMemo(slot);
            slotStamp[i] = e;
        }
        // Missing variables warn once and depend on the type: stock does all of that
        if (slot == null) return c.check(source);
        switch (type) {
            case STRING:
                return StringUtils.equalsIgnoreCase(c.stringValue, string(i, slot, e));
            case STRNEQ:
                return !StringUtils.equalsIgnoreCase(c.stringValue, string(i, slot, e));
            case BOOL:
                return bool(i, slot, e) == c.boolValue;
            case EQU:
                return c.floatValue == number(i, slot, e);
            case NEQ:
                return c.floatValue != number(i, slot, e);
            case LESS:
                return number(i, slot, e) < c.floatValue;
            case GTR:
                return number(i, slot, e) > c.floatValue;
            case ABSLESS:
                return PZMath.abs(number(i, slot, e)) < c.floatValue;
            case ABSGTR:
                return PZMath.abs(number(i, slot, e)) > c.floatValue;
            default:
                return c.check(source);
        }
    }

    private static String string(int i, IAnimationVariableSlot slot, int e) {
        if (!pure[i]) return slot.getValueString();
        if (stringStamp[i] != e) {
            strings[i] = slot.getValueString();
            stringStamp[i] = e;
        }
        return strings[i];
    }

    private static float number(int i, IAnimationVariableSlot slot, int e) {
        if (!pure[i]) return slot.getValueFloat();
        if (floatStamp[i] != e) {
            floats[i] = slot.getValueFloat();
            floatStamp[i] = e;
        }
        return floats[i];
    }

    private static boolean bool(int i, IAnimationVariableSlot slot, int e) {
        if (!pure[i]) return slot.getValueBool();
        if (boolStamp[i] != e) {
            bools[i] = slot.getValueBool();
            boolStamp[i] = e;
        }
        return bools[i];
    }

    private static void grow(int i) {
        int n = Math.max(i + 1, slots.length * 2);
        slotStamp = java.util.Arrays.copyOf(slotStamp, n);
        stringStamp = java.util.Arrays.copyOf(stringStamp, n);
        floatStamp = java.util.Arrays.copyOf(floatStamp, n);
        boolStamp = java.util.Arrays.copyOf(boolStamp, n);
        slots = java.util.Arrays.copyOf(slots, n);
        pure = java.util.Arrays.copyOf(pure, n);
        strings = java.util.Arrays.copyOf(strings, n);
        floats = java.util.Arrays.copyOf(floats, n);
        bools = java.util.Arrays.copyOf(bools, n);
    }
}
