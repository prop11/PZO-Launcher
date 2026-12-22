package com.pzoptimizer;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Times every call the game makes from Java into Lua: event handlers, UI drawing and input, timed actions, Lua files
 * as they load, and everything else that goes through KahluaThread's pcall family (LuaCostPatch puts enter/exit round
 * those). Time is self time: a function that calls back into Java which calls Lua again only keeps its own part, so
 * every millisecond lands on one mod.
 *
 * Off, the hook costs one field read per call. On (profiler window or overlay open, a recording, or a loading report),
 * each call costs two clock reads and a lookup. Allocation bytes per call only with the Allocs switch.
 *
 * Game thread only, apart from the error hook which checks the thread too.
 */
public final class LuaCost {

    // Read by the KahluaThread hook on every Java-to-Lua call
    public static volatile boolean on;
    // Window or overlay open (frames are counted), REC paused, loading report running
    private static boolean framed, paused, loading;
    static boolean allocs;
    private static volatile Thread gameThread;

    // Set by LuaEventPatches right before the pcall of an event callback, taken by the next enter
    static String nextEvent, nextNet;

    // Kinds of entry, from the event name or from the Java method that called into Lua
    static final int EVENT = 0, UI = 1, ACTION = 2, FILE = 3, HOOK = 4, CALL = 5, ZONE = 6;
    static final String[] KIND_NAMES = {"event", "ui", "action", "file", "hook", "call", "zone"};

    static final class Handler {
        final Object prototype;
        final String label, where, mod;
        final int kind;
        final boolean self;
        Handler nextSameProto;
        long frameNs, frameBytes, frameMax;
        int frameCalls;
        boolean touched;
        long allNs, allCalls, allBytes, allMax;
        long recNs, recCalls, recBytes, recSlowNs, recMax;
        long loadNs, loadCalls, loadMax;
        // Calls that ended in a Lua error, and their time
        long errNs, errCalls;
        // Last 10 seconds, one slot per second: ns, calls, bytes, max, and the second each slot holds
        long[] sec;
        int[] secStamp;

        Handler(Object prototype, String label, int kind, String where, String mod) {
            this.prototype = prototype;
            this.label = label;
            this.kind = kind;
            this.where = where;
            this.mod = mod;
            this.self = SELF_MOD.equalsIgnoreCase(mod);
        }

        long liveNs() { return liveSum(0); }
        long liveCalls() { return liveSum(1); }
        long liveBytes() { return liveSum(2); }

        long liveMax() {
            if (sec == null) return 0;
            long m = 0;
            for (int i = 0; i < 10; i++) if (secStamp[i] > curSec - 10) m = Math.max(m, sec[30 + i]);
            return m;
        }

        private long liveSum(int part) {
            if (sec == null) return 0;
            long t = 0;
            for (int i = 0; i < 10; i++) if (secStamp[i] > curSec - 10) t += sec[part * 10 + i];
            return t;
        }
    }

    private static final String SELF_MOD = "MPOptimiser";
    private static final IdentityHashMap<Object, Handler> handlers = new IdentityHashMap<>();
    private static final ArrayList<Handler> allHandlers = new ArrayList<>();
    // Direct-mapped cache in front of the map; most frames call the same few hundred functions
    private static final Object[] cacheKey = new Object[512];
    private static final String[] cacheLabel = new String[512];
    private static final Handler[] cacheVal = new Handler[512];
    private static final ArrayList<Handler> touched = new ArrayList<>();

    // Call stack of Lua entries
    private static final int MAX_DEPTH = 256;
    private static final Object[] stFn = new Object[MAX_DEPTH];
    private static final String[] stLabel = new String[MAX_DEPTH], stNet = new String[MAX_DEPTH];
    private static final long[] stStart = new long[MAX_DEPTH], stChild = new long[MAX_DEPTH];
    private static final long[] stAlloc = new long[MAX_DEPTH], stAllocChild = new long[MAX_DEPTH];
    private static final boolean[] stSpiked = new boolean[MAX_DEPTH], stErr = new boolean[MAX_DEPTH];
    private static int depth;
    private static long overflow;

    // Per frame, read by LiveProfiler
    static Handler frameTop;
    static long frameTopNs;

    // Seconds: the live window is the last 10
    private static int curSec = Integer.MIN_VALUE / 2;
    private static final int[] secFrames = new int[10], secFrameStamp = new int[10];
    private static long allFrames, recFrames;

    // Profiler's own cost: every 64th exit is timed in full and scaled up
    private static long entries, costSampled, costSampleNs, frameEntries;
    private static final double[] costHist = new double[10];
    private static final int[] costStamp = new int[10];

    // Spikes: single calls over the threshold; only the innermost slow call is kept
    static long spikeNs = 8_000_000L;
    private static final int SPIKE_KEEP = 200;
    private static final long[] spAt = new long[SPIKE_KEEP], spTotal = new long[SPIKE_KEEP], spSelf = new long[SPIKE_KEEP];
    private static final Handler[] spH = new Handler[SPIKE_KEEP];
    private static int spHead, spCount;
    private static long spTotalSeen;

    // Errors, grouped by mod and first line
    private static final class LuaError {
        String mod, label, first, text;
        long count, firstAt, lastAt;
        boolean whileLoading;
    }
    private static final LinkedHashMap<String, LuaError> errors = new LinkedHashMap<>();
    private static int errorsSeen;
    private static long errorAlertEpoch;
    // Error groups the alert UI has shown and the player has opened, per epoch; Lua forgets them on every reload
    private static int errorAlertSeen, errorAlertAnnounced;
    static long recErrors;

    // Network commands: received (handler time) and sent (count), by module and command
    private static final HashMap<String, long[]> netIn = new HashMap<>(), netOut = new HashMap<>();
    // Server: handling time of received commands by the player who sent them and by the mod that handled them
    private static final HashMap<String, long[]> netPlayers = new HashMap<>(), netMods = new HashMap<>();

    // Loading report
    private static String loadPhase = "", lastPhase = "";
    private static long loadStartNs, loadEndNs, loadWallMs;
    private static boolean loadDone;

