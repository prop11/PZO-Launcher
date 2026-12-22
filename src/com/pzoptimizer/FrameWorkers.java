package com.pzoptimizer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * PZO's job system. A job is a task run for every index 0..count-1, spread over the workers.
 *
 * run() is fork/join: the calling thread helps and gets control back once every index is done. submit() returns at once
 * and the caller joins later, so the game thread can carry on in the meantime. A job can wait for other jobs. Background
 * jobs only get workers that have no frame work to do, and never more than half of them.
 *
 * join() runs whatever the job still needs itself, so a task may start and join jobs of its own. A task must not join
 * the job it belongs to.
 *
 * If a task throws, the other indices still run and join() returns the first failure. Jobs that were waiting for it are
 * skipped and return the same failure. Workers spin for a few microseconds after their last task and then sleep.
 */
public final class FrameWorkers {

    /** Worker threads have their own scratch objects; PerThreadScratch hands those out instead of shared statics. */
    public static final class Worker extends Thread {
        final Object[] scratch = new Object[PerThreadScratch.MAX_SLOTS];
        final java.util.ArrayDeque<Object> matrices = new java.util.ArrayDeque<>();
        final AtomicBoolean parked = new AtomicBoolean();

        Worker(Runnable body, String name) {
            super(body, name);
            setDaemon(true);
        }
    }

    public interface Task {
        void run(int index) throws Throwable;
    }

    public static final class Job {
        private final Task task;
        private final int count;
        private final boolean background;
        private final AtomicInteger cursor = new AtomicInteger();
        private final AtomicInteger remaining;
        private final AtomicInteger blockers;
        private volatile Job[] after;
        private List<Job> dependents;
        private volatile boolean released, done;
        private volatile Throwable failure;

        private Job(Task task, int count, boolean background, Job[] after) {
            this.task = task;
            this.count = count;
            this.background = background;
            this.after = after;
            remaining = new AtomicInteger(count);
            blockers = new AtomicInteger(after.length + 1);
        }

        public boolean isDone() {
            return done;
        }

        private boolean hasWork() {
            return cursor.get() < count;
        }

        private boolean runNext() {
            if (!hasWork()) return false;
            int i = cursor.getAndIncrement();
            if (i >= count) return false;
            try {
                task.run(i);
            } catch (Throwable e) {
                fail(e);
            }
            if (remaining.decrementAndGet() == 0) complete();
            return true;
        }

        private synchronized void fail(Throwable e) {
            if (failure == null) failure = e;
        }

        // False once this job is done: the caller then has nothing to wait for
        private synchronized boolean addDependent(Job job) {
            if (done) return false;
            if (dependents == null) dependents = new ArrayList<>(2);
            dependents.add(job);
            return true;
        }

        private void unblock(Throwable upstream) {
            if (upstream != null) fail(upstream);
            if (blockers.decrementAndGet() != 0) return;
            after = null;
            if (failure != null || count == 0) {
                complete();
                return;
            }
            released = true;
            (background ? backgroundJobs : frameJobs).add(this);
            wake(background ? 1 : Math.min(count, 2));
        }

        private void complete() {
            List<Job> next;
            synchronized (this) {
                done = true;
                next = dependents;
                dependents = null;
                notifyAll();
            }
            if (next != null) {
                for (Job job : next) job.unblock(failure);
            }
        }

