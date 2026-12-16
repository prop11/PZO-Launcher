package com.pzoptimizer.alife;

import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.UpValue;

/**
 * A-Life hooks every zombie update and every loaded square from Lua. For most zombies those handlers only look a few
 * tables up and return, but each one is still a full Lua call per zombie per frame. Here I make the same early-return
 * decisions in Java from A-Life's own tables and only enter Lua when A-Life has real work to do.
 *
 * Every rule mirrors one pinned version of the A-Life files (SourcePins). Anything I don't recognise (a changed
 * file, an extra handler, the profiler sampling, a value of the wrong type) runs the Lua as before.
 */
public final class ALifeGate {
    interface Host {
        int frame();
        KahluaTable env();
        boolean isZombie(Object o);
        boolean isSquare(Object o);
        boolean hasTarget(Object zombie);
        Object chunk(Object square);
        boolean hasBuilding(Object square);
        boolean hasBodies(Object square, boolean deadOnly);
    }

    static Host host;
    static volatile boolean broken;
    private static volatile boolean bound;

    private static final Double ZERO = 0.0;
    private static final int FALL = 0, SKIP = 1, SKIP_COUNT = 2, SKIP_FAST = 3, SKIP_FAR = 4, SKIP_BEAT = 5;

    private static int frame = Integer.MIN_VALUE;
    private static KahluaTable env;
    private static boolean ready, zombiesOn, squaresOn;
    private static KahluaTable pa, profiler, zombieSlot, squareSlot, fence, horde, seats, speed, squareLoad;
    private static Object zombieRun, squareRun, fenceEntry, hordeEntry, seatGuard, speedSquare, squareEntry;
    // Horde's beat table is file-local: upvalue 0 of Horde.betweenBeats, its first reference in the pinned source
    private static UpValue think;

    // Horde's skip counters are diagnostics only, so they are added once a frame
    private static KahluaTable metricsOwner;
    private static int pendingFar, pendingFast;

    // Kept between the decision and its effects
    private static double fenceSkip;

    private ALifeGate() {}

    static void bind() {
        bound = true;
    }

    public static boolean handlesEvent(String name) {
        return bound && !broken && ("OnZombieUpdate".equals(name) || "LoadGridsquare".equals(name));
    }

    /** Event.trigger after PZO's patch: replaces its call to LuaEventPatches.call. */
    public static void callPzo(LuaCaller caller, KahluaThread thread, Object closure, Object[] params, String event) {
        Object run = route(closure, params);
        if (run != null) com.pzoptimizer.LuaEventPatches.call(caller, thread, run, params, event);
    }

    /** Event.trigger without PZO's patch: replaces caller.protectedCallVoid. */
    public static void callStock(LuaCaller caller, KahluaThread thread, Object closure, Object[] params) {
        Object run = route(closure, params);
        if (run != null) caller.protectedCallVoid(thread, run, params);
    }

    /** The closure to call instead (null: nothing to call). */
    static Object route(Object closure, Object[] params) {
        if (broken || closure == null) return closure;
        try {
            if (!refresh() || params == null || params.length == 0) return closure;
            Object arg = params[0];
            if (closure == zombieRun) return zombiesOn ? zombieSlot(closure, arg) : closure;
            if (closure == seatGuard) return zombiesOn && seatIdle() ? null : closure;
            if (closure == squareRun) return squaresOn ? squareSlot(closure, arg) : closure;
            if (closure == speedSquare) return squaresOn && speedIdle() ? null : closure;
            return closure;
        } catch (Throwable t) {
            broken = true;
            com.pzoptimizer.PZOLogger.warn("[PZOAmodOptim] update gate off for this session: " + t);
            return closure;
        }
    }

    static Host host() {
        Host h = host;
        if (h == null) host = h = new GameHost();
        return h;
    }

    private static boolean refresh() {
        Host h = host();
        int f = h.frame();
        KahluaTable e = h.env();
        if (f == frame && e == env) return ready;
        flushMetrics();
        frame = f;
        env = e;
        ready = load(e);
        return ready;
    }

    static void flushMetrics() {
        KahluaTable owner = metricsOwner;
        if (owner != null && (pendingFar | pendingFast) != 0) {
            KahluaTable m = table(owner, "metrics");
            if (m != null) {
                add(m, "farSkipped", pendingFar);
                add(m, "fastSkipped", pendingFast);
            }
        }
        pendingFar = pendingFast = 0;
        metricsOwner = null;
    }