    // Per-mod Lua cost over the last 60 seconds for the overview chart: top mods by ms per frame each second
    private static final int HIST = 60;
    private static final String[][] histMods = new String[HIST][];
    private static final float[][] histMs = new float[HIST][];
    private static final float[] histOther = new float[HIST];
    private static final int[] histStamp = new int[HIST];
    private static final HashMap<String, Long> secByMod = new HashMap<>();

    private static com.sun.management.ThreadMXBean threadBean;

    private LuaCost() {}

    // KahluaThread hook

    /** Start of each KahluaThread pcall(fn, ...) from Java. Returns a token for exit, 0 when not measured. */
    public static long enter(Object fn) {
        if (!on) return 0L;
        return enterSlow(fn);
    }

    /** Every way out of the pcall that enter started. */
    public static void exit(long token) {
        if (token != 0L) exitSlow((int) token);
    }

    private static long enterSlow(Object fn) {
        Thread t = Thread.currentThread();
        if (t != gameThread) {
            if (gameThread != null) return 0L;
            gameThread = t;
        }
        int d = depth;
        if (d >= MAX_DEPTH || !(fn instanceof se.krka.kahlua.vm.LuaClosure)) {
            overflow++;
            return 0L;
        }
        stFn[d] = fn;
        stLabel[d] = nextEvent;
        stNet[d] = nextNet;
        nextEvent = null;
        nextNet = null;
        stChild[d] = 0;
        stSpiked[d] = false;
        stErr[d] = false;
        if (allocs) {
            stAllocChild[d] = 0;
            stAlloc[d] = allocated();
        }
        depth = d + 1;
        stStart[d] = System.nanoTime();
        return d + 1;
    }

    private static void exitSlow(int token) {
        long now = System.nanoTime();
        if (token > depth || Thread.currentThread() != gameThread) return;
        // An exit that never came (a Java error out of the call) leaves entries above this one; close them here
        while (depth > token) pop(now, false);
        boolean timeIt = (++entries & 63) == 0;
        pop(now, timeIt);
    }

    private static void pop(long now, boolean timeIt) {
        int d = --depth;
        long total = now - stStart[d];
        long self = total - stChild[d];
        if (self < 0) self = 0;
        if (d > 0) stChild[d - 1] += total;
        long bytes = 0;
        if (allocs) {
            long a = allocated() - stAlloc[d];
            bytes = Math.max(0, a - stAllocChild[d]);
            if (d > 0) stAllocChild[d - 1] += a;
        }
        Object fn = stFn[d];
        stFn[d] = null;
        Handler h = null;
        try {
            h = fn instanceof Handler zone ? zone : handlerFor(fn, stLabel[d]);
            if (h != null) {
                count(h, d, total, self, bytes);
                if (stErr[d]) {
                    h.errNs += total;
                    h.errCalls++;
                }
                if (BlackBox.on) BlackBox.call(h, stStart[d], total, d);
            }
            String net = stNet[d];
            if (net != null) {
                // module \t command, then \t player on a server
                int t2 = net.indexOf('\t', net.indexOf('\t') + 1);
                if (t2 > 0) {
                    netAdd(netPlayers, net.substring(t2 + 1), total);
                    net = net.substring(0, t2);
                }
                netAdd(netIn, net, total);
                if (h != null) netAdd(netMods, h.mod, total);
            }
        } catch (Throwable ignored) {
        }
        frameEntries++;
        if (d == 0 && framed) LiveProfiler.topLua(total);
        if (timeIt) {
            costSampled++;
            costSampleNs += System.nanoTime() - now;
        }
    }

    private static void count(Handler h, int d, long total, long self, long bytes) {
        if (loading) {
            h.loadNs += self;
            h.loadCalls++;
            if (self > h.loadMax) h.loadMax = self;
        }
        if (!framed || paused) return;
        h.frameNs += self;
        h.frameCalls++;
        h.frameBytes += bytes;
        if (self > h.frameMax) h.frameMax = self;
        if (self > h.allMax) h.allMax = self;
        if (LiveProfiler.recording && self > h.recMax) h.recMax = self;
        if (!h.touched) {
            h.touched = true;
            touched.add(h);
        }
        if (!h.self && h.frameNs > frameTopNs) {
            frameTop = h;
            frameTopNs = h.frameNs;
        }
        if (total >= spikeNs) {
            if (!stSpiked[d] && !h.self) spike(h, total, self);
            if (d > 0) stSpiked[d - 1] = true;
        } else if (stSpiked[d] && d > 0) {
            stSpiked[d - 1] = true;
        }
    }

    private static long allocated() {
        try {
            com.sun.management.ThreadMXBean b = threadBean;
            if (b == null) {
                b = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
                if (!b.isThreadAllocatedMemoryEnabled()) b.setThreadAllocatedMemoryEnabled(true);
                threadBean = b;
            }
            return b.getCurrentThreadAllocatedBytes();
        } catch (Throwable t) {
            allocs = false;
            return 0;
        }
    }

    private static Handler handlerFor(Object fn, String label) {
        if (ModApi.anyWrapper) fn = ModApi.originalOf(fn);
        Object proto = fn instanceof se.krka.kahlua.vm.LuaClosure lc && lc.prototype != null ? lc.prototype : fn;
        int slot = System.identityHashCode(proto) & 511;
        if (cacheKey[slot] == proto) {
            String cl = cacheLabel[slot];
            if (label == cl || (label != null && label.equals(cl))) return cacheVal[slot];
        }
        Handler head = handlers.get(proto);
        Handler h = null;
        if (head == null) {
            h = newHandler(proto, label);
            handlers.put(proto, h);
            allHandlers.add(h);
        } else if (label == null) {
            for (Handler cur = head; cur != null; cur = cur.nextSameProto) {
                if (cur.kind != EVENT) {
                    h = cur;
                    break;
                }
            }
            if (h == null) {
                h = newHandler(proto, null);
                h.nextSameProto = head.nextSameProto;
                head.nextSameProto = h;
                allHandlers.add(h);
            }
        } else {
            for (Handler cur = head; cur != null; cur = cur.nextSameProto) {
                if (cur.kind == EVENT && label.equals(cur.label)) {
                    h = cur;
                    break;
                }
            }
            if (h == null) {
                h = newHandler(proto, label);
                h.nextSameProto = head.nextSameProto;
                head.nextSameProto = h;
                allHandlers.add(h);
            }
        }
        cacheKey[slot] = proto;
        cacheLabel[slot] = label;
        cacheVal[slot] = h;
        return h;
    }

