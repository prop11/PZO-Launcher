package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;

/**
 * Compiles hot Lua functions to JVM code (JVM_LuaJit). See LuaJitCompiler for what a compiled function does and why it
 * stays exact.
 *
 * The sampler finds hot prototypes for the compiler. luaMainloop enters generated code at the frame's current pc
 * and continues interpreting when it hands back. Numeric promotion keeps the same Kahlua frame layout.
 * Nothing runs compiled in debug mode (the debugger steps the interpreter), and mods on the exclusion list (settings
 * screen) are never compiled.
 */
public final class LuaJit {

    /**
     * What a compiled function implements. direct is true when another compiled function called it straight (it pushed
     * the frame with fromLua false): then RETURN is done here and run returns 1. Otherwise run returns 0 once it hands
     * back to the interpreter.
     */
    public interface Fn {
        int run(KahluaThread thread, LuaCallFrame callFrame, boolean direct);
    }

    // Direct Lua-to-Lua calls nest Java frames; past this the call goes through the interpreter instead
    static final int MAX_DIRECT_DEPTH = 40;

    // Per Java thread, not per KahluaThread: it guards the Java stack, and any value is exact since the interpreter
    // gives the same answer. Not a KahluaThread field, so that class can be retransformed.
    private static final ThreadLocal<int[]> depth = ThreadLocal.withInitial(() -> new int[1]);

    public static int depth() {
        return depth.get()[0];
    }

    public static void addDepth(int delta) {
        depth.get()[0] += delta;
    }

    public static volatile boolean active = false;
    // JVM_LuaDirectCalls: compiled functions call compiled functions straight, without going back to the interpreter
    public static volatile boolean directCalls = false;

    public static final LongAdder compiled = new LongAdder();
    public static final LongAdder failed = new LongAdder();
    public static final LongAdder excluded = new LongAdder();
    public static final LongAdder entries = new LongAdder();
    static final LongAdder promoted = new LongAdder();
    static final LongAdder numericBlocks = new LongAdder();
    static final LongAdder promotionEntries = new LongAdder();
    static final LongAdder promotionFailed = new LongAdder();
    static final LongAdder numericHits = new LongAdder(), numericMisses = new LongAdder();

    public static void recordNumericBlock(boolean hit) {
        if (hit) numericHits.increment();
        else numericMisses.increment();
    }
    private static final int MAX_OPTIMIZED_PROTOTYPES = 128;
    private static final int MAX_OPTIMIZED_BYTES = 8 << 20;
    private static final java.util.Map<Prototype, Integer> optimizedSizes = new java.util.WeakHashMap<>();
    private static final int PROMOTION_ENTRIES = Math.max(1, Integer.getInteger("pzo.luajit.numericEntries", 32));

    private static final class Baseline implements Fn {
        final Fn code;
        private volatile int entries;
        private volatile boolean promotionRequested;

        Baseline(Fn code) {
            this.code = code;
        }

        @Override
        public int run(KahluaThread thread, LuaCallFrame frame, boolean direct) {
            if (frame.pc == 0 && entries < PROMOTION_ENTRIES) entries++;
            return code.run(thread, frame, direct);
        }
    }
    // Functions too big for one JIT-compilable method, cut into pieces; and the pieces they went into
    public static final LongAdder split = new LongAdder();
    public static final LongAdder pieces = new LongAdder();
    // Functions left to Kahlua because no cut got every piece under the JIT's size limit (counted in failed too)
    public static final LongAdder tooBigCount = new LongAdder();
    // Bytecode size of the largest method made, against LuaJitCompiler.JIT_LIMIT
    public static final java.util.concurrent.atomic.LongAccumulator largestPiece =
        new java.util.concurrent.atomic.LongAccumulator(Math::max, 0);

    // States in Prototype.pzoJit besides a Fn
    private static final Object PENDING = new Object(), FAILED = new Object(), EXCLUDED = new Object();

