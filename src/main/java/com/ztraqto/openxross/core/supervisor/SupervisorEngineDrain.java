package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.shard.XrossShardWorkTracker;
import com.ztraqto.openxross.core.PluginManager;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Coordinates cooperating plugin and core-interaction drains for one stable topology. */
public final class SupervisorEngineDrain {
    private enum Phase { OPEN, DRAINED, FAILED, COMMITTED, RELEASED }
    private final SupervisorPluginDrain plugins;
    private final XrossShardWorkTracker work;
    private final XrossShardWorkTracker.SupervisorReservation reservation;
    private final Supplier<Set<Integer>> ownedShards;
    private final BooleanSupplier gatewayStopped;
    private final Set<Integer> initialShards;
    private Phase phase = Phase.OPEN;
    private boolean snapshotCompleted;

    private SupervisorEngineDrain(SupervisorPluginDrain plugins, XrossShardWorkTracker work, XrossShardWorkTracker.SupervisorReservation reservation,
                              Supplier<Set<Integer>> ownedShards, BooleanSupplier gatewayStopped, Set<Integer> initialShards) {
        this.plugins = plugins;
        this.work = work;
        this.reservation = reservation;
        this.ownedShards = ownedShards;
        this.gatewayStopped = gatewayStopped;
        this.initialShards = initialShards;
    }

    public static SupervisorEngineDrain open(PluginManager manager, XrossShardWorkTracker work, Supplier<Set<Integer>> ownedShards,
                                         BooleanSupplier gatewayStopped) throws Exception {
        java.util.Objects.requireNonNull(manager);
        java.util.Objects.requireNonNull(work);
        java.util.Objects.requireNonNull(ownedShards);
        java.util.Objects.requireNonNull(gatewayStopped);
        Set<Integer> initial = Set.copyOf(ownedShards.get());
        if (initial.isEmpty()) throw new IllegalStateException("Supervisor requires at least one connected shard");
        SupervisorPluginDrain plugins = manager.openSupervisorDrain();
        XrossShardWorkTracker.SupervisorReservation reservation = null;
        try {
            reservation = work.reserveForSupervisor(initial);
            if (reservation == null || !reservation.isExclusive() || !initial.equals(Set.copyOf(ownedShards.get()))) {
                throw new IllegalStateException("Shard ownership changed or another drain is active");
            }
            return new SupervisorEngineDrain(plugins, work, reservation, ownedShards, gatewayStopped, initial);
        } catch (Exception | Error failure) {
            boolean resumed = false;
            try { plugins.resume(Duration.ofSeconds(5)); resumed = true; }
            catch (Exception | Error rollback) { failure.addSuppressed(rollback); }
            if (resumed && reservation != null) reservation.close();
            throw failure;
        }
    }

    public synchronized void drain(Duration timeout) throws Exception {
        require(Phase.OPEN);
        long deadline = deadline(timeout);
        try {
            plugins.drain(remainingDuration(deadline));
            while (true) {
                verifyOwnership();
                boolean idle = initialShards.stream().allMatch(work::quiescent);
                if (idle) { phase = Phase.DRAINED; return; }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new TimeoutException("Supervisor shard work did not drain");
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            phase = Phase.FAILED;
            throw failure;
        } catch (Error failure) {
            phase = Phase.FAILED;
            throw failure;
        }
    }

    public synchronized byte[] snapshot(Duration timeout) throws Exception {
        require(Phase.DRAINED);
        verifyIdle();
        byte[] state = plugins.snapshot(timeout);
        try { verifyIdle(); }
        catch (RuntimeException failure) { java.util.Arrays.fill(state, (byte) 0); phase = Phase.FAILED; throw failure; }
        snapshotCompleted = true;
        return state;
    }

    public synchronized void resume(Duration timeout) throws Exception {
        if (phase != Phase.OPEN && phase != Phase.DRAINED && phase != Phase.FAILED) throw new IllegalStateException("Supervisor Engine drain cannot resume in state " + phase);
        plugins.resume(timeout);
        reservation.close();
        phase = Phase.RELEASED;
    }

    public synchronized void commitAndUnload() {
        require(Phase.DRAINED);
        if (!snapshotCompleted) throw new IllegalStateException("Supervisor state must be captured before deactivation");
        verifyIdle();
        plugins.commitAndUnload();
        phase = Phase.COMMITTED;
    }

    /** Admission remains closed until all original Gateway sessions have stopped. */
    public synchronized void releaseAfterGatewayShutdown() {
        require(Phase.COMMITTED);
        if (!gatewayStopped.getAsBoolean()) throw new IllegalStateException("Gateway sessions are still running");
        reservation.close();
        phase = Phase.RELEASED;
    }

    private void verifyOwnership() {
        if (!reservation.isExclusive() || !initialShards.equals(Set.copyOf(ownedShards.get()))) {
            throw new IllegalStateException("Shard ownership changed during Supervisor drain");
        }
    }
    private void verifyIdle() {
        verifyOwnership();
        if (!initialShards.stream().allMatch(work::quiescent)) throw new IllegalStateException("Shard work is no longer quiescent");
    }
    private static long deadline(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(5)) > 0) throw new IllegalArgumentException("Supervisor deadline must be greater than zero and at most five minutes");
        return System.nanoTime() + timeout.toNanos();
    }
    private static Duration remainingDuration(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException("Supervisor Engine drain deadline expired");
        return Duration.ofNanos(remaining);
    }
    private void require(Phase expected) { if (phase != expected) throw new IllegalStateException("Supervisor Engine drain is not in state " + expected); }
}
