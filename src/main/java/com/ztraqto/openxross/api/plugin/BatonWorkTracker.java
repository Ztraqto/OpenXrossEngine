package com.ztraqto.openxross.api.plugin;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** Admission/drain boundary for one plugin instance. Tickets cover async completion, not just submission. @since 1.10.0 */
public final class BatonWorkTracker {
    private boolean accepting = true;
    private boolean retired;
    private long active;

    /** Null means the instance is draining: do not start work. */
    public synchronized Ticket tryBegin() {
        if (!accepting || retired) return null;
        active++;
        return new Ticket();
    }
    public synchronized void quiesce() { accepting = false; }
    /** Only for an aborted swap before the old instance was unloaded. */
    public synchronized void resume() {
        if (retired) throw new IllegalStateException("Retired Baton instance cannot resume");
        accepting = true;
    }
    public synchronized void retire() { accepting = false; retired = true; }
    public synchronized boolean isAccepting() { return accepting && !retired; }
    public synchronized long activeCount() { return active; }

    /** True only while admission is closed and all admitted work has finished. */
    public synchronized boolean isQuiescent() { return !accepting && !retired && active == 0; }

    /** Admission happens before submission, so queued tasks are included in drain. */
    public boolean execute(Executor executor, Runnable work) {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(work, "work");
        try (var scope = BatonTasks.enter(this)) {
            if (scope == null) return false;
            BatonTasks.execute(executor, work);
            return true;
        }
    }

    /** Returns null during quiesce. The supplier must return the full asynchronous operation. */
    public <T> CompletionStage<T> track(Supplier<? extends CompletionStage<T>> operation) {
        Objects.requireNonNull(operation, "operation");
        Ticket ticket = tryBegin();
        if (ticket == null) return null;
        try {
            CompletionStage<T> stage = Objects.requireNonNull(operation.get(), "operation stage");
            return stage.whenComplete((value, failure) -> ticket.close());
        } catch (RuntimeException | Error failure) { ticket.close(); throw failure; }
    }

    /** Suitable for recurring timers: skipped once admission closes. */
    public Runnable guard(Runnable work) {
        Objects.requireNonNull(work, "work");
        return () -> { try (var scope = BatonTasks.enter(this)) { if (scope != null) work.run(); } };
    }

    /** Monotonic bounded wait. The caller must abort safely on interruption. */
    public synchronized boolean awaitIdle(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(5)) > 0)
            throw new IllegalArgumentException("Baton timeout must be between zero and five minutes");
        if (accepting) throw new IllegalStateException("Quiesce before awaiting idle");
        long remaining = timeout.toNanos(), started = System.nanoTime();
        while (active != 0) {
            if (remaining <= 0) return false;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
            remaining = timeout.toNanos() - (System.nanoTime() - started);
        }
        return true;
    }

    public final class Ticket implements AutoCloseable {
        private boolean closed;
        private Ticket() {}
        /** Extend already accepted work across an async boundary, even during drain. */
        public Ticket retain() {
            synchronized (BatonWorkTracker.this) {
                if (closed || retired) throw new IllegalStateException("Baton ticket is no longer live");
                active++;
                return new Ticket();
            }
        }
        @Override public void close() {
            synchronized (BatonWorkTracker.this) {
                if (closed) return;
                closed = true;
                active--;
                if (active == 0) BatonWorkTracker.this.notifyAll();
            }
        }
    }
}