    private static Handler newHandler(Object proto, String label) {
        String where = "?";
        if (proto instanceof se.krka.kahlua.vm.Prototype p) {
            String file = LuaSource.originPath(p);
            where = (file == null ? "?" : file.replace('\\', '/')) + ":" + p.name;
        }
        int kind = EVENT;
        if (label == null) {
            // Not an event: the Java method that called into Lua says what it is. Once per function.
            String[] k = callerOf();
            kind = Integer.parseInt(k[0]);
            label = k[1];
        }
        return new Handler(proto, LiveProfiler.clean(label), kind, where, LiveProfiler.modOf(where));
    }

    private static final StackWalker WALKER = StackWalker.getInstance();

    private static String[] callerOf() {
        String found = WALKER.walk(s -> s.map(f -> f.getClassName() + "." + f.getMethodName())
            .filter(n -> !n.startsWith("com.pzoptimizer.") && !n.startsWith("se.krka.") && !n.startsWith("java.")
                && !n.startsWith("jdk.") && !n.startsWith("sun."))
            .findFirst().orElse("?"));
        String shortName = found;
        int dot = found.lastIndexOf('.', found.lastIndexOf('.') - 1);
        if (dot >= 0) shortName = found.substring(dot + 1);
        int kind;
        if (found.startsWith("zombie.Lua.LuaManager.RunLua")) {
            kind = FILE;
            shortName = "file";
        } else if (found.startsWith("zombie.ui.") || found.startsWith("zombie.core.textures.")) {
            kind = UI;
        } else if (found.contains("TimedAction")) {
            kind = ACTION;
        } else if (found.startsWith("zombie.Lua.LuaHookManager")) {
            kind = HOOK;
        } else {
            kind = CALL;
        }
        return new String[] {Integer.toString(kind), shortName.replace('$', '.')};
    }

    private static void spike(Handler h, long total, long self) {
        int i = spHead;
        spAt[i] = System.currentTimeMillis();
        spTotal[i] = total;
        spSelf[i] = self;
        spH[i] = h;
        spHead = (i + 1) % SPIKE_KEEP;
        if (spCount < SPIKE_KEEP) spCount++;
        spTotalSeen++;
    }

    private static void netAdd(HashMap<String, long[]> map, String key, long ns) {
        long[] a = map.computeIfAbsent(key, k -> new long[3]);
        a[0]++;
        a[1] += ns;
        if (ns > a[2]) a[2] = ns;
    }

    /** Start of LuaManager.GlobalObject.sendClientCommand / sendServerCommand. */
    public static void netSent(String module, String command) {
        if (!on || Thread.currentThread() != gameThread) return;
        netAdd(netOut, LiveProfiler.clean(module) + '\t' + LiveProfiler.clean(command), 0);
    }

    // Errors

    // One Lua error reaches the game's list twice: debugException adds the Java exception, then flushErrorMessage the
    // Lua stack trace. The first waits here for the second so they count as one error.
    private static String pendFirst, pendText, pendMod, pendLabel;
    private static long pendAt;

    /** End of KahluaThread.debugException: the Java side of a Lua error was added to the game's list. */
    public static void luaErrorException() {
        if (on && depth > 0 && Thread.currentThread() == gameThread) stErr[depth - 1] = true;
        try {
            String text = lastError();
            if (text == null) return;
            synchronized (errors) {
                commitPending();
                String[] where = currentWhere();
                pendFirst = firstLine(text);
                pendText = text.trim();
                pendMod = where[0];
                pendLabel = where[1];
                pendAt = System.nanoTime();
            }
        } catch (Throwable ignored) {
        }
    }

    /** End of KahluaThread.flushErrorMessage: the Lua stack trace of an error was added to the game's list. */
    public static void luaErrorTrace() {
        try {
            String text = lastError();
            if (text == null) return;
            synchronized (errors) {
                if (pendFirst != null && System.nanoTime() - pendAt < 1_000_000_000L) {
                    String mod = pendMod != null ? pendMod : modFromTrace(text);
                    if ("@game".equals(mod)) mod = modFromTrace(pendText);
                    add(mod, pendLabel, pendFirst, text.trim() + "\n\n" + pendText);
                    pendFirst = null;
                    return;
                }
                commitPending();
                String[] where = currentWhere();
                add(where[0] != null ? where[0] : modFromTrace(text), where[1], firstLine(text), text.trim());
            }
        } catch (Throwable ignored) {
        }
    }

    private static String lastError() {
        List<String> list = se.krka.kahlua.vm.KahluaThread.m_errors_list;
        if (list == null || list.isEmpty()) return null;
        return list.get(list.size() - 1);
    }

    // Mod and handler of the Lua entry that is running, when the profiler measures; null mod otherwise
    private static String[] currentWhere() {
        if (Thread.currentThread() == gameThread && depth > 0) {
            Handler h = handlerFor(stFn[depth - 1], stLabel[depth - 1]);
            if (h != null) return new String[] {h.mod, h.label + " " + LiveProfiler.scriptOf(h.where)};
        }
        return new String[] {null, ""};
    }

    private static String firstLine(String text) {
        String t = text.trim();
        int nl = t.indexOf('\n');
        String first = (nl > 0 ? t.substring(0, nl) : t).trim();
        return first.length() > 200 ? first.substring(0, 200) : first;
    }

    // An exception whose stack trace never came (called under errors' lock)
    private static void commitPending() {
        if (pendFirst == null) return;
        add(pendMod != null ? pendMod : modFromTrace(pendText), pendLabel, pendFirst, pendText);
        pendFirst = null;
    }

    // Called under errors' lock
    private static void add(String mod, String label, String first, String text) {
        String key = mod + '\u0001' + first;
        LuaError e = errors.get(key);
        long now = System.currentTimeMillis();
        if (e == null) {
            if (errors.size() >= 300) return;
            e = new LuaError();
            e.mod = mod;
            e.first = first;
            e.label = label;
            e.text = text.length() > 4000 ? text.substring(0, 4000) : text;
            e.firstAt = now;
            e.whileLoading = loading;
            errors.put(key, e);
        }
        e.count++;
        e.lastAt = now;
        errorsSeen++;
        if (LiveProfiler.recording) recErrors++;
    }

