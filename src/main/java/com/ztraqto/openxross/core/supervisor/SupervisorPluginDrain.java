package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.plugin.BatonWorkTracker;
import com.ztraqto.openxross.api.plugin.SupervisorStateParticipant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A frozen set of plugins during a prospective Supervisor generation switch. */
public final class SupervisorPluginDrain {
    public record Participant(String id, BatonWorkTracker tracker, SupervisorStateParticipant plugin) { }
    private enum Phase { OPEN, DRAINED, FAILED, UNSAFE, RELEASED }
    private final List<Participant> participants;
    private final List<Participant> started = new ArrayList<>();
    private final java.util.function.Consumer<SupervisorPluginDrain> release;
    private final java.util.function.Consumer<SupervisorPluginDrain> commit;
    private final ExecutorService hooks = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Supervisor-PluginHandoff");
        thread.setDaemon(true);
        return thread;
    });
    private Phase phase = Phase.OPEN;
    private boolean snapshotCompleted;

    public SupervisorPluginDrain(List<Participant> participants, java.util.function.Consumer<SupervisorPluginDrain> release,
                             java.util.function.Consumer<SupervisorPluginDrain> commit) {
        this.participants = List.copyOf(participants);
        this.release = java.util.Objects.requireNonNull(release);
        this.commit = java.util.Objects.requireNonNull(commit);
        var ids = new java.util.HashSet<String>();
        var trackers = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<BatonWorkTracker, Boolean>());
        var plugins = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<SupervisorStateParticipant, Boolean>());
        for (Participant item : this.participants) {
            if (item == null || item.id() == null || !item.id().matches("[a-z0-9][a-z0-9._-]{0,63}") ||
                    item.tracker() == null || item.plugin() == null || item.tracker().isAccepting() ||
                    !ids.add(item.id()) || !trackers.add(item.tracker()) || !plugins.add(item.plugin())) {
                throw new IllegalArgumentException("Supervisor plugin admissions must be closed before creating a drain");
            }
        }
    }

    /** Stop plugin producers and wait for admitted work, using one shared deadline. */
    public synchronized void drain(Duration timeout) throws Exception {
        require(Phase.OPEN);
        long deadline = deadline(timeout);
        try {
            for (Participant item : participants) {
                started.add(item);
                invoke(() -> { item.plugin().onBatonQuiesce(); return null; }, deadline);
            }
            for (Participant item : participants) {
                long remaining = remaining(deadline);
                if (remaining <= 0 || !item.tracker().awaitIdle(Duration.ofNanos(remaining))) {
                    throw new TimeoutException("Supervisor plugin work did not drain: " + item.id());
                }
            }
            verifyQuiescent();
            phase = Phase.DRAINED;
        } catch (Exception failure) {
            if (phase != Phase.UNSAFE) phase = Phase.FAILED;
            throw failure;
        } catch (Error failure) {
            phase = Phase.UNSAFE;
            hooks.shutdownNow();
            throw failure;
        }
    }

    /** Capture only after every participant has drained. State is never persisted here. */
    public synchronized byte[] snapshot(Duration timeout) throws Exception {
        require(Phase.DRAINED);
        verifyQuiescent();
        long deadline = deadline(timeout);
        Map<String, SupervisorStateParticipant> map = new TreeMap<>();
        for (Participant item : participants) map.put(item.id(), item.plugin());
        try {
            byte[] state = invoke(() -> SupervisorHandoff.capture(map), deadline);
            verifyQuiescent();
            snapshotCompleted = true;
            return state;
        }
        catch (Exception failure) {
            if (phase != Phase.UNSAFE) phase = Phase.FAILED;
            throw failure;
        } catch (Error failure) {
            phase = Phase.UNSAFE;
            hooks.shutdownNow();
            throw failure;
        }
    }

    /** Reopen admissions and restart producers after an aborted switch. */
    public synchronized void resume(Duration timeout) throws Exception {
        if (phase != Phase.OPEN && phase != Phase.DRAINED && phase != Phase.FAILED) {
            throw new IllegalStateException("Supervisor drain cannot be resumed in state " + phase);
        }
        long deadline = deadline(timeout);
        try {
            for (Participant item : participants) item.tracker().resume();
            for (Participant item : started) invoke(() -> { item.plugin().resumeSupervisorAfterAbort(); return null; }, deadline);
            phase = Phase.RELEASED;
            hooks.shutdown();
            release.accept(this);
        } catch (Exception | Error failure) {
            for (Participant item : participants) item.tracker().quiesce();
            phase = Phase.UNSAFE;
            hooks.shutdownNow();
            throw failure;
        }
    }

    /** Permanently retire the drained participants as part of Engine deactivation. */
    public synchronized void commitAndUnload() {
        require(Phase.DRAINED);
        if (!snapshotCompleted) throw new IllegalStateException("Supervisor state must be captured before committing the drain");
        verifyQuiescent();
        try {
            commit.accept(this);
            phase = Phase.RELEASED;
            hooks.shutdown();
        } catch (RuntimeException | Error failure) {
            phase = Phase.UNSAFE;
            hooks.shutdownNow();
            throw failure;
        }
    }

    private <T> T invoke(Callable<T> callback, long deadline) throws Exception {
        long time = remaining(deadline);
        if (time <= 0) throw new TimeoutException("Supervisor plugin handoff deadline expired");
        Future<T> future = hooks.submit(callback);
        try { return future.get(time, TimeUnit.NANOSECONDS); }
        catch (TimeoutException timeout) { phase = Phase.UNSAFE; future.cancel(true); hooks.shutdownNow(); throw timeout; }
        catch (InterruptedException interrupted) { phase = Phase.UNSAFE; future.cancel(true); hooks.shutdownNow(); Thread.currentThread().interrupt(); throw interrupted; }
        catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) { phase = Phase.UNSAFE; hooks.shutdownNow(); throw error; }
            throw new IllegalStateException("Supervisor plugin callback failed", cause);
        }
    }

    private static long deadline(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Supervisor plugin deadline must be greater than zero and at most five minutes");
        }
        return System.nanoTime() + timeout.toNanos();
    }
    private static long remaining(long deadline) { return deadline - System.nanoTime(); }
    private void require(Phase expected) { if (phase != expected) throw new IllegalStateException("Supervisor drain is not in state " + expected); }
    private void verifyQuiescent() {
        for (Participant item : participants) {
            if (!item.tracker().isQuiescent()) throw new IllegalStateException("Supervisor plugin is no longer quiescent: " + item.id());
        }
    }
}
