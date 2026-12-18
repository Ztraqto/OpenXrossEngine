package com.ztraqto.openxross.runtime.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.database.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

/** Lease-fenced STATIC recovery and graceful vShard handback. Does not change TOTAL_SHARDS. */
public final class XrossShardFailover implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(XrossShardFailover.class);
    private final XrossDbClient client;
    private final ObjectMapper json = new ObjectMapper();
    private final String collection, nodeId, applicationId, instanceId = UUID.randomUUID().toString();
    private final int total, heartbeat, capacity;
    private final long leaseMillis, safeMillis;
    private int leaseRenewalSeconds;
    private final Map<Integer, Long> renewAfter = new ConcurrentHashMap<>();
    private final Set<Integer> preferred;
    private final Clock clock;
    private final LongSupplier nanos;
    private final Consumer<Set<Integer>> apply;
    private volatile boolean eligible;
    private volatile int permittedCapacity;
    private final BooleanSupplier headroom;
    private final Object gate = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private Map<Integer, Long> deadlines = new TreeMap<>();
    private long epoch;
    private final Set<Integer> quarantined = new HashSet<>();
    private final Map<Integer, Long> sessionEpochs = new HashMap<>();
    private final Map<Integer, Long> quietSince = new HashMap<>();
    private final Set<Integer> plannedReturns = new HashSet<>();
    // Home assignments are immutable inside a fixed layout/generation. Return
    // requests are mutable and only cached as a hint that this instance wrote one.
    private final Set<Integer> verifiedHomes = new HashSet<>();
    private final Set<Integer> announcedReturns = new HashSet<>();
    /** Revision and leaseUntil of THIS instance's last committed lease write per shard.
     * A CAS on that exact revision proves nobody wrote the row since, so a steady
     * home-shard renewal needs no ownership read. Any doubt clears the entry. */
    private final Map<Integer, XrossDbRecord> committedLeases = new ConcurrentHashMap<>();
    /** Rollback switch: -Dopenxross.failover.readBeforeRenew=true restores read+CAS on every renewal. */
    private final boolean readBeforeRenew = Boolean.getBoolean("openxross.failover.readBeforeRenew");
    private com.ztraqto.openxross.api.shard.XrossShardWorkTracker work = new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
    private IntPredicate stopped = id -> true;
    public void configureHandback(com.ztraqto.openxross.api.shard.XrossShardWorkTracker work, IntPredicate stopped) {
        this.work = Objects.requireNonNull(work); this.stopped = Objects.requireNonNull(stopped);
    }
    public Set<Integer> virtualShardIds() {
        var ids = new HashSet<>(ownedShardIds()); ids.removeAll(preferred); return Set.copyOf(ids);
    }
    public long sessionEpoch(int shard) { synchronized (gate) { return sessionEpochs.getOrDefault(shard, 0L); } }
    public boolean permits(int shard, long sessionEpoch) { synchronized (gate) { return permits(shard) && sessionEpoch(shard) == sessionEpoch; } }
    private final Map<Integer, Long> unhealthySince = new HashMap<>();
    private final Set<Integer> connectedOnce = new HashSet<>();
    private IntPredicate healthy = id -> true;
    private long startupGraceNanos = TimeUnit.SECONDS.toNanos(120), reconnectGraceNanos = TimeUnit.SECONDS.toNanos(25);
    public void monitorHealth(IntPredicate healthy, int startupSeconds, int reconnectSeconds) {
        this.healthy = Objects.requireNonNull(healthy);
        startupGraceNanos = TimeUnit.SECONDS.toNanos(startupSeconds);
        reconnectGraceNanos = TimeUnit.SECONDS.toNanos(reconnectSeconds);
    }
    private ScheduledExecutorService coordinator, watchdog;
    private Runnable statusPublisher = () -> {};
    public void publishStatusWith(Runnable publisher) { statusPublisher = Objects.requireNonNull(publisher); }
    private java.nio.file.Path policyFile;

    public void usePolicyFile(java.nio.file.Path file) { this.policyFile = file; }

    private void reloadPolicy() {
        if (policyFile == null) return;
        try {
            var policy = json.readTree(java.nio.file.Files.readAllBytes(policyFile));
            long expiry = policy.path("expiresAt").asLong();
            if (!policy.path("enabled").isBoolean() || !policy.path("maxShards").isIntegralNumber()
                    || expiry <= clock.millis() || expiry > clock.millis() + 60_000) {
                eligible = false; return;
            }
            configureTakeover(policy.path("enabled").asBoolean(), policy.path("maxShards").asInt());
        } catch (Exception unavailable) { eligible = false; }
    }

    public XrossShardFailover(XrossDbClient client, String clusterId, String nodeId, String token,
            int total, Set<Integer> preferred, int heartbeat, int leaseSeconds, int capacity,
            boolean eligible, BooleanSupplier headroom, Consumer<Set<Integer>> apply) {
        this(client, clusterId, nodeId, XrossStaticShardLeaseManager.applicationId(token), total, preferred,
                heartbeat, leaseSeconds, capacity, eligible, headroom, apply, Clock.systemUTC(), System::nanoTime);
    }

    XrossShardFailover(XrossDbClient client, String clusterId, String nodeId, String applicationId,
            int total, Set<Integer> preferred, int heartbeat, int leaseSeconds, int capacity,
            boolean eligible, BooleanSupplier headroom, Consumer<Set<Integer>> apply, Clock clock, LongSupplier nanos) {
        this.client = Objects.requireNonNull(client);
        if (!clusterId.matches("[A-Za-z0-9._:-]{1,96}") || !nodeId.matches("[A-Za-z0-9._:-]{1,96}"))
            throw new IllegalArgumentException("Invalid failover identity.");
        if (total < 1 || heartbeat < 1 || leaseSeconds <= heartbeat * 3 || capacity < 0
                || preferred.stream().anyMatch(id -> id < 0 || id >= total))
            throw new IllegalArgumentException("Invalid failover capacity or timing.");
        this.collection = clusterId + "--static-shard-leases";
        this.nodeId = nodeId; this.applicationId = applicationId; this.total = total;
        this.preferred = Set.copyOf(preferred); this.heartbeat = heartbeat;
        this.leaseRenewalSeconds = heartbeat;
        this.leaseMillis = leaseSeconds * 1000L;
        // Fence locally well before the shared lease expires. Assumes bounded host clock skew.
        this.safeMillis = leaseMillis - heartbeat * 2000L;
        this.capacity = capacity == 0 ? total : capacity;
        this.permittedCapacity = this.capacity;
        this.eligible = eligible; this.headroom = Objects.requireNonNull(headroom);
        if (this.capacity < preferred.size() || eligible && capacity == 0)
            throw new IllegalArgumentException("Takeover capacity must be explicit and cover the original assignment.");
        this.apply = Objects.requireNonNull(apply); this.clock = clock; this.nanos = nanos;
    }

    /** Set before start; coordination polling remains independent from lease writes. */
    public void configureLeaseRenewal(int seconds) {
        if (coordinator != null || seconds < heartbeat || leaseMillis <= seconds * 3000L)
            throw new IllegalArgumentException("Lease renewal requires interval >= heartbeat and lease > 3 intervals, before start.");
        leaseRenewalSeconds = seconds;
    }

    public void initializeLayout() {
        XrossDbKey key = new XrossDbKey("xross-cluster", collection, applicationId + ":layout");
        for (int i = 0; i < 8; i++) {
            var stored = client.read(key);
            if (stored.isPresent() && (!applicationId.equals(stored.get().payload().path("botApplicationId").asText())
                    || stored.get().payload().path("totalShards").asInt() != total))
                throw new IllegalStateException("Failover cannot change the shard total of an existing layout.");
            var layout = json.createObjectNode().put("botApplicationId", applicationId).put("totalShards", total)
                    .put("failoverEnabled", true).put("protocol", 2);
            if (stored.isPresent() && stored.get().payload().equals(layout)) return;
            try { client.write(key, layout, stored.map(XrossDbRecord::revision).orElse(0L)); return; }
            catch (XrossDbConflictException conflict) { if (i == 7) throw conflict; }
        }
    }

    /** Start only after the runtime is ready; the independent watchdog never performs DB I/O. */
    public void start() {
        if (coordinator != null || closed.get()) throw new IllegalStateException("Failover already started or closed.");
        watchdog = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "xross-failover-watchdog"));
        // build(false) may leave every JDA shard disconnected, including standby nodes.
        // Keep the process alive until close(), even before the first leased session starts.
        coordinator = Executors.newSingleThreadScheduledExecutor(r -> {
            var thread = new Thread(r, "xross-failover-coordinator");
            thread.setDaemon(false);
            return thread;
        });
        watchdog.scheduleWithFixedDelay(this::expireSafely, 0, 200, TimeUnit.MILLISECONDS);
        coordinator.scheduleWithFixedDelay(this::tickSafely, 0, heartbeat, TimeUnit.SECONDS);
    }

    private static Thread daemon(Runnable r, String name) { var t = new Thread(r, name); t.setDaemon(true); return t; }

    public Set<Integer> ownedShardIds() {
        synchronized (gate) { return Set.copyOf(deadlines.keySet()); }
    }

    public boolean permits(int shard) {
        synchronized (gate) {
            return !closed.get() && deadlines.containsKey(shard) && nanos.getAsLong() < deadlines.get(shard);
        }
    }

    /** A shared six-second IDENTIFY gate serializes starts across hosts, including same-bucket shards. */
    public boolean reserveIdentify(int shard) {
        if (!permits(shard)) return false;
        var key = new XrossDbKey("xross-cluster", collection, applicationId + ":identify");
        var stored = client.read(key);
        long now = clock.millis();
        if (stored.isPresent() && stored.get().payload().path("nextAt").asLong() > now) return false;
        try {
            client.write(key, json.createObjectNode().put("nextAt", now + 6000), stored.map(XrossDbRecord::revision).orElse(0L));
            return permits(shard);
        } catch (XrossDbConflictException race) { return false; }
    }

    /** Runs on the existing coordinator so console requests cannot race periodic CAS writes. */
    public CompletableFuture<Set<Integer>> requestLeaseRenewal() {
        var result = new CompletableFuture<Set<Integer>>();
        var executor = coordinator;
        if (closed.get() || executor == null) {
            result.completeExceptionally(new IllegalStateException("Shard coordinator is not running."));
            return result;
        }
        try {
            executor.execute(() -> {
                try { result.complete(renewOwnedLeases()); }
                catch (RuntimeException failure) { result.completeExceptionally(failure); }
            });
        } catch (RejectedExecutionException stopped) { result.completeExceptionally(stopped); }
        return result;
    }

    /** Renews existing healthy ownership only; never acquires, revives or cancels a handback. */
    Set<Integer> renewOwnedLeases() {
        if (closed.get()) throw new IllegalStateException("Shard coordinator is closed.");
        expire();
        var renewed = new TreeSet<Integer>();
        long token;
        synchronized (gate) { token = epoch; }
        for (int shard : new TreeSet<>(ownedShardIds())) {
            if (!permits(shard) || !healthy.test(shard) || work.isDraining(shard)) continue;
            long started = nanos.getAsLong();
            committedLeases.remove(shard);
            var row = client.read(key(shard));
            if (row.isEmpty() || !identity(row.get(), shard)
                    || !instanceId.equals(row.get().payload().path("instanceId").asText())
                    || row.get().payload().path("leaseUntil").asLong() <= clock.millis()) {
                drop(shard);
                continue;
            }
            try {
                remember(shard, client.write(key(shard), lease(shard), row.get().revision()));
                publishRenewal(shard, started + TimeUnit.MILLISECONDS.toNanos(safeMillis), token);
                if (permits(shard)) renewed.add(shard);
            } catch (XrossDbConflictException lost) { drop(shard); }
        }
        LOG.info("Manual shard lease renewal on node {}: {}.", nodeId, renewed);
        return Set.copyOf(renewed);
    }

    private void tickSafely() {
        try { tick(); }
        catch (RuntimeException failure) { LOG.warn("Shard failover coordination unavailable; local watchdog remains active.", failure); }
        finally {
            try { statusPublisher.run(); } catch (RuntimeException failure) { LOG.warn("Local shard status publication failed.", failure); }
        }
    }

    /** Package-visible for deterministic failure, recovery and racing-owner tests. */
    void tick() {
        if (closed.get()) return;
        reloadPolicy();
        expire();
        announceReturnReadiness();
        for (int shard : Set.copyOf(plannedReturns)) {
            if (stopped.test(shard) && completeReturnReservation(shard)) {
                synchronized (gate) { quarantined.remove(shard); }
                plannedReturns.remove(shard);
                work.resume(shard);
            }
        }
        Map<Integer, Long> next;
        long token;
        synchronized (gate) { token = epoch; next = new TreeMap<>(deadlines); }
        // Renew held shards first. A read/CAS race must not renew a foreign incarnation.
        for (int shard : List.copyOf(next.keySet())) {
            long started = nanos.getAsLong();
            if (healthy.test(shard)) {
                unhealthySince.remove(shard); connectedOnce.add(shard);
            } else {
                long since = unhealthySince.computeIfAbsent(shard, id -> started);
                long grace = connectedOnce.contains(shard) ? reconnectGraceNanos : startupGraceNanos;
                if (started - since >= grace) { drop(shard); next.remove(shard); continue; }
            }
            boolean renewalDue = started >= renewAfter.getOrDefault(shard, Long.MIN_VALUE);
            if (preferred.contains(shard) && !renewalDue) continue;
            if (renewalDue && renewChained(shard, started, token)) continue;
            var row = client.read(key(shard));
            if (row.isEmpty() || !identity(row.get(), shard)
                    || !instanceId.equals(row.get().payload().path("instanceId").asText())
                    || row.get().payload().path("leaseUntil").asLong() <= clock.millis()) {
                drop(shard); next.remove(shard); continue;
            }
            try {
                if (!preferred.contains(shard) && returnVirtualShard(shard, row.get())) { next.remove(shard); continue; }
                if (!renewalDue) continue;
                remember(shard, client.write(key(shard), lease(shard), row.get().revision()));
                publishRenewal(shard, started + TimeUnit.MILLISECONDS.toNanos(safeMillis), token);
            } catch (XrossDbConflictException lost) { drop(shard); next.remove(shard); }
        }
        // A recovered node never steals a live lease. Preferred IDs are attempted first.
        var candidates = new LinkedHashSet<Integer>(new TreeSet<>(preferred));
        for (int id = 0; id < total; id++) candidates.add(id);
        for (int shard : candidates) {
            synchronized (gate) {
                if (closed.get() || epoch != token || deadlines.size() >= permittedCapacity) return;
                if (deadlines.containsKey(shard)) continue;
                if (quarantined.contains(shard)) continue;
                if (!preferred.contains(shard) && (!eligible || !headroom.getAsBoolean())) continue;
            }
            long started = nanos.getAsLong();
            var row = client.read(key(shard));
            if (row.isPresent() && (!identity(row.get(), shard)
                    || row.get().payload().path("leaseUntil").asLong() > clock.millis())) continue;
            if (row.isPresent() && row.get().payload().path("returnReservationUntil").asLong() > clock.millis()
                    && !instanceId.equals(row.get().payload().path("returnInstanceId").asText())) continue;
            if (preferred.contains(shard) && row.isPresent() && row.get().payload().path("virtual").asBoolean()
                    && !headroom.getAsBoolean()) continue;
            XrossDbRecord claimed;
            try {
                claimed = client.write(key(shard), lease(shard), row.map(XrossDbRecord::revision).orElse(0L));
            } catch (XrossDbConflictException race) { continue; }
            synchronized (gate) {
                long deadline = started + TimeUnit.MILLISECONDS.toNanos(safeMillis);
                if (closed.get() || epoch != token || nanos.getAsLong() >= deadline) return;
                deadlines.put(shard, deadline);
                remember(shard, claimed);
                sessionEpochs.merge(shard, 1L, Long::sum);
                work.resume(shard);
                try { apply.accept(Set.copyOf(deadlines.keySet())); }
                catch (RuntimeException failure) {
                    deadlines.remove(shard); apply.accept(Set.copyOf(deadlines.keySet())); throw failure;
                }
                LOG.info("{} {} started live on node {} (totalShards={}).", preferred.contains(shard) ? "Shard" : "vShard", shard, nodeId, total);
            }
        }
    }

    /** Capacity reductions affect future takeovers; already running shards stay fenced and renewed. */
    public void configureTakeover(boolean eligible, int maximum) {
        if (maximum < preferred.size() || maximum < 1 || maximum > capacity)
            throw new IllegalArgumentException("Takeover policy exceeds the local capacity ceiling.");
        this.permittedCapacity = maximum; this.eligible = eligible;
    }

    private void publishRenewal(int shard, long deadline, long token) {
        synchronized (gate) {
            if (!closed.get() && epoch == token && deadlines.containsKey(shard) && nanos.getAsLong() < deadline)
                deadlines.put(shard, deadline);
        }
    }

    /**
     * Steady home-shard renewal without an ownership read. The CAS targets the
     * revision returned by this instance's own last committed write, so success
     * proves the row still holds this instance's unexpired claim (identity,
     * instanceId and leaseUntil were all written by us and nobody wrote since).
     * vShards keep the read path because they must observe return requests.
     * Any conflict falls back to the verified read path in the same heartbeat.
     */
    private boolean renewChained(int shard, long started, long token) {
        if (readBeforeRenew || !preferred.contains(shard)) return false;
        var last = committedLeases.remove(shard);
        if (last == null || !identity(last, shard)
                || !instanceId.equals(last.payload().path("instanceId").asText())
                || last.payload().path("leaseUntil").asLong() <= clock.millis()) return false;
        try {
            // A non-conflict failure propagates as before; the entry is already
            // cleared, so the next heartbeat re-reads before writing.
            remember(shard, client.write(key(shard), lease(shard), last.revision()));
        } catch (XrossDbConflictException changed) {
            return false;
        }
        publishRenewal(shard, started + TimeUnit.MILLISECONDS.toNanos(safeMillis), token);
        return true;
    }

    private void remember(int shard, XrossDbRecord written) {
        if (written != null && !closed.get()) {
            committedLeases.put(shard, written);
            renewAfter.put(shard, nanos.getAsLong() + TimeUnit.SECONDS.toNanos(leaseRenewalSeconds));
        }
    }

    private void drop(int shard) {
        committedLeases.remove(shard);
        renewAfter.remove(shard);
        synchronized (gate) {
            if (deadlines.remove(shard) != null) { quarantined.add(shard); epoch++; apply.accept(Set.copyOf(deadlines.keySet())); }
        }
    }

    private void expireSafely() {
        try { expire(); } catch (RuntimeException failure) { LOG.error("Failed to fence expired Discord shards.", failure); }
    }

    void expire() {
        synchronized (gate) {
            if (closed.get()) return;
            long now = nanos.getAsLong();
            if (deadlines.entrySet().removeIf(e -> {
                if (now < e.getValue()) return false;
                quarantined.add(e.getKey()); committedLeases.remove(e.getKey()); return true;
            })) {
                epoch++;
                apply.accept(Set.copyOf(deadlines.keySet()));
                LOG.warn("Expired local shard ownership fenced on node {}.", nodeId);
            }
        }
    }

    private boolean identity(XrossDbRecord row, int shard) {
        var p = row.payload();
        return applicationId.equals(p.path("botApplicationId").asText()) && p.path("totalShards").asInt(-1) == total
                && p.path("shardId").asInt(-1) == shard;
    }

    private com.fasterxml.jackson.databind.JsonNode lease(int shard) {
        long now = clock.millis();
        return json.createObjectNode().put("botApplicationId", applicationId).put("totalShards", total)
                .put("shardId", shard).put("nodeId", nodeId).put("instanceId", instanceId)
                .put("virtual", !preferred.contains(shard))
                .put("draining", work.isDraining(shard))
                .put("acquiredAt", now).put("leaseUntil", now + leaseMillis);
    }

    /** Home registration prevents another node's arbitrary readiness request from draining a vShard. */
    private void announceReturnReadiness() {
        for (int shard : preferred) {
            if (!verifiedHomes.contains(shard)) {
                var homeKey = auxiliaryKey("home", shard);
                var home = client.read(homeKey);
                if (home.isEmpty()) {
                    try { client.write(homeKey, json.createObjectNode().put("nodeId", nodeId), 0L); }
                    catch (XrossDbConflictException raced) { continue; }
                } else if (!nodeId.equals(home.get().payload().path("nodeId").asText())) {
                    throw new IllegalStateException("Preferred shard belongs to another home node.");
                }
                verifiedHomes.add(shard);
            }
            if (permits(shard) || quarantined.contains(shard) || !headroom.getAsBoolean()) {
                if (!announcedReturns.contains(shard)) continue;
                var requestKey = auxiliaryKey("return", shard);
                var prior = client.read(requestKey);
                if (prior.isPresent() && instanceId.equals(prior.get().payload().path("instanceId").asText())
                        && prior.get().payload().path("expiresAt").asLong() > clock.millis()) {
                    var value = prior.get().payload().deepCopy();
                    ((com.fasterxml.jackson.databind.node.ObjectNode)value).put("expiresAt", 0);
                    try { client.write(requestKey,value,prior.get().revision()); announcedReturns.remove(shard); }
                    catch (XrossDbConflictException raced) { /* retry cancellation on the next heartbeat */ }
                } else {
                    announcedReturns.remove(shard);
                }
                continue;
            }
            var owner = client.read(key(shard));
            if (owner.isEmpty() || !identity(owner.get(), shard) || !owner.get().payload().path("virtual").asBoolean()
                    || owner.get().payload().path("leaseUntil").asLong() <= clock.millis()) continue;
            var requestKey = auxiliaryKey("return", shard);
            var old = client.read(requestKey);
            long now = clock.millis();
            if (old.isPresent() && old.get().payload().path("expiresAt").asLong() > now
                    && !instanceId.equals(old.get().payload().path("instanceId").asText())) continue;
            long since = old.isPresent() && instanceId.equals(old.get().payload().path("instanceId").asText())
                    && old.get().payload().path("expiresAt").asLong() > now
                    ? old.get().payload().path("readySince").asLong() : now;
            var request = json.createObjectNode().put("nodeId", nodeId).put("instanceId", instanceId)
                    .put("readySince", since).put("expiresAt", now + heartbeat * 2500L);
            try { client.write(requestKey, request, old.map(XrossDbRecord::revision).orElse(0L)); announcedReturns.add(shard); }
            catch (XrossDbConflictException raced) { /* next heartbeat */ }
        }
    }

    private boolean returnVirtualShard(int shard, XrossDbRecord owner) {
        var request = client.read(auxiliaryKey("return", shard));
        var home = client.read(auxiliaryKey("home", shard));
        long now = clock.millis();
        if (request.isEmpty() || home.isEmpty() || request.get().payload().path("expiresAt").asLong() <= now
                || !home.get().payload().path("nodeId").asText().equals(request.get().payload().path("nodeId").asText())
                || now - request.get().payload().path("readySince").asLong() < heartbeat * 3000L) {
            quietSince.remove(shard); work.resume(shard); return false;
        }
        work.drain(shard);
        if (!healthy.test(shard) || !work.quiescent(shard)) { quietSince.remove(shard); return false; }
        long quiet = quietSince.computeIfAbsent(shard, id -> nanos.getAsLong());
        if (nanos.getAsLong() - quiet < TimeUnit.SECONDS.toNanos(heartbeat * 2L)) return false;
        // Fence first. Never shorten the old shared lease: it remains a safety barrier for queued I/O.
        drop(shard);
        quietSince.remove(shard); plannedReturns.add(shard);
        if (stopped.test(shard)) completeReturnReservation(shard);
        return true;
    }

    /** A real JDA shutdown is asynchronous. Keep the shard quarantined until
     * shutdown completes AND its home reservation is persisted, even if the
     * old shared lease expired while shutdown was in progress. */
    private boolean completeReturnReservation(int shard) {
        var owner = client.read(key(shard));
        if (owner.isEmpty() || !identity(owner.get(), shard)
                || !instanceId.equals(owner.get().payload().path("instanceId").asText())) return true;
        var request = client.read(auxiliaryKey("return", shard));
        var home = client.read(auxiliaryKey("home", shard));
        long now = clock.millis();
        if (request.isEmpty() || home.isEmpty() || request.get().payload().path("expiresAt").asLong() <= now
                || !home.get().payload().path("nodeId").asText().equals(request.get().payload().path("nodeId").asText())
                || now - request.get().payload().path("readySince").asLong() < heartbeat * 3000L) return true;
        var value = owner.get().payload().deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)value)
                .put("returnNodeId", request.get().payload().path("nodeId").asText())
                .put("returnInstanceId", request.get().payload().path("instanceId").asText())
                .put("returnReservationUntil", Math.max(now, owner.get().payload().path("leaseUntil").asLong()) + leaseMillis);
        try { client.write(key(shard), value, owner.get().revision()); }
        catch (XrossDbConflictException changed) { return false; }
        LOG.info("vShard {} drained and stopped; returning to home node {} after the lease safety barrier.", shard,
                request.get().payload().path("nodeId").asText());
        return true;
    }

    private XrossDbKey auxiliaryKey(String kind, int shard) {
        return new XrossDbKey("xross-cluster", collection, applicationId + ":" + total + ":" + kind + ":" + shard);
    }

    private XrossDbKey key(int shard) {
        return new XrossDbKey("xross-cluster", collection, applicationId + ":" + total + ":" + shard);
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (coordinator != null) coordinator.shutdownNow();
        if (watchdog != null) watchdog.shutdownNow();
        synchronized (gate) { epoch++; deadlines.clear(); apply.accept(Set.of()); }
        committedLeases.clear();
        renewAfter.clear();
        // Do not delete claims before remote Discord shutdown is known complete. Let them expire.
        client.close();
    }
}