    private static volatile boolean bound, broken;
    private static MethodHandles.Lookup hostLookup;

    // static final, so the JIT turns them into plain field accesses; non-final handles cost a slow lookup per instruction
    private static final class Fields {
        static final VarHandle JIT;

        static {
            try {
                MethodHandles.Lookup p = MethodHandles.privateLookupIn(Prototype.class, MethodHandles.lookup());
                JIT = p.findVarHandle(Prototype.class, "pzoJit", Object.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Prototype has no compiler fields", e);
            }
        }
    }
    private static final ThreadPoolExecutor compiler =
        new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
            Thread t = new Thread(r, "PZO-LuaJit");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });

    // Lower-case path tokens ("/mods/<folder>/") of mods the player excluded
    private static volatile Set<String> excludedPaths = Set.of();
    // Functions that are compiled or excluded, so a change to the list can take them back or let them compile
    private static final java.util.Map<Prototype, Boolean> tracked = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private LuaJit() {}

    // luaMainloop only calls enter once a function has compiled code, so the sampler can't be started from there
    static {
        LuaJitHot.start();
    }

    /** The sampler's way in: binds on first use, false if the compiler stood down. */
    static boolean ready() {
        return (bound || bind()) && !broken;
    }

    private static boolean bind() {
        if (bound) return !broken;
        synchronized (LuaJit.class) {
            if (bound) return !broken;
            try {
                // Loads Fields, which fails if the Prototype patch didn't go in
                Object probe = Fields.JIT;
                hostLookup = MethodHandles.privateLookupIn(KahluaThread.class, MethodHandles.lookup());
            } catch (Throwable t) {
                broken = true;
                PZOLogger.warn("[LuaJit] Stood down, Lua stays interpreted: " + t);
            }
            bound = true;
            return !broken;
        }
    }

    /**
     * From luaMainloop, before it fetches callFrame's next instruction, when the function has compiled code (luaMainloop
     * checks that itself, see LuaJitPatch; with the call-only hook it's every instruction). Game thread, or whichever
     * thread runs Lua.
     */
    public static void enter(KahluaThread thread, LuaCallFrame callFrame) {
        if (!active || zombie.core.Core.debug) return;
        if (!bound && !bind()) return;
        if (broken) return;
        LuaClosure closure = callFrame.closure;
        if (closure == null) return;
        Prototype p = closure.prototype;
        Object state = Fields.JIT.get(p);
        // Which functions get compiled is LuaJitHot's call, from its own thread; nothing is counted here
        if (state instanceof Fn fn) fn.run(thread, callFrame, false);
    }

    /** Baseline code stays installed while its promotion is being built. */
    static boolean decided(Prototype p) {
        Object state = Fields.JIT.getVolatile(p);
        return state != null && (!(state instanceof Baseline tier) || tier.promotionRequested);
    }

    static boolean requestHot(Prototype p) {
        return requestHot(p, false);
    }

    /** A tight interpreted loop may have only a few dispatch entries but sustained self time. */
    static synchronized boolean requestHot(Prototype p, boolean sustained) {
        if (!active || broken || !bound) return false;
        Object state = Fields.JIT.getVolatile(p);
        if (isExcluded(p)) {
            if (state != EXCLUDED && Fields.JIT.compareAndSet(p, state, EXCLUDED)) {
                tracked.put(p, Boolean.TRUE);
                excluded.increment();
            }
            return false;
        }
        Baseline baseline = state instanceof Baseline candidate ? candidate : null;
        if (baseline != null) {
            if (baseline.promotionRequested || (!sustained && baseline.entries < PROMOTION_ENTRIES)) return false;
            baseline.promotionRequested = true;
        } else {
            if (state != null || !Fields.JIT.compareAndSet(p, null, PENDING)) return false;
            tracked.put(p, Boolean.TRUE);
        }
        Object expected = baseline != null ? baseline : PENDING;
        try {
            compiler.execute(() -> compile(p, baseline, expected));
            return true;
        } catch (RejectedExecutionException full) {
            if (baseline != null) baseline.promotionRequested = false;
            else Fields.JIT.compareAndSet(p, expected, null);
            return false;
        }
    }

    private static void compile(Prototype p, Baseline baseline, Object expected) {
        boolean numeric = baseline != null;
        if (Fields.JIT.getVolatile(p) != expected) return;
        try {
            LuaJitCompiler.Result result = LuaJitCompiler.compile(p.code, sourceName(p), numeric);
            if (result == null || (numeric && result.numericBlocks() == 0)) {
                if (!numeric) Fields.JIT.compareAndSet(p, expected, FAILED);
                return;
            }
            if (numeric && !fitsOptimizedBudget(result.bytes().length)) return;
            MethodHandles.Lookup hidden = hostLookup.defineHiddenClass(result.bytes(), false, MethodHandles.Lookup.ClassOption.NESTMATE);
            Fn fn = (Fn) hidden.findConstructor(hidden.lookupClass(), java.lang.invoke.MethodType.methodType(void.class)).invoke();
            if (!numeric && LaunchOptimization.LUA_NUMERIC_TIER.enabled() && LuaJitCompiler.hasNumericBlocks(p.code)) {
                fn = new Baseline(fn);
            }
            synchronized (LuaJit.class) {
                if (!active || isExcluded(p)) {
                    if (numeric) baseline.promotionRequested = false;
                    else Fields.JIT.compareAndSet(p, expected, null);
                    return;
                }
                if (!Fields.JIT.compareAndSet(p, expected, fn)) return;
                if (numeric) optimizedSizes.put(p, result.bytes().length);
            }
            if (numeric) {
                promoted.increment();
                numericBlocks.add(result.numericBlocks());
                promotionEntries.add(baseline.entries);
            } else {
                compiled.increment();
                if (result.pieces() > 1) {
                    split.increment();
                    pieces.add(result.pieces());
                }
            }
            largestPiece.accumulate(result.largest());
        } catch (Throwable error) {
            if (numeric) {
                promotionFailed.increment();
                return;
            }
            if (!Fields.JIT.compareAndSet(p, expected, FAILED)) return;
            failed.increment();
            if (error instanceof LuaJitCompiler.TooBig) tooBigCount.increment();
            if (failed.sum() <= 5) PZOLogger.warn("[LuaJit] " + sourceName(p) + " stays interpreted: " + error);
        }
    }

    private static synchronized boolean fitsOptimizedBudget(int size) {
        if (optimizedSizes.size() >= MAX_OPTIMIZED_PROTOTYPES) return false;
        int used = 0;
        for (int bytes : optimizedSizes.values()) used += bytes;
        return size <= MAX_OPTIMIZED_BYTES - used;
    }

    private static String sourceName(Prototype p) {
        String f = LuaSource.originPath(p);
        int line = p.lines != null && p.lines.length > 0 ? p.lines[0] : 0;
        return (f != null ? f : "?") + ":" + line;
    }

    private static boolean isExcluded(Prototype p) {
        if (excludedPaths.isEmpty()) return false;
        String f = LuaSource.originPath(p);
        String mod = LuaSource.prototypeModId(p);
        String lower = f == null ? "" : f.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String token : excludedPaths) {
            if (token.equalsIgnoreCase(mod) || lower.contains(token)) return true;
        }
        return false;
    }

    /**
     * Settings screen: replaces the excluded mods. Compiled functions of a newly excluded mod go back to the
     * interpreter at once, and functions of a mod taken off the list can be picked up by the sampler again.
     */
    public static synchronized void setExcludedPaths(java.util.Collection<String> tokens) {
        var next = new java.util.HashSet<String>();
        for (String t : tokens) {
            if (t != null && !t.isBlank()) next.add(t.trim().replace('\\', '/').toLowerCase(Locale.ROOT));
        }
        excludedPaths = Set.copyOf(next);
        if (!bound || broken) return;
        Prototype[] list;
        synchronized (tracked) {
            list = tracked.keySet().toArray(new Prototype[0]);
        }
        for (Prototype p : list) {
            boolean exclude = isExcluded(p);
            Object state = Fields.JIT.getVolatile(p);
            if (exclude && (state instanceof Fn || state == PENDING)) {
                if (Fields.JIT.compareAndSet(p, state, EXCLUDED)) {
                    optimizedSizes.remove(p);
                    excluded.increment();
                }
            } else if (!exclude && state == EXCLUDED) {
                Fields.JIT.setVolatile(p, null);
                tracked.remove(p);
            }
        }
    }

    public static String stats() {
        return "compiled " + compiled.sum() + " (" + split.sum() + " in " + pieces.sum() + " pieces, largest method "
            + largestPiece.get() + " bytes), stayed interpreted " + failed.sum() + " (" + tooBigCount.sum() + " too big)"
            + ", excluded " + excluded.sum() + ", promoted " + promoted.sum() + " (" + numericBlocks.sum()
            + " numeric blocks, " + promotionEntries.sum() + " baseline entries), promotion failures " + promotionFailed.sum()
            + ", numeric hits " + numericHits.sum() + ", numeric misses " + numericMisses.sum() + "; " + LuaJitHot.stats();
    }

    // Error reporting. With direct calls an error can pass more than one luaMainloop catch (or calleeFailed) on its way
    // out; vanilla, with one loop, reports it once, at the innermost frame. So each Throwable is reported the first
    // time only. Also covers vanilla's own nesting (metamethods called through call()).
    private static final class Reported {
        Throwable last;
        boolean skip;
    }

    private static final ThreadLocal<Reported> REPORTED = ThreadLocal.withInitial(Reported::new);

    public static final LongAdder errorsReported = new LongAdder();
    public static final LongAdder errorsSkipped = new LongAdder();

    public static void reportLog(Throwable e) {
        Reported r = REPORTED.get();
        if (active && r.last == e) {
            r.skip = true;
            errorsSkipped.increment();
            return;
        }
        r.last = e;
        r.skip = false;
        errorsReported.increment();
        zombie.core.logger.ExceptionLogger.logException(e);
    }

    public static void reportDebug(KahluaThread thread, Throwable e) {
        if (!REPORTED.get().skip) thread.debugException(e);
    }

    public static void reportStack(KahluaThread thread, LuaCallFrame callFrame) {
        if (!REPORTED.get().skip) thread.doStacktraceProper(callFrame);
    }

    private static final class FrameFields {
        static final VarHandle FROM_LUA;

        static {
            try {
                FROM_LUA = MethodHandles.privateLookupIn(LuaCallFrame.class, MethodHandles.lookup())
                    .findVarHandle(LuaCallFrame.class, "fromLua", boolean.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * A directly called compiled function threw (no luaMainloop was running it to catch the error): what luaMainloop's
     * catch does for that frame. Report once, then pop frames with their stack trace lines down to the first one not
     * entered from Lua (the callee, pushed with fromLua false), close its upvalues, and let the caller rethrow.
     */
    public static Throwable calleeFailed(KahluaThread thread, Throwable e, LuaCallFrame callee) {
        reportLog(e);
        reportDebug(thread, e);
        reportStack(thread, callee);
        se.krka.kahlua.vm.Coroutine co = thread.currentCoroutine;
        LuaCallFrame f;
        do {
            f = co.currentCallFrame();
            if (f == null) break;
            co.addStackTrace(f);
            co.popCallFrame();
        } while ((boolean) FrameFields.FROM_LUA.get(f));
        if (f != null) f.closeUpvalues(0);
        return e;
    }
}