    // B42 stack traces end lines with "| MOD: <name>"; the innermost one is the mod
    private static String modFromTrace(String text) {
        int at = text.indexOf("| MOD: ");
        if (at < 0) return "@game";
        int end = text.indexOf('\n', at);
        String m = (end > 0 ? text.substring(at + 7, end) : text.substring(at + 7)).trim();
        return m.isEmpty() ? "@game" : m;
    }

    // Loading report

    /** Start of LuaManager.init: a new Lua state is about to load every file. */
    public static void luaInit() {
        ProfilerSystem.ensureStarted();
        // A save loading from the menu may reset Lua part way; that stays one game load
        loadBegin("game".equals(loadPhase) && loading ? "game" : "boot");
    }

    /** Start of GameLoadingState.enter: a save is loading. */
    public static void gameLoadBegin() {
        loadBegin("game");
    }

    private static void loadBegin(String phase) {
        if (!LaunchOptimization.PROFILER_LOAD_REPORT.enabled()) return;
        if (loading && phase.equals(loadPhase)) return;
        for (Handler h : allHandlers) {
            h.loadNs = 0;
            h.loadCalls = 0;
            h.loadMax = 0;
        }
        loadPhase = phase;
        loadStartNs = System.nanoTime();
        loadWallMs = System.currentTimeMillis();
        loadDone = false;
        loading = true;
        refresh();
    }

    /** Every event the game fires while a loading report runs (LuaEventPatches.enter). */
    static void eventSeen(String name) {
        if (!loading) return;
        boolean end = "OnGameStart".equals(name) || "OnServerStarted".equals(name)
            || ("OnMainMenuEnter".equals(name) && "boot".equals(loadPhase));
        if (!end) return;
        loading = false;
        loadDone = true;
        loadEndNs = System.nanoTime();
        lastPhase = loadPhase;
        refresh();
        PZOLogger.info("[LuaCost] Loading report: " + lastPhase + " in " + LiveProfiler.fmt((loadEndNs - loadStartNs) / 1e9) + " s");
    }

    // State from LiveProfiler and Lua

    /** LiveProfiler.on changed (window, overlay or recording). */
    static void setFramed(boolean f) {
        if (f && !framed) {
            depth = 0;
            touched.clear();
        }
        framed = f;
        refresh();
    }

    static void setPaused(boolean p) {
        paused = p;
        refresh();
    }

    static boolean paused() {
        return paused;
    }

    static Thread gameThread() {
        return gameThread;
    }

    // Mod author zones (PZOApi.profileBegin / profileEnd): timed like a call, charged to the calling mod
    private static final HashMap<String, Handler> zones = new HashMap<>();

    static void zoneBegin(String name) {
        if (!on || Thread.currentThread() != gameThread) return;
        int d = depth;
        if (d >= MAX_DEPTH) return;
        String mod = "?", where = "?";
        if (d > 0) {
            Object top = stFn[d - 1];
            Handler parent = top instanceof Handler z ? z : handlerFor(top, stLabel[d - 1]);
            if (parent != null) {
                mod = parent.mod;
                where = parent.where;
            }
        }
        String key = mod + "|" + name;
        Handler h = zones.get(key);
        if (h == null) {
            String file = where.lastIndexOf(':') > 0 ? where.substring(0, where.lastIndexOf(':')) : where;
            h = new Handler(key, LiveProfiler.clean(name), ZONE, file + ":" + LiveProfiler.clean(name), mod);
            zones.put(key, h);
            handlers.put(key, h);
            allHandlers.add(h);
        }
        stFn[d] = h;
        stLabel[d] = null;
        stNet[d] = null;
        stChild[d] = 0;
        stSpiked[d] = false;
        stErr[d] = false;
        if (allocs) {
            stAllocChild[d] = 0;
            stAlloc[d] = allocated();
        }
        depth = d + 1;
        stStart[d] = System.nanoTime();
    }

    static void zoneEnd() {
        if (!on || depth == 0 || Thread.currentThread() != gameThread || !(stFn[depth - 1] instanceof Handler)) return;
        pop(System.nanoTime(), false);
    }

    /** Lua ms per frame over the last 10 s per function (all labels it was called under), in one pass. */
    static IdentityHashMap<Object, Double> liveMsByPrototype() {
        IdentityHashMap<Object, Double> out = new IdentityHashMap<>();
        double frames = Math.max(1, liveFrames());
        for (Handler h : allHandlers) out.merge(h.prototype, h.liveNs() / 1e6 / frames, Double::sum);
        return out;
    }

