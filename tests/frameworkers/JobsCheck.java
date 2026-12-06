package com.pzoptimizer;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

public final class JobsCheck {
    public static void main(String[] args) throws Exception {
        // A hang is a failure too
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(120_000);
            } catch (InterruptedException e) {
                return;
            }
            Thread.getAllStackTraces().forEach((t, s) -> {
                System.out.println(t);
                for (var f : s) System.out.println("    " + f);
            });
            Runtime.getRuntime().halt(2);
        });
        watchdog.setDaemon(true);
        watchdog.start();

        everyIndexOnce();
        workersTakePart();
        order();
        failures();
        nested();
        background();
        interrupt();
        sleepAndWake();
        randomGraphs();
        System.out.println("Job system checks passed.");
        System.exit(0);
    }

    private static void everyIndexOnce() {
        for (int n = 0; n < 20_000; n++) {
            int count = n % 70;
            var seen = new AtomicIntegerArray(Math.max(1, count));
            require(FrameWorkers.run(count, seen::incrementAndGet) == null, "run");
            for (int i = 0; i < count; i++) require(seen.get(i) == 1, "index " + i + " of " + count + " ran " + seen.get(i) + " times");
        }
    }

    private static void workersTakePart() {
        Thread caller = Thread.currentThread();
        var worker = new CountDownLatch(1);
        require(FrameWorkers.run(8, i -> {
            if (Thread.currentThread() != caller) worker.countDown();
            else require(worker.await(5, TimeUnit.SECONDS), "no worker took an index");
        }) == null, "worker participation");
    }

    private static void order() {
        for (int n = 0; n < 5_000; n++) {
            int[] a = new int[64], b = new int[64];
            int[] sum = new int[1];
            var first = FrameWorkers.submit(64, i -> a[i] = i);
            var second = FrameWorkers.submit(64, i -> b[i] = a[63 - i] + 1, first);
            var last = FrameWorkers.submit(1, i -> { for (int v : b) sum[0] += v; }, first, second);
            require(last.join() == null && sum[0] == 63 * 32 + 64, "dependency order, sum " + sum[0]);
            require(FrameWorkers.submit(0, i -> {}, last).join() == null, "empty job after a finished one");
        }
    }

    private static void failures() {
        var ran = new AtomicInteger();
        var boom = new IllegalStateException("boom");
        var bad = FrameWorkers.submit(32, i -> {
            ran.incrementAndGet();
            if (i == 5) throw boom;
        });
        var skipped = FrameWorkers.submit(8, i -> ran.addAndGet(1000), bad);
        var skippedToo = FrameWorkers.background(8, i -> ran.addAndGet(1000), skipped);
        require(skippedToo.join() == boom && skipped.join() == boom && bad.join() == boom, "failure is passed on");
        require(ran.get() == 32, "the rest of a failed job runs and dependents don't: " + ran);
        require(FrameWorkers.submit(4, i -> ran.addAndGet(1000), bad).join() == boom && ran.get() == 32, "late dependent of a failed job");
        require(FrameWorkers.run(1, i -> { throw boom; }) == boom, "single index failure");
    }

    private static void nested() {
        var ran = new AtomicInteger();
        for (int n = 0; n < 2_000; n++) {
            require(FrameWorkers.run(16, i -> require(FrameWorkers.run(16, j -> ran.incrementAndGet()) == null, "inner")) == null, "outer");
        }
        require(ran.get() == 2_000 * 256, "nested jobs: " + ran);
    }

    private static void background() throws Exception {
        int limit = Math.max(1, FrameWorkers.workerCount() / 2);
        var running = new AtomicInteger();
        var most = new AtomicInteger();
        var job = FrameWorkers.background(limit * 20, i -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(2);
            running.decrementAndGet();
        });
        long worst = 0;
        while (!job.isDone()) {
            long t = System.nanoTime();
            require(FrameWorkers.run(32, i -> {}) == null, "frame work during background work");
            worst = Math.max(worst, System.nanoTime() - t);
        }
        require(job.join() == null && most.get() >= 1 && most.get() <= limit, "background concurrency " + most + " of " + limit);
        System.out.printf("Frame batch during background work: worst %.2f ms%n", worst / 1e6);
    }

    private static void interrupt() {
        Thread.currentThread().interrupt();
        require(FrameWorkers.run(4, i -> {
            long until = System.nanoTime() + 5_000_000;
            while (System.nanoTime() < until) Thread.onSpinWait();
        }) == null, "join while interrupted");
        require(Thread.interrupted(), "interrupt flag handed back");
    }

    // Long enough between batches for every worker to have gone to sleep, with no help from the caller
    private static void sleepAndWake() throws Exception {
        for (int n = 0; n < 300; n++) {
            Thread.sleep(n % 3);
            var job = FrameWorkers.submit(3, i -> {});
            long until = System.nanoTime() + 5_000_000_000L;
            while (!job.isDone()) {
                require(System.nanoTime() < until, "workers never woke for a submitted job");
                Thread.onSpinWait();
            }
        }
    }

    private static void randomGraphs() {
        Random r = new Random(42);
        for (int n = 0; n < 3_000; n++) {
            int size = 2 + r.nextInt(30);
            var jobs = new FrameWorkers.Job[size];
            var left = new AtomicIntegerArray(size);
            for (int j = 0; j < size; j++) {
                int[] deps = j == 0 ? new int[0] : r.ints(r.nextInt(4), 0, j).toArray();
                var after = new FrameWorkers.Job[deps.length];
                for (int d = 0; d < deps.length; d++) after[d] = jobs[deps[d]];
                int count = 1 + r.nextInt(12), self = j;
                left.set(j, count);
                FrameWorkers.Task task = i -> {
                    for (int d : deps) require(left.get(d) == 0, "ran before a job it depends on");
                    left.decrementAndGet(self);
                };
                jobs[j] = r.nextInt(4) == 0 ? FrameWorkers.background(count, task, after) : FrameWorkers.submit(count, task, after);
            }
            for (int k = size - 1; k >= 0; k--) require(jobs[k].join() == null, "graph job");
        }
    }

    static void require(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
