package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;

/**
 * Compiles hot Lua functions to JVM code (JVM_LuaJit). See LuaJitCompiler for what a compiled function does and why it
 * stays exact.
 *
 * luaMainloop calls enter() right before it fetches each instruction. For a function that isn't compiled that only
 * counts; once a function has run HOT_INSTRUCTIONS instructions it's compiled on a background thread, and from then on
 * enter() runs the compiled code from the frame's pc until the next instruction the interpreter has to do itself.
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
    private static final ExecutorService compiler = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PZO-LuaJit");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    // Lower-case path tokens ("/mods/<folder>/") of mods the player excluded
    private static final Set<String> excludedPaths = ConcurrentHashMap.newKeySet();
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

    /** A function has a state (compiled, pending, rejected or excluded): the sampler leaves it alone. */
    static boolean decided(Prototype p) {
        return Fields.JIT.getVolatile(p) != null;
    }

    /** From LuaJitHot's thread: compile p unless something already decided about it. True when a compile was queued. */
    static boolean requestHot(Prototype p) {
        if (!active || broken || !bound) return false;
        if (isExcluded(p)) {
            if (Fields.JIT.compareAndSet(p, null, EXCLUDED)) {
                tracked.put(p, Boolean.TRUE);
                excluded.increment();
            }
            return false;
        }
        if (!Fields.JIT.compareAndSet(p, null, PENDING)) return false;
        compiler.execute(() -> {
            try {
                LuaJitCompiler.Result result = LuaJitCompiler.compile(p.code, sourceName(p));
                if (result == null) {
                    Fields.JIT.setVolatile(p, FAILED);
                    return;
                }
                MethodHandles.Lookup hidden = hostLookup.defineHiddenClass(result.bytes(), false, MethodHandles.Lookup.ClassOption.NESTMATE);
                Fn fn = (Fn) hidden.findConstructor(hidden.lookupClass(), java.lang.invoke.MethodType.methodType(void.class)).invoke();
                Fields.JIT.setVolatile(p, fn);
                tracked.put(p, Boolean.TRUE);
                compiled.increment();
                if (result.pieces() > 1) {
                    split.increment();
                    pieces.add(result.pieces());
                }
                largestPiece.accumulate(result.largest());
            } catch (LuaJitCompiler.TooBig tooBig) {
                Fields.JIT.setVolatile(p, FAILED);
                failed.increment();
                tooBigCount.increment();
                if (tooBigCount.sum() <= 5) PZOLogger.warn("[LuaJit] " + sourceName(p) + " stays interpreted: " + tooBig.getMessage());
            } catch (Throwable t) {
                Fields.JIT.setVolatile(p, FAILED);
                failed.increment();
                if (failed.sum() <= 5) PZOLogger.warn("[LuaJit] " + sourceName(p) + " stays interpreted: " + t);
            }
        });
        return true;
    }

    private static String sourceName(Prototype p) {
        String f = p.filename != null ? p.filename : p.file;
        int line = p.lines != null && p.lines.length > 0 ? p.lines[0] : 0;
        return (f != null ? f : "?") + ":" + line;
    }

    private static boolean isExcluded(Prototype p) {
        if (excludedPaths.isEmpty()) return false;
        String f = p.filename != null ? p.filename : p.file;
        if (f == null) return false;
        String lower = f.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String token : excludedPaths) {
            if (lower.contains(token)) return true;
        }
        return false;
    }

    /**
     * Settings screen: replaces the excluded mods. Compiled functions of a newly excluded mod go back to the
     * interpreter at once, and functions of a mod taken off the list can be picked up by the sampler again.
     */
    public static synchronized void setExcludedPaths(java.util.Collection<String> tokens) {
        excludedPaths.clear();
        for (String t : tokens) {
            if (t != null && !t.isBlank()) excludedPaths.add(t.trim().toLowerCase(Locale.ROOT));
        }
        if (!bound || broken) return;
        Prototype[] list;
        synchronized (tracked) {
            list = tracked.keySet().toArray(new Prototype[0]);
        }
        for (Prototype p : list) {
            boolean exclude = isExcluded(p);
            Object state = Fields.JIT.getVolatile(p);
            if (exclude && state instanceof Fn) {
                Fields.JIT.setVolatile(p, EXCLUDED);
            } else if (!exclude && state == EXCLUDED) {
                Fields.JIT.setVolatile(p, null);
                tracked.remove(p);
            }
        }
    }

    public static String stats() {
        return "compiled " + compiled.sum() + " (" + split.sum() + " in " + pieces.sum() + " pieces, largest method "
            + largestPiece.get() + " bytes), stayed interpreted " + failed.sum() + " (" + tooBigCount.sum() + " too big)"
            + ", excluded " + excluded.sum() + "; " + LuaJitHot.stats();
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
