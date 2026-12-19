package com.pzoptimizer;

import java.util.concurrent.atomic.AtomicReference;

/* ThreadLocalFastPath hands each thread its own value: the game thread and the render thread from their slots, any
 * other thread through the ThreadLocal itself. */
final class FastPathProbe {
    private FastPathProbe() {}

    static void check() throws Exception {
        ThreadLocal<Object> local = ThreadLocal.withInitial(Object::new);
        require(Thread.currentThread().getName().equals("main"), "the probe expects to run on the JVM main thread");
        Object mine = ThreadLocalFastPath.depth(local);
        require(ThreadLocalFastPath.depth(local) == mine && mine == local.get(), "render thread value changed");
        var slot = ThreadLocalFastPath.class.getDeclaredField("renderDepth");
        slot.setAccessible(true);
        require(slot.get(null) != null, "render thread got no slot");
        for (String name : new String[] {"MainThread", "PZO-FrameWorker-1"}) {
            var seen = new AtomicReference<Object[]>();
            Thread t = new Thread(() -> seen.set(new Object[] {ThreadLocalFastPath.depth(local), ThreadLocalFastPath.depth(local), local.get(),
                ThreadLocalFastPath.profiler(local)}), name);
            t.start();
            t.join();
            Object[] v = seen.get();
            require(v[0] == v[1] && v[0] == v[2] && v[0] != mine && v[3] == v[2], name + " got another thread's value");
        }
        require(ThreadLocalFastPath.depth(local) == mine && ThreadLocalFastPath.profiler(local) == mine, "render thread value lost");
        System.out.println("PASS: per-thread fast lookups keep game, render and worker values apart, render thread cached");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