    /** PE per handler with failed calls: mod, label, script, failed calls, ms spent in them, all calls. */
    static void errorTime(StringBuilder sb) {
        List<Handler> list = new ArrayList<>();
        for (Handler h : allHandlers) if (h.errCalls > 0 && !h.self) list.add(h);
        list.sort((a, b) -> Long.compare(b.errNs, a.errNs));
        for (int i = 0; i < Math.min(40, list.size()); i++) {
            Handler h = list.get(i);
            sb.append("PE\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                .append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t').append(h.errCalls).append('\t')
                .append(LiveProfiler.fmt(h.errNs / 1e6)).append('\t').append(Math.max(h.allCalls, h.errCalls)).append('\n');
        }
    }

    /** Lua ms per frame by mod since the last reset, and how many frames that covers; for the session history. */
    static Map<String, Double> sessionModMs() {
        HashMap<String, Double> out = new HashMap<>();
        if (allFrames <= 0) return out;
        for (Handler h : allHandlers) {
            if (h.self || h.allNs == 0 || h.kind == ZONE) continue;
            out.merge(h.mod, h.allNs / 1e6 / allFrames, Double::sum);
        }
        return out;
    }

    static long sessionFrames() {
        return allFrames;
    }

    /** One handler by its Scripts tab key (mod|script:function|label), or null. */
    static Handler handlerByKey(String key) {
        for (Handler h : allHandlers) {
            if (HandlerControl.keyOf(h.mod, h.where, h.label).equals(key)) return h;
        }
        return null;
    }

    static boolean loadingNow() {
        return loading;
    }

    /** One script path per mod, to find its folder (ProfilerHistory). */
    static Map<String, String> modWheres() {
        HashMap<String, String> out = new HashMap<>();
        for (Handler h : allHandlers) if (h.kind != ZONE) out.putIfAbsent(h.mod, h.where);
        return out;
    }

    // Offline tests
    static int stackDepth() {
        return depth;
    }

    private static void refresh() {
        boolean was = on;
        on = (framed && !paused) || loading;
        if (on && !was) {
            depth = 0;
            nextEvent = null;
            nextNet = null;
        }
    }

    static void reset() {
        for (Handler h : allHandlers) {
            h.allNs = h.allCalls = h.allBytes = h.allMax = 0;
            h.errNs = h.errCalls = 0;
            h.sec = null;
            h.secStamp = null;
        }
        allFrames = 0;
        spHead = spCount = 0;
        spTotalSeen = 0;
        Arrays.fill(spH, null);
        netIn.clear();
        netOut.clear();
        netPlayers.clear();
        netMods.clear();
        Arrays.fill(histStamp, 0);
        Arrays.fill(secFrameStamp, 0);
        Arrays.fill(costStamp, 0);
    }

    static void recordingStarted() {
        for (Handler h : allHandlers) {
            h.recNs = h.recCalls = h.recBytes = h.recSlowNs = h.recMax = 0;
        }
        recFrames = 0;
        recErrors = 0;
    }

    static void clearErrors() {
        synchronized (errors) {
            errors.clear();
            errorsSeen = 0;
            pendFirst = null;
            errorAlertEpoch++;
            errorAlertSeen = errorAlertAnnounced = 0;
        }
    }

    /** End of each measured frame (LiveProfiler.onFrame), after the frame's numbers were read. */
    static void endFrame(long nowNs, boolean slow, boolean recording) {
        gameThread = Thread.currentThread();
        int sec = (int) (nowNs / 1_000_000_000L);
        if (sec != curSec) secondPassed(sec);
        int fs = Math.floorMod(sec, 10);
        if (secFrameStamp[fs] != sec) {
            secFrameStamp[fs] = sec;
            secFrames[fs] = 0;
        }
        secFrames[fs]++;
        allFrames++;
        if (recording) recFrames++;
        int cs = fs;
        if (costStamp[cs] != sec) {
            costStamp[cs] = sec;
            costHist[cs] = 0;
        }
        costHist[cs] += frameEntries;
        frameEntries = 0;

        for (int i = 0, n = touched.size(); i < n; i++) {
            Handler h = touched.get(i);
            if (h.sec == null) {
                h.sec = new long[40];
                h.secStamp = new int[10];
            }
            if (h.secStamp[fs] != sec) {
                h.secStamp[fs] = sec;
                h.sec[fs] = h.sec[10 + fs] = h.sec[20 + fs] = h.sec[30 + fs] = 0;
            }
            h.sec[fs] += h.frameNs;
            h.sec[10 + fs] += h.frameCalls;
            h.sec[20 + fs] += h.frameBytes;
            h.sec[30 + fs] = Math.max(h.sec[30 + fs], h.frameMax);
            h.allNs += h.frameNs;
            h.allCalls += h.frameCalls;
            h.allBytes += h.frameBytes;
            if (!h.self) secByMod.merge(h.mod, h.frameNs, Long::sum);
            if (recording) {
                h.recNs += h.frameNs;
                h.recCalls += h.frameCalls;
                h.recBytes += h.frameBytes;
                if (slow) h.recSlowNs += h.frameNs;
            }
            h.frameNs = 0;
            h.frameCalls = 0;
            h.frameBytes = 0;
            h.frameMax = 0;
            h.touched = false;
        }
        touched.clear();
        frameTop = null;
        frameTopNs = 0;
        nextEvent = null;
        nextNet = null;
    }

    // Once a second: the per-mod history for the overview chart
    private static void secondPassed(int sec) {
        int prev = curSec;
        curSec = sec;
        if (prev < 0 || secByMod.isEmpty()) {
            secByMod.clear();
            return;
        }
        int slot = Math.floorMod(prev, HIST);
        int frames = Math.max(1, framesIn(prev));
        List<Map.Entry<String, Long>> list = new ArrayList<>(secByMod.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        int keep = Math.min(6, list.size());
        String[] names = new String[keep];
        float[] ms = new float[keep];
        double other = 0;
        for (int i = 0; i < list.size(); i++) {
            double v = list.get(i).getValue() / 1e6 / frames;
            if (i < keep) {
                names[i] = list.get(i).getKey();
                ms[i] = (float) v;
            } else {
                other += v;
            }
        }
        histMods[slot] = names;
        histMs[slot] = ms;
        histOther[slot] = (float) other;
        histStamp[slot] = prev;
        secByMod.clear();
    }

    private static int framesIn(int sec) {
        int s = Math.floorMod(sec, 10);
        return secFrameStamp[s] == sec ? secFrames[s] : 0;
    }

    static int liveFrames() {
        int n = 0;
        for (int i = 0; i < 10; i++) if (secFrameStamp[i] > curSec - 10) n += secFrames[i];
        return n;
    }

    /** Estimated cost of measuring, ms per frame over the last 10 s. */
    static double costMsPerFrame() {
        double perEntry = costSampled == 0 ? 0.0002 : costSampleNs / 1e6 / costSampled;
        // Enter does about as much as the timed part of exit
        perEntry *= 2;
        double e = 0;
        for (int i = 0; i < 10; i++) if (costStamp[i] > curSec - 10) e += costHist[i];
        int f = Math.max(1, liveFrames());
        return e * perEntry / f;
    }

    /** PZO's own Lua (this window and the overlay) in ms per frame over the last 10 s. */
    static double selfMsPerFrame() {
        long ns = 0;
        for (Handler h : allHandlers) if (h.self) ns += h.liveNs();
        return ns / 1e6 / Math.max(1, liveFrames());
    }

    static long errorCount() {
        synchronized (errors) {
            commitPending();
            return errorsSeen;
        }
    }

    static String errorAlertState() {
        synchronized (errors) {
            if (pendFirst != null && System.nanoTime() - pendAt >= 1_000_000_000L) commitPending();
            return errorAlertEpoch + "\t" + errors.size() + "\t" + errorAlertSeen + "\t" + errorAlertAnnounced;
        }
    }

    static Boolean markErrorAlerts(Object kind, Object epoch, Object count) {
        if (!(epoch instanceof Number e) || !(count instanceof Number n)) return Boolean.FALSE;
        synchronized (errors) {
            if (e.longValue() != errorAlertEpoch) return Boolean.FALSE;
            int value = Math.max(0, Math.min(errors.size(), n.intValue()));
            if ("seen".equals(kind)) errorAlertSeen = Math.max(errorAlertSeen, value);
            else if ("announced".equals(kind)) errorAlertAnnounced = Math.max(errorAlertAnnounced, value);
            else return Boolean.FALSE;
            return Boolean.TRUE;
        }
    }

    // Text for Lua (tab separated; LiveProfiler.dispatch)

    private static long ns(Handler h, boolean live) {
        return live ? h.liveNs() : h.allNs;
    }

    /** Lua ms per frame by mod, costliest first, for the overview. */
    static List<Object[]> modTotals(boolean live, int limit) {
        int frames = Math.max(1, live ? liveFrames() : (int) Math.min(Integer.MAX_VALUE, allFrames));
        HashMap<String, double[]> byMod = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.self) continue;
            long n = ns(h, live);
            if (n == 0) continue;
            byMod.computeIfAbsent(h.mod, k -> new double[1])[0] += n / 1e6 / frames;
        }
        List<Object[]> list = new ArrayList<>();
        for (Map.Entry<String, double[]> e : byMod.entrySet()) list.add(new Object[] {e.getKey(), e.getValue()[0]});
        list.sort((a, b) -> Double.compare((Double) b[1], (Double) a[1]));
        return list.size() > limit ? list.subList(0, limit) : list;
    }

