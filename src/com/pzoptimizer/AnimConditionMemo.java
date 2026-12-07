package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import zombie.GameWindow;
import zombie.core.skinnedmodel.advancedanimation.AnimCondition;
import zombie.core.skinnedmodel.advancedanimation.AnimNode;
import zombie.core.skinnedmodel.advancedanimation.AnimState;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableHandle;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableReference;
import zombie.core.skinnedmodel.advancedanimation.IAnimationVariableSlot;
import zombie.core.skinnedmodel.advancedanimation.IAnimationVariableSource;
import zombie.core.math.PZMath;
import zombie.debug.DebugOptions;
import zombie.util.StringUtils;

/**
 * AnimState.getAnimNodes checks every node of the state, in priority order, every frame for every character. That's fine
 * for the game's own states (22 nodes at most), but mods add to them: Project A-Life puts 311 nodes into the zombies'
 * walking state and 992 into "bumped", and nearly all of them only apply to its own characters. Every ordinary zombie
 * asked "am I one of those" a few hundred times a frame.
 *
 * For big states I look up, once per state, the condition most nodes share and use it as their guard. A guard is checked
 * once per call, and when it fails every node behind it is passed over. Within a call each variable is also looked up and
 * read once. That needs reads without side effects: plain variable slots, and callbacks the purity audit proved (the rule
 * ActionParallel uses for its worker reads). Anything else goes through AnimCondition.check as stock. Nodes are sorted by
 * priority, so passing over some never changes where the stock loop stops.
 *
 * States with nodes from a mod on the card's list (ModAnimNodes.MEMO) always take the stock loop.
 *
 * One call in CHECK_EVERY is also done the stock way and compared; MAX_MISMATCHES differences turn this off for the
 * session.
 */
public final class AnimConditionMemo {
    public static volatile boolean active = true;

    // Game thread only, so plain counters
    public static long calls, skipped;
    public static final AtomicLong checks = new AtomicLong(), mismatches = new AtomicLong();

    // Below this the stock loop is faster
    private static final int MIN_NODES = 40;
    private static final int MIN_GUARDED = 8;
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

    private static int epoch, sinceCheck;
    private static boolean auditAsked;

    // Per handle index: stamped with the epoch that filled it
    private static int[] slotStamp = new int[256], stringStamp = new int[256], floatStamp = new int[256],
        boolStamp = new int[256];
    private static IAnimationVariableSlot[] slots = new IAnimationVariableSlot[256];
    private static boolean[] pure = new boolean[256];
    private static String[] strings = new String[256];
    private static float[] floats = new float[256];
    private static boolean[] bools = new boolean[256];

    private AnimConditionMemo() {}

    // Holds conditions but no nodes: a node points back at its state, which would keep the weak key alive
    private static final class Index {
        int size;
        AnimCondition[] guards;
        int[] stamp;
        boolean[] passes;
        // Per node: its two guards (-1 for none) and the next node with a different one
        final int[][] guard = new int[2][], next = new int[2][];
        boolean usable;
        int gen;
    }

    private static final WeakHashMap<AnimState, Index> indexes = new WeakHashMap<>();

    private static Index index(AnimState state) {
        Index x = indexes.get(state);
        if (x == null || x.size != state.nodes.size() || x.gen != ModAnimNodes.MEMO.gen()) indexes.put(state, x = build(state.nodes));
        return x;
    }

    private static String key(AnimCondition c) {
        AnimationVariableReference ref = (AnimationVariableReference) COND_REF.get(c);
        if (c.type == AnimCondition.Type.OR || ref == null || REF_SUB.get(ref) != null || c.name.isBlank()) return null;
        String value = switch (c.type) {
            case STRING, STRNEQ -> c.stringValue.toLowerCase(Locale.ROOT);
            case BOOL -> String.valueOf(c.boolValue);
            // Stock logs a missing number variable when it checks it, so I don't check those out of turn
            default -> null;
        };
        if (value == null) return null;
        return c.name.toLowerCase(Locale.ROOT) + ' ' + c.type + ' ' + value;
    }

    private static Index build(List<AnimNode> nodes) {
        Index x = new Index();
        int n = x.size = nodes.size();
        x.gen = ModAnimNodes.MEMO.gen();
        // A state holding nodes of a mod on the settings screen's list keeps the stock loop
        if (ModAnimNodes.anyFrom(ModAnimNodes.MEMO, nodes)) return x;
        List<AnimCondition> guards = new ArrayList<>();
        for (int i = 1; i < n; i++) {
            if (nodes.get(i - 1).compareSelectionConditions(nodes.get(i)) < 0) return x;
        }
        String[] first = new String[n];
        for (int level = 0; level < 2; level++) {
            Map<String, Integer> counts = new HashMap<>();
            for (int i = 0; i < n; i++) {
                for (AnimCondition c : guardable(nodes.get(i))) {
                    String k = key(c);
                    if (k != null && !k.equals(first[i])) counts.merge(k, 1, Integer::sum);
                }
            }
            Map<String, Integer> ids = new HashMap<>();
            int[] guard = x.guard[level] = new int[n], next = x.next[level] = new int[n];
            for (int i = 0; i < n; i++) {
                String best = null;
                AnimCondition condition = null;
                int most = MIN_GUARDED - 1;
                for (AnimCondition c : guardable(nodes.get(i))) {
                    String k = key(c);
                    if (k != null && !k.equals(first[i]) && counts.get(k) > most) {
                        most = counts.get(k);
                        best = k;
                        condition = c;
                    }
                }
                guard[i] = -1;
                if (best != null) {
                    Integer id = ids.get(best);
                    if (id == null) {
                        ids.put(best, id = guards.size());
                        guards.add(condition);
                    }
                    guard[i] = id;
                }
                if (level == 0) first[i] = best;
            }
            for (int i = n - 1; i >= 0; i--) next[i] = i + 1 < n && guard[i + 1] == guard[i] ? next[i + 1] : i + 1;
        }
        x.guards = guards.toArray(new AnimCondition[0]);
        x.stamp = new int[x.guards.length];
        x.passes = new boolean[x.guards.length];
        x.usable = x.guards.length > 0;
        return x;
    }

