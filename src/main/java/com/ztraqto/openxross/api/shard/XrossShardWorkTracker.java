package com.ztraqto.openxross.api.shard;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntPredicate;

/** Application-neutral admission and quiescence barrier for graceful shard handback. */
public final class XrossShardWorkTracker {
    private final Set<Integer> draining = new HashSet<>();
    private final Map<Integer, Object> supervisorReservations = new HashMap<>();
    private final Map<Integer, Integer> active = new HashMap<>();
    private final CopyOnWriteArrayList<IntPredicate> guards = new CopyOnWriteArrayList<>();

    /** Null means draining: do not start work. Retain the ticket until asynchronous work finishes. */
    public synchronized Ticket begin(int shard) {
        if (draining.contains(shard) || supervisorReservations.containsKey(shard)) return null;
        active.merge(shard, 1, Integer::sum);
        return new Ticket(shard);
    }
    /** Core interaction admission is closed only by a Supervisor reservation. */
    public synchronized Ticket beginSupervisorCore(int shard) {
        if (supervisorReservations.containsKey(shard)) return null;
        active.merge(shard, 1, Integer::sum);
        return new Ticket(shard);
    }
    public synchronized boolean isDraining(int shard) { return draining.contains(shard) || supervisorReservations.containsKey(shard); }
    public synchronized void drain(int shard) { draining.add(shard); }
    public synchronized void resume(int shard) { draining.remove(shard); }
    public void addGuard(IntPredicate guard) { guards.addIfAbsent(java.util.Objects.requireNonNull(guard)); }
    public void removeGuard(IntPredicate guard) { guards.remove(guard); }
    public boolean quiescent(int shard) {
        synchronized (this) { if ((!draining.contains(shard) && !supervisorReservations.containsKey(shard)) || active.getOrDefault(shard, 0) != 0) return false; }
        for (var guard : guards) {
            try { if (!guard.test(shard)) return false; }
            catch (RuntimeException unavailable) { return false; }
        }
        return true;
    }
    /** Atomically reserve shards without clearing a separate failover drain. */
    public synchronized SupervisorReservation reserveForSupervisor(java.util.Collection<Integer> shards) {
        java.util.Objects.requireNonNull(shards, "shards");
        Set<Integer> unique = new HashSet<>();
        for (Integer shard : shards) {
            if (shard == null || shard < 0 || !unique.add(shard)) throw new IllegalArgumentException("Invalid or duplicate shard ID");
            if (draining.contains(shard) || supervisorReservations.containsKey(shard)) return null;
        }
        if (unique.isEmpty()) throw new IllegalArgumentException("At least one shard is required");
        Object token = new Object();
        for (int shard : unique) supervisorReservations.put(shard, token);
        return new SupervisorReservation(token, Set.copyOf(unique));
    }

    public final class SupervisorReservation implements AutoCloseable {
        private final Object token;
        private final Set<Integer> shards;
        private boolean closed;
        private SupervisorReservation(Object token, Set<Integer> shards) { this.token = token; this.shards = shards; }
        public Set<Integer> shards() { return shards; }
        public boolean isExclusive() {
            synchronized (XrossShardWorkTracker.this) {
                if (closed) return false;
                for (int shard : shards) if (draining.contains(shard) || supervisorReservations.get(shard) != token) return false;
                return true;
            }
        }
        @Override public void close() {
            synchronized (XrossShardWorkTracker.this) {
                if (closed) return;
                closed = true;
                for (int shard : shards) supervisorReservations.remove(shard, token);
            }
        }
    }

    public final class Ticket implements AutoCloseable {
        private final int shard;
        private boolean closed;
        private Ticket(int shard) { this.shard = shard; }
        @Override public void close() {
            synchronized (XrossShardWorkTracker.this) {
                if (!closed) { closed = true; active.computeIfPresent(shard, (id, n) -> n <= 1 ? null : n - 1); }
            }
        }
    }
}
