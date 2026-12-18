package com.ztraqto.openxross.core.command;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs setup diagnostics on a dedicated, bounded executor instead of the JVM-wide
 * {@code ForkJoinPool.commonPool()}.
 *
 * <ul>
 *   <li>At most {@code maxConcurrent} audits are admitted ({@link #tryAcquire()}).
 *       A permit is released exactly once: when the audit finishes (normally or
 *       exceptionally), when it is cancelled before it started, when the executor
 *       rejects it, or when the caller gives it back (for example because the
 *       Discord defer failed).</li>
 *   <li>An audit that runs longer than {@code timeout} is interrupted and the
 *       timeout callback runs once. A running audit keeps its permit until its
 *       thread actually leaves the task, so the concurrency cap is never exceeded
 *       by work that ignores interruption.</li>
 * </ul>
 */
final class BoundedAuditRunner {

    /** A single admission slot; {@link #release()} is idempotent. */
    static final class Permit {
        private final Semaphore slots;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(Semaphore slots) {
            this.slots = slots;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                slots.release();
            }
        }

        boolean isReleased() {
            return released.get();
        }
    }

    private final Semaphore slots;
    private final ExecutorService executor;
    private final ScheduledExecutorService timer;
    private final Duration timeout;

    BoundedAuditRunner(int maxConcurrent, Duration timeout, ExecutorService executor, ScheduledExecutorService timer) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent must be positive");
        this.slots = new Semaphore(maxConcurrent);
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.timer = Objects.requireNonNull(timer, "timer");
    }

    /** Production runner: {@code maxConcurrent} daemon worker threads and a bounded queue. */
    static BoundedAuditRunner create(String name, int maxConcurrent, Duration timeout) {
        int workers = Math.max(1, Math.min(4, maxConcurrent));
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                workers, workers, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(maxConcurrent),
                daemonThreads(name + "-worker"),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, daemonThreads(name + "-timeout"));
        timer.setRemoveOnCancelPolicy(true);
        return new BoundedAuditRunner(maxConcurrent, timeout, executor, timer);
    }

    private static ThreadFactory daemonThreads(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Returns a permit, or {@code null} when the concurrency cap is reached. */
    Permit tryAcquire() {
        return slots.tryAcquire() ? new Permit(slots) : null;
    }

    int availablePermits() {
        return slots.availablePermits();
    }

    Duration timeout() {
        return timeout;
    }

    /**
     * Executes {@code audit} under {@code permit}.
     *
     * @return {@code false} if the executor rejected the audit (the permit has
     *         already been released); {@code true} once it was scheduled
     */
    boolean execute(Permit permit, Runnable audit, Runnable onTimeout) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(audit, "audit");
        Objects.requireNonNull(onTimeout, "onTimeout");
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean finished = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> watchdog = new AtomicReference<>();
        Runnable task = () -> {
            started.set(true);
            try {
                audit.run();
            } finally {
                finished.set(true);
                permit.release();
                ScheduledFuture<?> pending = watchdog.get();
                if (pending != null) pending.cancel(false);
            }
        };
        Future<?> future;
        try {
            future = executor.submit(task);
        } catch (RejectedExecutionException rejected) {
            permit.release();
            return false;
        }
        try {
            watchdog.set(timer.schedule(() -> {
                if (finished.get()) return;
                // Interrupts a running audit. A queued audit that has not started is
                // removed and will never run (FutureTask semantics), so its permit is
                // released here; a running audit releases its own permit on exit.
                future.cancel(true);
                if (!started.get()) permit.release();
                onTimeout.run();
            }, timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (RejectedExecutionException timerRejected) {
            // Timer is shut down: the audit still runs and releases its own permit.
            return true;
        }
        if (finished.get()) watchdog.get().cancel(false);
        return true;
    }

    void shutdownNow() {
        executor.shutdownNow();
        timer.shutdownNow();
    }
}