    // With an OR, one failed condition doesn't rule the node out
    private static AnimCondition[] guardable(AnimNode node) {
        for (AnimCondition c : node.conditions) {
            if (c.type == AnimCondition.Type.OR) return NO_CONDITIONS;
        }
        return node.conditions;
    }

    private static final AnimCondition[] NO_CONDITIONS = new AnimCondition[0];

    /** Start of AnimState.getAnimNodes: the finished list, or null for the stock loop. */
    public static List<AnimNode> select(AnimState state, IAnimationVariableSource source, List<AnimNode> out) {
        List<AnimNode> nodes = state.nodes;
        if (nodes.size() < MIN_NODES || !active || !bound || source == null || Thread.currentThread() != GameWindow.gameThread) return null;
        var debug = DebugOptions.instance.animation.animLayer;
        if (debug.logNodeConditions.getValue()
            || debug.allowAnimNodeOverride.getValue() && source.getVariableBoolean("dbgForceAnim")) return null;
        if (!auditAsked) {
            auditAsked = true;
            ActionParallel.ensureAuditStarted();
        }
        nextEpoch();
        Index x = index(state);
        if (!x.usable) return null;
        calls++;
        out.clear();
        AnimNode best = null;
        int n = nodes.size(), i = 0;
        while (i < n) {
            int skipTo = skip(x, i, source);
            if (skipTo > i) {
                skipped += skipTo - i;
                i = skipTo;
                continue;
            }
            AnimNode node = nodes.get(i++);
            if (best != null && best.compareSelectionConditions(node) > 0) break;
            if (pass(node.conditions, source)) {
                best = node;
                out.add(node);
            }
        }
        if (++sinceCheck >= CHECK_EVERY) {
            sinceCheck = 0;
            compare(state, source, out);
        }
        return out;
    }

    private static int skip(Index x, int i, IAnimationVariableSource source) {
        for (int level = 0; level < 2; level++) {
            int g = x.guard[level][i];
            if (g < 0) continue;
            if (x.stamp[g] != epoch) {
                x.stamp[g] = epoch;
                x.passes[g] = check(x.guards[g], source) || !repeatable(x.guards[g], source);
            }
            if (!x.passes[g]) return x.next[level][i];
        }
        return i;
    }

    // A value that could change between two reads can't speak for the other nodes
    private static boolean repeatable(AnimCondition c, IAnimationVariableSource source) {
        AnimationVariableReference ref = (AnimationVariableReference) COND_REF.get(c);
        IAnimationVariableSlot slot = ref.getVariable(source);
        return slot == null || ActionParallel.pureForMemo(slot);
    }

    private static void nextEpoch() {
        if (++epoch != 0) return;
        Arrays.fill(slotStamp, 0);
        Arrays.fill(stringStamp, 0);
        Arrays.fill(floatStamp, 0);
        Arrays.fill(boolStamp, 0);
        indexes.clear();
        epoch = 1;
    }

    private static void compare(AnimState state, IAnimationVariableSource source, List<AnimNode> out) {
        List<AnimNode> stock = new ArrayList<>();
        AnimNode best = null;
        for (AnimNode node : state.nodes) {
            if (best != null && best.compareSelectionConditions(node) > 0) break;
            if (node.checkConditions(source)) {
                best = node;
                stock.add(node);
            }
        }
        checks.incrementAndGet();
        if (stock.equals(out)) return;
        out.clear();
        out.addAll(stock);
        long m = mismatches.incrementAndGet();
        if (m <= MAX_MISMATCHES) PZOLogger.warn("[AnimConditionMemo] state " + state.name + " differs from stock");
        if (m >= MAX_MISMATCHES) {
            active = false;
            PZOLogger.warn("[AnimConditionMemo] " + m + " differences from stock, off for this session");
        }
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
        slotStamp = Arrays.copyOf(slotStamp, n);
        stringStamp = Arrays.copyOf(stringStamp, n);
        floatStamp = Arrays.copyOf(floatStamp, n);
        boolStamp = Arrays.copyOf(boolStamp, n);
        slots = Arrays.copyOf(slots, n);
        pure = Arrays.copyOf(pure, n);
        strings = Arrays.copyOf(strings, n);
        floats = Arrays.copyOf(floats, n);
        bools = Arrays.copyOf(bools, n);
    }
}