    /** Overview: Lua ms per frame, measuring cost, window cost, history chart. */
    static void overview(StringBuilder sb) {
        int frames = Math.max(1, liveFrames());
        long luaNs = 0;
        for (Handler h : allHandlers) if (!h.self) luaNs += h.liveNs();
        List<Object[]> top = modTotals(true, 1);
        sb.append("O\t").append(LiveProfiler.fmt(luaNs / 1e6 / frames)).append('\t')
            .append(LiveProfiler.fmt(costMsPerFrame())).append('\t').append(LiveProfiler.fmt(selfMsPerFrame())).append('\t')
            .append(top.isEmpty() ? "" : LiveProfiler.clean((String) top.get(0)[0])).append('\t')
            .append(top.isEmpty() ? "0" : LiveProfiler.fmt((Double) top.get(0)[1])).append('\t')
            .append(paused ? 1 : 0).append('\t').append(allocs ? 1 : 0).append('\t').append(errorCount()).append('\t')
            .append(spCount).append('\t').append(overflow).append('\n');
        // Y: one line per second of the last 60, oldest first: seconds ago, other, then mod/ms pairs
        for (int ago = HIST; ago >= 1; ago--) {
            int s = curSec - ago;
            int slot = Math.floorMod(s, HIST);
            if (histStamp[slot] != s || histMods[slot] == null) continue;
            sb.append("Y\t").append(ago).append('\t').append(LiveProfiler.fmt(histOther[slot]));
            for (int i = 0; i < histMods[slot].length; i++) {
                sb.append('\t').append(LiveProfiler.clean(histMods[slot][i])).append('\t').append(LiveProfiler.fmt(histMs[slot][i]));
            }
            sb.append('\n');
        }
    }

