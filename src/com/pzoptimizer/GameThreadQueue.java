package com.pzoptimizer;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs work from PZO's background threads on the game thread. Kahlua tables and the Lua exposer aren't thread-safe, and
 * the game thread reads them constantly, so writing them from another thread can make a lookup fail for a moment ('no
 * such function "Vehicles.Init.Default"' when a vehicle spawns). Tasks run after each MainThread loop step from
 * EngineThreadGovernor's hook, which also ticks on the main menu. If the hook never got installed, a task runs on the
 * caller after NO_HOOK_FALLBACK_NS so nothing waits forever. Once it is installed a task always waits for it: the first
 * loop step only comes after every mod's Lua has loaded (minutes with a big modpack), and running Lua on another thread
 * meanwhile corrupts the load.
 */
public final class GameThreadQueue {

    private static final long NO_HOOK_FALLBACK_NS = 60_000_000_000L;

    private static final ConcurrentLinkedQueue<FutureTask<?>> tasks = new ConcurrentLinkedQueue<>();
    private static volatile long lastDrainNs;
    private static volatile boolean hookInstalled;

    private GameThreadQueue() {}

    static final String SERVER_PROPERTY = "pzo.server";

    /**
     * True in a server process, dedicated or hosted from the game. There's no MainThread loop there, so nothing ever
     * drains this queue, and Lua must only be touched from the game's own calls. Both launch paths set their property
     * before any PZO code runs, so this needs no game class.
     */
    static boolean onServer() {
        return System.getProperty(SERVER_PROPERTY) != null || System.getProperty(CoopServerLaunch.COOP_PROPERTY) != null;
    }

    /** Called by EngineThreadGovernor once its MainThread loop wrapper is in place. */
    public static void markHookInstalled() {
        hookInstalled = true;
    }

    // Game thread, after each MainThread loop step
    public static void drain() {
        lastDrainNs = System.nanoTime();
        FutureTask<?> t;
        while ((t = tasks.poll()) != null) t.run();
    }

    /** Runs the task on the game thread and returns the result; call it from a background thread. */
    public static <T> T runOnGameThread(Callable<T> task) throws Throwable {
        FutureTask<T> f = new FutureTask<>(task);
        tasks.add(f);
        long posted = System.nanoTime();
        while (true) {
            try {
                return f.get(250, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                throw e.getCause() != null ? e.getCause() : e;
            } catch (TimeoutException e) {
                long now = System.nanoTime(), last = lastDrainNs;
                boolean hookSilent = last == 0 ? now - posted > NO_HOOK_FALLBACK_NS : now - last > NO_HOOK_FALLBACK_NS;
                if (!hookInstalled && hookSilent && tasks.remove(f)) {
                    PZOLogger.warn("[GameThreadQueue] game thread hook not running; task runs on " + Thread.currentThread().getName());
                    f.run();
                }
            }
        }
    }
}