        /** Helps until every index is done; returns the first failure, or null. */
        public Throwable join() {
            Job[] upstream = after;
            if (upstream != null) {
                for (Job job : upstream) job.join();
            }
            long start = 0;
            boolean interrupted = false;
            while (!done) {
                if (released && runNext()) continue;
                long now = System.nanoTime();
                if (start == 0) start = now;
                if (now - start < SPIN_NS) {
                    Thread.onSpinWait();
                } else if (now - start < YIELD_NS) {
                    Thread.yield();
                } else {
                    interrupted |= napInterrupted();
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            return failure;
        }

        // Someone else is on a long task. The timeout is for the job being released while I'm in here.
        private synchronized boolean napInterrupted() {
            if (done) return false;
            try {
                wait(1);
                return false;
            } catch (InterruptedException e) {
                return true;
            }
        }
    }

    private static final int SPIN_NS = 50_000;
    private static final int YIELD_NS = 1_000_000;
    private static final Job[] NONE = new Job[0];

    private static final ConcurrentLinkedQueue<Job> frameJobs = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Job> backgroundJobs = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger backgroundRunning = new AtomicInteger();
    private static volatile Worker[] workers;

    static Worker[] workers() {
        return workers;
    }

    private FrameWorkers() {}

    // Counted in real cores, not hyperthreads. The game thread works on every batch too and the render thread
    // needs a core of its own, so on a normal CPU that's two fewer than CpuTopologyGovernor's count (which already
    // leaves those two out on a low-core CPU).
    public static int workerCount() {
        int cores = CpuTopologyGovernor.getOptimalWorkerCount();
        int n = PZONative.isLowCoreCpu() ? cores : cores - 2;
        return Math.max(1, Math.min(8, n));
    }

    private static synchronized void start() {
        if (workers != null) return;
        Worker[] started = new Worker[workerCount()];
        for (int i = 0; i < started.length; i++) {
            started[i] = new Worker(FrameWorkers::workerLoop, "PZO-FrameWorker-" + (i + 1));
        }
        workers = started;
        for (Worker w : started) w.start();
        PZOLogger.success("[FrameWorkers] " + started.length + " frame worker threads started");
    }

    /** Starts task(0..count-1) once the given jobs are done, without waiting. */
    public static Job submit(int count, Task task, Job... after) {
        return submit(count, task, false, after);
    }

    /** Like submit, but only on workers with no frame work to do. Keep each index short (a millisecond or two). */
    public static Job background(int count, Task task, Job... after) {
        return submit(count, task, true, after);
    }

    private static Job submit(int count, Task task, boolean background, Job[] after) {
        if (workers == null) start();
        Job job = new Job(task, Math.max(0, count), background, after.length == 0 ? NONE : after.clone());
        for (Job upstream : after) {
            if (!upstream.addDependent(job)) job.unblock(upstream.failure);
        }
        job.unblock(null);
        return job;
    }

    static Throwable run(ThreadingDiagnostics.Phase phase, int count, Task task) {
        return run(count, ThreadingDiagnostics.track(phase, task));
    }

    // Set by the slowdown check to see what the fork/join batches cost or save on this PC
    static volatile boolean callerOnly;

    /** Runs task(0..count-1) on the workers and the calling thread; returns the first failure, or null. */
    public static Throwable run(int count, Task task) {
        if (count <= 0) return null;
        if (callerOnly) {
            Throwable first = null;
            for (int i = 0; i < count; i++) {
                try {
                    task.run(i);
                } catch (Throwable e) {
                    if (first == null) first = e;
                }
            }
            return first;
        }
        if (count == 1) {
            try {
                task.run(0);
                return null;
            } catch (Throwable e) {
                return e;
            }
        }
        return submit(count, task, false, NONE).join();
    }

    // Each woken worker wakes the next, so the game thread only pays for the first two
    private static void wake(int n) {
        for (Worker w : workers) {
            if (n <= 0) return;
            if (w.parked.get() && w.parked.compareAndSet(true, false)) {
                LockSupport.unpark(w);
                n--;
            }
        }
    }

    private static Job next(ConcurrentLinkedQueue<Job> queue) {
        Job job;
        while ((job = queue.peek()) != null) {
            if (job.hasWork()) return job;
            queue.remove(job);
        }
        return null;
    }

    private static int backgroundLimit() {
        return Math.max(1, workers.length / 2);
    }

    private static boolean anyWork() {
        return next(frameJobs) != null || backgroundRunning.get() < backgroundLimit() && next(backgroundJobs) != null;
    }

    private static boolean work() {
        Job job = next(frameJobs);
        if (job != null) {
            if (job.count - job.cursor.get() > 1) wake(2);
            boolean ran = false;
            while (job.runNext()) ran = true;
            return ran;
        }
        if (next(backgroundJobs) == null) return false;
        if (backgroundRunning.incrementAndGet() > backgroundLimit()) {
            backgroundRunning.decrementAndGet();
            return false;
        }
        try {
            // One index at a time, so frame work gets this worker back in between
            job = next(backgroundJobs);
            if (job == null) return false;
            if (job.count - job.cursor.get() > 1) wake(1);
            return job.runNext();
        } finally {
            backgroundRunning.decrementAndGet();
        }
    }

    private static void workerLoop() {
        Worker self = (Worker) Thread.currentThread();
        while (true) {
            if (work()) continue;
            long spinUntil = System.nanoTime() + SPIN_NS;
            boolean found;
            while (!(found = anyWork()) && System.nanoTime() < spinUntil) Thread.onSpinWait();
            if (found) continue;
            // Parked first, then one more look: a job added in between either shows up here or wakes me
            self.parked.set(true);
            if (anyWork()) {
                self.parked.set(false);
                continue;
            }
            while (self.parked.get()) LockSupport.park(self);
        }
    }
}