    private static void add(KahluaTable t, String key, int n) {
        if (n == 0) return;
        Object v = t.rawget(key);
        t.rawset(key, (v instanceof Double d ? d : 0.0) + n);
    }

    private static boolean load(KahluaTable e) {
        zombieRun = squareRun = fenceEntry = hordeEntry = seatGuard = speedSquare = squareEntry = null;
        think = null;
        if (e == null) return false;
        KahluaTable bridge = table(e, "PZOAmodOptimBridge");
        pa = table(e, "ProjectALife");
        if (bridge == null || pa == null) return false;
        zombiesOn = !truthy(bridge.rawget("disableZombieGate"));
        squaresOn = !truthy(bridge.rawget("disableSquareGate"));
        profiler = table(pa, "Profiler");
        KahluaTable events = SourcePins.ok(SourcePins.HANDLERS) ? table(table(pa, "Handlers"), "events") : null;
        zombieSlot = table(events, "OnZombieUpdate");
        squareSlot = table(events, "LoadGridsquare");
        zombieRun = zombieSlot != null ? zombieSlot.rawget("run") : null;
        squareRun = squareSlot != null ? squareSlot.rawget("run") : null;
        fence = SourcePins.ok(SourcePins.FENCE) ? table(pa, "AIFence") : null;
        fenceEntry = fence != null ? fence.rawget("zombieEntry") : null;
        horde = SourcePins.ok(SourcePins.HORDE) ? table(pa, "HordeRelations") : null;
        think = horde != null && horde.rawget("betweenBeats") instanceof LuaClosure c && c.upvalues.length > 0
            ? c.upvalues[0] : null;
        if (think == null) horde = null;
        hordeEntry = horde != null ? horde.rawget("pzoAmodZombieCallback") : null;
        seats = SourcePins.ok(SourcePins.SEATS) ? table(pa, "DrivingSeats") : null;
        seatGuard = seats != null ? seats.rawget("guardCollision") : null;
        speed = SourcePins.ok(SourcePins.SPEED) ? table(pa, "OutpostSpeed") : null;
        speedSquare = speed != null ? speed.rawget("onSquare") : null;
        squareLoad = SourcePins.ok(SourcePins.SQUARE_LOAD) ? table(pa, "SquareLoad") : null;
        squareEntry = squareLoad != null ? squareLoad.rawget("onSquare") : null;
        return true;
    }

    // Handlers.runnerOne: the plain loop runs only while the slot is simple and nothing samples or traces it
    private static KahluaTable plainList(KahluaTable slot) {
        if (slot.rawget("simple") != Boolean.TRUE || slot.rawget("traced") == Boolean.TRUE) return null;
        if (profiler == null || truthy(profiler.rawget("handlerSampling"))) return null;
        return table(slot, "list");
    }

    private static Object zombieSlot(Object closure, Object zombie) {
        if (!host().isZombie(zombie)) return closure;
        KahluaTable list = plainList(zombieSlot);
        int count = count(zombieSlot);
        if (list == null || count < 1 || count > 2) return closure;
        int fenceDecision = -1, hordeDecision = -1;
        Object hordeFn = null;
        for (int i = 1; i <= count; i++) {
            KahluaTable entry = list.rawget(i) instanceof KahluaTable t ? t : null;
            if (entry == null) return closure;
            Object fn = entry.rawget("fn");
            if (fn == null || fn != entry.rawget("raw")) return closure;
            Object name = entry.rawget("name");
            if ("ALifeAIFence".equals(name) && fence != null && fn == fenceEntry && fenceDecision < 0) {
                if (hordeFn != null) return closure; // A preceding Lua handler can change the fence state.
                fenceDecision = fenceDecide(zombie);
                if (fenceDecision == FALL) return closure;
            } else if ("ALifeHordeRelations".equals(name) && fn == hordeEntry && entry.rawget("safe") == Boolean.TRUE
                    && hordeDecision < 0) {
                hordeDecision = hordeDecide(zombie);
                // Its guard catches every error, so calling it on its own is what the slot loop would do
                if (hordeDecision == FALL) hordeFn = fn;
            } else {
                return closure;
            }
        }
        if (fenceDecision == SKIP_COUNT) table(fence, "observeSkip").rawset(zombie, fenceSkip - 1);
        if (hordeDecision > FALL) hordeEffects(hordeDecision);
        return hordeFn;
    }

