package com.ztraqto.openxross.api.plugin;

import net.dv8tion.jda.api.requests.RestAction;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Carries an admitted operation through JDA callbacks and executor boundaries. @since 1.10.0 */
public final class BatonTasks {
    private BatonTasks() {}
    private record Context(BatonWorkTracker tracker, BatonWorkTracker.Ticket ticket) {}
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    public static Scope enter(BatonWorkTracker tracker) {
        Objects.requireNonNull(tracker, "tracker");
        Context previous = CURRENT.get();
        var ticket = previous != null && previous.tracker() == tracker
                ? previous.ticket().retain() : tracker.tryBegin();
        return ticket == null ? null : new Scope(previous, new Context(tracker, ticket));
    }

    public static final class Scope implements AutoCloseable {
        private final Context previous;
        private final Context context;
        private final Thread owner = Thread.currentThread();
        private boolean closed;
        private Scope(Context previous, Context context) {
            this.previous = previous; this.context = context; CURRENT.set(context);
        }
        @Override public void close() {
            if (owner != Thread.currentThread()) throw new IllegalStateException("Baton scope is thread confined");
            if (closed) return;
            if (CURRENT.get() != context) throw new IllegalStateException("Close Baton scopes in reverse order");
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            context.ticket().close();
        }
    }

    private static Context retainCurrent() {
        Context current = CURRENT.get();
        return current == null ? null : new Context(current.tracker(), current.ticket().retain());
    }

    private static void complete(Context context, Runnable callback) {
        if (context == null) { callback.run(); return; }
        try (var scope = new Scope(CURRENT.get(), context)) { callback.run(); }
    }

    /** Includes the callback and any nested queue/execute calls in the same admitted operation. */
    public static <T> void queue(RestAction<T> action, Consumer<? super T> success,
                                 Consumer<? super Throwable> failure) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(success, "success");
        Objects.requireNonNull(failure, "failure");
        Context context = retainCurrent();
        try {
            action.queue(value -> complete(context, () -> success.accept(value)),
                    error -> complete(context, () -> failure.accept(error)));
        } catch (RuntimeException | Error rejected) {
            if (context != null) context.ticket().close();
            throw rejected;
        }
    }

    public static <T> void queue(RestAction<T> action, Consumer<? super T> success) {
        queue(action, success, RestAction.getDefaultFailure());
    }
    public static <T> void queue(RestAction<T> action) {
        queue(action, ignored -> {}, RestAction.getDefaultFailure());
    }

    /** Retains admission before queueing, including while the executor has not started the task. */
    public static void execute(Executor executor, Runnable task) {
        Objects.requireNonNull(executor, "executor"); Objects.requireNonNull(task, "task");
        Context context = retainCurrent();
        try { executor.execute(() -> complete(context, task)); }
        catch (RuntimeException | Error rejected) {
            if (context != null) context.ticket().close();
            throw rejected;
        }
    }
}