    /** Mods: ms/frame, total ms, calls, slowest call, KB/frame, handler count. */
    static void mods(StringBuilder sb, boolean live) {
        int frames = Math.max(1, live ? liveFrames() : (int) Math.min(Integer.MAX_VALUE, allFrames));
        HashMap<String, long[]> byMod = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.self) continue;
            long n = ns(h, live);
            if (n == 0) continue;
            long[] a = byMod.computeIfAbsent(h.mod, k -> new long[5]);
            a[0] += n;
            a[1] += live ? h.liveCalls() : h.allCalls;
            a[2] = Math.max(a[2], live ? h.liveMax() : h.allMax);
            a[3] += live ? h.liveBytes() : h.allBytes;
            a[4]++;
        }
        long total = 0;
        for (long[] a : byMod.values()) total += a[0];
        sb.append("F\t").append(frames).append('\t').append(LiveProfiler.fmt(total / 1e6)).append('\n');
        for (Map.Entry<String, long[]> e : byMod.entrySet()) {
            long[] a = e.getValue();
            sb.append("M\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(a[0] / 1e6 / frames)).append('\t')
                .append(LiveProfiler.fmt(a[0] / 1e6)).append('\t').append(a[1]).append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\t')
                .append(LiveProfiler.fmt(a[3] / 1024.0 / frames)).append('\t').append(a[4]).append('\t')
                .append(LiveProfiler.fmt(total > 0 ? 100.0 * a[0] / total : 0)).append('\n');
        }
    }

    /**
     * Handlers: the top 300 by the chosen metric (total, frame, max, calls, kb). mod / label filter, "" = all.
     * H mod, label, kind, script, ms/frame, total ms, calls, avg ms, max ms, KB/frame, KB total
     */
    static void handlers(StringBuilder sb, boolean live, String sort, String mod, String label) {
        int frames = Math.max(1, live ? liveFrames() : (int) Math.min(Integer.MAX_VALUE, allFrames));
        List<Handler> list = new ArrayList<>();
        for (Handler h : allHandlers) {
            if (h.self || ns(h, live) == 0) continue;
            if (!mod.isEmpty() && !mod.equals(h.mod)) continue;
            // "kind=zone" lists one kind instead of one label
            if (label.startsWith("kind=")) {
                if (!label.equals("kind=" + KIND_NAMES[h.kind])) continue;
            } else if (!label.isEmpty() && !label.equals(h.label)) {
                continue;
            }
            list.add(h);
        }
        java.util.function.ToLongFunction<Handler> key = switch (sort) {
            case "max" -> h -> live ? h.liveMax() : h.allMax;
            case "calls" -> h -> live ? h.liveCalls() : h.allCalls;
            case "kb" -> h -> live ? h.liveBytes() : h.allBytes;
            default -> h -> ns(h, live);
        };
        list.sort((a, b) -> Long.compare(key.applyAsLong(b), key.applyAsLong(a)));
        sb.append("F\t").append(frames).append('\t').append(list.size()).append('\n');
        for (int i = 0; i < Math.min(300, list.size()); i++) {
            Handler h = list.get(i);
            long n = ns(h, live), calls = live ? h.liveCalls() : h.allCalls, bytes = live ? h.liveBytes() : h.allBytes;
            sb.append("H\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                .append(KIND_NAMES[h.kind]).append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t')
                .append(LiveProfiler.fmt(n / 1e6 / frames)).append('\t').append(LiveProfiler.fmt(n / 1e6)).append('\t').append(calls)
                .append('\t').append(LiveProfiler.fmt(calls > 0 ? n / 1e6 / calls : 0)).append('\t')
                .append(LiveProfiler.fmt((live ? h.liveMax() : h.allMax) / 1e6)).append('\t')
                .append(LiveProfiler.fmt(bytes / 1024.0 / frames)).append('\t').append(LiveProfiler.fmt(bytes / 1024.0)).append('\n');
        }
    }

    /** Events (and the other kinds of entry): E label, kind, ms/frame, total ms, calls, max ms, handlers. */
    static void events(StringBuilder sb, boolean live) {
        int frames = Math.max(1, live ? liveFrames() : (int) Math.min(Integer.MAX_VALUE, allFrames));
        HashMap<String, long[]> byLabel = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.self) continue;
            long n = ns(h, live);
            if (n == 0) continue;
            long[] a = byLabel.computeIfAbsent(h.label + '\t' + KIND_NAMES[h.kind], k -> new long[4]);
            a[0] += n;
            a[1] += live ? h.liveCalls() : h.allCalls;
            a[2] = Math.max(a[2], live ? h.liveMax() : h.allMax);
            a[3]++;
        }
        sb.append("F\t").append(frames).append('\n');
        for (Map.Entry<String, long[]> e : byLabel.entrySet()) {
            long[] a = e.getValue();
            sb.append("E\t").append(e.getKey()).append('\t')
                .append(LiveProfiler.fmt(a[0] / 1e6 / frames)).append('\t').append(LiveProfiler.fmt(a[0] / 1e6)).append('\t').append(a[1])
                .append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\t').append(a[3]).append('\n');
        }
    }

    /** Spikes, newest first: P seconds ago, mod, label, script, total ms, self ms. */
    static void spikes(StringBuilder sb) {
        long now = System.currentTimeMillis();
        sb.append("F\t").append(LiveProfiler.fmt(spikeNs / 1e6)).append('\t').append(spTotalSeen).append('\n');
        for (int i = 0; i < spCount; i++) {
            int idx = Math.floorMod(spHead - 1 - i, SPIKE_KEEP);
            Handler h = spH[idx];
            if (h == null) continue;
            sb.append("P\t").append((now - spAt[idx]) / 1000).append('\t').append(LiveProfiler.clean(h.mod)).append('\t')
                .append(LiveProfiler.clean(h.label)).append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t')
                .append(LiveProfiler.fmt(spTotal[idx] / 1e6)).append('\t').append(LiveProfiler.fmt(spSelf[idx] / 1e6)).append('\n');
        }
    }

    /** Errors: X count, mod, where, seconds since first, since last, while loading, first line, full text (\n as \r). */
    static void errors(StringBuilder sb) {
        long now = System.currentTimeMillis();
        synchronized (errors) {
            commitPending();
            sb.append("F\t").append(errors.size()).append('\t').append(errorsSeen).append('\n');
            List<LuaError> list = new ArrayList<>(errors.values());
            list.sort((a, b) -> Long.compare(b.lastAt, a.lastAt));
            for (LuaError e : list) {
                sb.append("X\t").append(e.count).append('\t').append(LiveProfiler.clean(e.mod)).append('\t').append(LiveProfiler.clean(e.label))
                    .append('\t').append((now - e.firstAt) / 1000).append('\t').append((now - e.lastAt) / 1000).append('\t')
                    .append(e.whileLoading ? 1 : 0).append('\t').append(LiveProfiler.clean(e.first)).append('\t')
                    .append(e.text.replace('\t', ' ').replace("\r", "").replace('\n', '\r')).append('\n');
            }
        }
    }

    /** Loading report: A phase, seconds, handler ms, file ms, done; per mod LM; top handlers LH. */
    static void loading(StringBuilder sb) {
        String phase = loading ? loadPhase : lastPhase;
        double secs = ((loading ? System.nanoTime() : loadEndNs) - loadStartNs) / 1e9;
        HashMap<String, long[]> byMod = new HashMap<>();
        long fileNs = 0, handlerNs = 0;
        List<Handler> list = new ArrayList<>();
        for (Handler h : allHandlers) {
            if (h.loadNs == 0 || h.self) continue;
            long[] a = byMod.computeIfAbsent(h.mod, k -> new long[5]);
            if (h.kind == FILE) {
                a[0] += h.loadNs;
                a[4]++;
                fileNs += h.loadNs;
            } else {
                a[1] += h.loadNs;
                handlerNs += h.loadNs;
            }
            a[2] += h.loadCalls;
            a[3] = Math.max(a[3], h.loadMax);
            list.add(h);
        }
        sb.append("A\t").append(phase.isEmpty() ? "none" : phase).append('\t').append(LiveProfiler.fmt(phase.isEmpty() ? 0 : secs)).append('\t')
            .append(LiveProfiler.fmt(handlerNs / 1e6)).append('\t').append(LiveProfiler.fmt(fileNs / 1e6)).append('\t')
            .append(loading ? 0 : (loadDone ? 1 : 0)).append('\t').append(LaunchOptimization.PROFILER_LOAD_REPORT.enabled() ? 1 : 0).append('\n');
        for (Map.Entry<String, long[]> e : byMod.entrySet()) {
            long[] a = e.getValue();
            sb.append("LM\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(a[0] / 1e6)).append('\t')
                .append(LiveProfiler.fmt(a[1] / 1e6)).append('\t').append(a[2]).append('\t').append(LiveProfiler.fmt(a[3] / 1e6))
                .append('\t').append(a[4]).append('\n');
        }
        list.sort((a, b) -> Long.compare(b.loadNs, a.loadNs));
        for (int i = 0; i < Math.min(60, list.size()); i++) {
            Handler h = list.get(i);
            sb.append("LH\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                .append(KIND_NAMES[h.kind]).append('\t').append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t')
                .append(LiveProfiler.fmt(h.loadNs / 1e6)).append('\t').append(h.loadCalls).append('\t')
                .append(LiveProfiler.fmt(h.loadMax / 1e6)).append('\n');
        }
    }

    /** Garbage producers by mod: G mod, KB/frame, total KB, handlers, calls. */
    static void allocations(StringBuilder sb, boolean live) {
        int frames = Math.max(1, live ? liveFrames() : (int) Math.min(Integer.MAX_VALUE, allFrames));
        HashMap<String, long[]> byMod = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.self) continue;
            long b = live ? h.liveBytes() : h.allBytes;
            if (b == 0) continue;
            long[] a = byMod.computeIfAbsent(h.mod, k -> new long[3]);
            a[0] += b;
            a[1]++;
            a[2] += live ? h.liveCalls() : h.allCalls;
        }
        for (Map.Entry<String, long[]> e : byMod.entrySet()) {
            long[] a = e.getValue();
            sb.append("G\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(a[0] / 1024.0 / frames)).append('\t')
                .append(LiveProfiler.fmt(a[0] / 1024.0)).append('\t').append(a[1]).append('\t').append(a[2]).append('\n');
        }
    }

    /** Network: N in|out, module, command, count, total ms, max ms. */
    static void net(StringBuilder sb) {
        for (Map.Entry<String, long[]> e : netIn.entrySet()) {
            long[] a = e.getValue();
            sb.append("N\tin\t").append(e.getKey()).append('\t').append(a[0]).append('\t').append(LiveProfiler.fmt(a[1] / 1e6)).append('\t')
                .append(LiveProfiler.fmt(a[2] / 1e6)).append('\n');
        }
        for (Map.Entry<String, long[]> e : netOut.entrySet()) {
            sb.append("N\tout\t").append(e.getKey()).append('\t').append(e.getValue()[0]).append("\t0\t0\n");
        }
        // NP by player, NM by mod: name, commands, ms, slowest ms
        for (Map.Entry<String, long[]> e : netPlayers.entrySet()) {
            long[] a = e.getValue();
            sb.append("NP\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(a[0]).append('\t').append(LiveProfiler.fmt(a[1] / 1e6))
                .append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\n');
        }
        for (Map.Entry<String, long[]> e : netMods.entrySet()) {
            long[] a = e.getValue();
            sb.append("NM\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(a[0]).append('\t').append(LiveProfiler.fmt(a[1] / 1e6))
                .append('\t').append(LiveProfiler.fmt(a[2] / 1e6)).append('\n');
        }
    }

    // Recording report rows

    /** M and H rows for the finished recording (same fields as before), then A rows: KB per frame by mod. */
    static void reportRows(StringBuilder sb, int frames, double slowFrameMs, int gameKept, int modKept) {
        int f = Math.max(1, frames);
        HashMap<String, double[]> byMod = new HashMap<>();
        HashMap<String, Handler> topOf = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.recNs == 0 || h.self) continue;
            double[] a = byMod.computeIfAbsent(h.mod, k -> new double[4]);
            a[0] += h.recNs;
            a[1] += h.recSlowNs;
            a[2] += h.recCalls;
            a[3] += h.recBytes;
            Handler t = topOf.get(h.mod);
            if (t == null || h.recNs > t.recNs) topOf.put(h.mod, h);
        }
        List<Map.Entry<String, double[]>> mods = new ArrayList<>(byMod.entrySet());
        mods.sort((a, b) -> Double.compare(b.getValue()[0], a.getValue()[0]));
        for (Map.Entry<String, double[]> e : mods) {
            double[] a = e.getValue();
            Handler t = topOf.get(e.getKey());
            sb.append("M\t").append(LiveProfiler.clean(e.getKey())).append('\t').append(LiveProfiler.fmt(a[0] / 1e6 / f)).append('\t')
                .append(LiveProfiler.fmt(slowFrameMs > 0 ? 100.0 * a[1] / 1e6 / slowFrameMs : 0)).append('\t').append((long) a[2]).append('\t')
                .append(LiveProfiler.clean(t == null ? "" : t.label + " " + LiveProfiler.shortWhere(t.where))).append('\t')
                .append(LiveProfiler.fmt(a[3] / 1024.0 / f)).append('\n');
        }
        HashMap<String, List<Handler>> handlersOf = new HashMap<>();
        for (Handler h : allHandlers) {
            if (h.recNs == 0 || h.self) continue;
            handlersOf.computeIfAbsent(h.mod, k -> new ArrayList<>()).add(h);
        }
        for (Map.Entry<String, double[]> e : mods) {
            List<Handler> list = handlersOf.get(e.getKey());
            if (list == null) continue;
            list.sort((a, b) -> Long.compare(b.recNs, a.recNs));
            int keep = Math.min(list.size(), "@game".equals(e.getKey()) ? gameKept : modKept);
            for (int i = 0; i < keep; i++) {
                Handler h = list.get(i);
                sb.append("H\t").append(LiveProfiler.clean(h.mod)).append('\t').append(LiveProfiler.clean(h.label)).append('\t')
                    .append(LiveProfiler.clean(LiveProfiler.scriptOf(h.where))).append('\t').append(LiveProfiler.fmt(h.recNs / 1e6 / f)).append('\t')
                    .append(LiveProfiler.fmt(slowFrameMs > 0 ? 100.0 * h.recSlowNs / 1e6 / slowFrameMs : 0)).append('\t').append(h.recCalls)
                    .append('\t').append(KIND_NAMES[h.kind]).append('\t').append(LiveProfiler.fmt(h.recMax / 1e6)).append('\t')
                    .append(LiveProfiler.fmt(h.recBytes / 1024.0 / f)).append('\n');
            }
        }
        sb.append("Q\t").append(recErrors).append('\t').append(allocs ? 1 : 0).append('\n');
    }
}