    // Fence.zombieEntry and the start of its onZombieUpdate for a zombie it already turned down
    static int fenceDecide(Object z) {
        if (fence.rawget("callShell") != null) return FALL;
        KahluaTable rejected = table(fence, "rejected"), owned = table(fence, "owned"), fenced = table(fence, "fenced");
        if (rejected == null || owned == null || fenced == null) return FALL;
        if (rejected.rawget(z) != Boolean.TRUE || owned.rawget(z) == Boolean.TRUE || fenced.rawget(z) != null) return FALL;
        KahluaTable sim = table(pa, "ShellSimulation");
        if (sim != null && sim.rawget("retireUntilMs") != null) return FALL;
        boolean observers = fence.rawget("observersLive") == Boolean.TRUE;
        if (fence.rawget("quietReady") == Boolean.TRUE && !observers) return SKIP;
        if (profiler != null && profiler.rawget("sampling") == Boolean.TRUE) return FALL;
        KahluaTable perf = table(fence, "perf");
        if (perf == null || perf.rawget("aifence") != Boolean.TRUE || perf.rawget("perfb") != Boolean.TRUE) return FALL;
        if (!observers) return SKIP;
        KahluaTable skips = table(fence, "observeSkip");
        if (skips != null && skips.rawget(z) instanceof Double d && d > 0) {
            fenceSkip = d;
            return SKIP_COUNT;
        }
        return FALL;
    }

    // Horde.fastEntry, Horde.guard, Horde.zombieEntry and the between-beats return of Horde.onZombieUpdate
    static int hordeDecide(Object z) {
        KahluaTable fx = table(horde, "fx"), bites = table(horde, "bites"), shoves = table(horde, "shoves");
        KahluaTable farSkip = table(horde, "farSkip"), out = table(fx, "out"), guardOff = table(horde, "guardDisabled");
        if (out == null || bites == null || shoves == null || farSkip == null || guardOff == null) return FALL;
        boolean contact = bites.rawget(z) != null || shoves.rawget(z) != null;
        Object outUntil = out.rawget(z);
        if (outUntil != null) {
            return outUntil instanceof Double until && fx.rawget("now") instanceof Double now && now < until && !contact
                ? SKIP : FALL;
        }
        if (!(horde.rawget("frameNowMs") instanceof Double nowMs)) return FALL;
        double now = nowMs;
        boolean enabled = truthy(horde.rawget("enabled"));
        boolean guardDisabled = guardOff.rawget("onZombieUpdate") == Boolean.TRUE;
        Object skipUntil = farSkip.rawget(z);
        if (enabled && !guardDisabled && skipUntil != null && !contact) {
            // Horde.fastOn re-reads its switch when the cached one runs out, so Lua has to do that
            double at = horde.rawget("fastFlagAt") instanceof Double d ? d : 0;
            if (now >= at || now < at - 6000) return FALL;
            if (horde.rawget("fastFlag") == Boolean.TRUE) {
                if (!(skipUntil instanceof Double until)) return FALL;
                if (now < until) return SKIP_FAST;
            }
        }
        if (guardDisabled) return FALL;
        KahluaTable failures = table(horde, "guardFailures"), retry = table(horde, "guardRetryMs");
        if (failures == null || retry == null || failures.rawget("onZombieUpdate") != null
                || retry.rawget("onZombieUpdate") != null) return FALL;
        if (profiler != null && truthy(profiler.rawget("sampling"))) return FALL;
        if (!enabled) return SKIP;
        KahluaTable tk = table(horde, "tk");
        if (tk == null || tk.rawget("zombie") != null) return FALL;
        if (skipUntil != null) return skipUntil instanceof Double until && now < until && !contact ? SKIP_FAR : FALL;
        KahluaTable perf = table(horde, "perf");
        if (perf == null || perf.rawget("fastPath") != Boolean.TRUE) return FALL;
        if (!(think.getValue() instanceof KahluaTable beats) || beats == horde) return FALL;
        if (!(beats.rawget(z) instanceof Double due) || now >= due || contact) return FALL;
        KahluaTable car = table(pa, "ZombieCarAttack");
        if (car != null) {
            if (!(car.rawget("live") instanceof Double live)) return FALL;
            if (live > 0 && (!(car.rawget("strikes") instanceof KahluaTable strikes) || strikes.rawget(z) != null)) {
                return FALL;
            }
        }
        return host().hasTarget(z) ? FALL : SKIP_BEAT;
    }

    private static void hordeEffects(int decision) {
        if (decision == SKIP_FAST || decision == SKIP_FAR) {
            if (metricsOwner != horde) {
                flushMetrics();
                metricsOwner = horde;
            }
            pendingFar++;
            if (decision == SKIP_FAST) pendingFast++;
        } else if (decision == SKIP_BEAT) {
            clear(horde, "headScope");
            clear(horde, "headData");
            if (!ZERO.equals(horde.rawget("headUses"))) horde.rawset("headUses", ZERO);
            clear(horde, "targetScope");
            clear(horde, "scopeTarget");
        }
    }

    private static void clear(KahluaTable t, String key) {
        if (t.rawget(key) != null) t.rawset(key, null);
    }

    // DrivingSeats.guardCollision with no seat record and no passenger seat anywhere
    private static boolean seatIdle() {
        if (seats.rawget("idleOn") != Boolean.TRUE || !(seats.rawget("live") instanceof Double live) || live > 0) return false;
        KahluaTable passengers = table(pa, "DrivingPassengers");
        return passengers == null || passengers.rawget("seatLatch") != Boolean.TRUE;
    }

    // OutpostSpeed.onSquare with no outpost waiting on a build
    private static boolean speedIdle() {
        return speed.rawget("waitCount") instanceof Double waiting && waiting <= 0;
    }

    // SquareLoad.onSquare: queues the square for A-Life's own budgeted drain, which I do here
    private static Object squareSlot(Object closure, Object square) {
        if (squareLoad == null || !host().isSquare(square)) return closure;
        KahluaTable list = plainList(squareSlot);
        if (list == null || count(squareSlot) != 1 || !(list.rawget(1) instanceof KahluaTable entry)) return closure;
        Object fn = entry.rawget("fn");
        if (fn != squareEntry || fn != entry.rawget("raw") || !"ALifeSquareLoad".equals(entry.rawget("name"))) return closure;
        if (!(squareLoad.rawget("consumerCount") instanceof Double consumers)) return closure;
        if (consumers == 0) return null;
        KahluaTable ring = table(squareLoad, "ring"), metrics = table(squareLoad, "metrics");
        if (ring == null || metrics == null || squareLoad.rawget("enabled") != Boolean.TRUE
                || !(squareLoad.rawget("count") instanceof Double queued)
                || !(squareLoad.rawget("capacity") instanceof Double capacity)
                || !(squareLoad.rawget("tail") instanceof Double tail)
                || !(metrics.rawget("queued") instanceof Double total)
                || !(metrics.rawget("peak") instanceof Double peak)) return closure;
        if (queued >= capacity || capacity < 1 || tail < 1 || tail != Math.floor(tail)) return closure;
        ring.rawset(tail, square);
        squareLoad.rawset("tail", tail % capacity + 1);
        double next = queued + 1;
        squareLoad.rawset("count", next);
        metrics.rawset("queued", total + 1);
        if (next > peak) metrics.rawset("peak", next);
        return null;
    }

    private static int count(KahluaTable slot) {
        return slot.rawget("count") instanceof Double d && d == Math.floor(d) ? d.intValue() : -1;
    }

    static KahluaTable table(KahluaTable t, String key) {
        return t != null && t.rawget(key) instanceof KahluaTable v ? v : null;
    }

    private static boolean truthy(Object v) {
        return v != null && v != Boolean.FALSE;
    }

    static void reset() {
        bound = false;
        frame = Integer.MIN_VALUE;
        env = null;
        ready = false;
        pa = profiler = zombieSlot = squareSlot = fence = horde = seats = speed = squareLoad = null;
        zombieRun = squareRun = fenceEntry = hordeEntry = seatGuard = speedSquare = squareEntry = null;
        think = null;
        pendingFar = pendingFast = 0;
        metricsOwner = null;
        broken = false;
    }
}
