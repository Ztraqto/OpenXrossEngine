package com.ztraqto.openxross.runtime.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbConflictException;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * D1/XrossDb-backed fencing for manually assigned STATIC shards.
 *
 * <p>Every configured shard is claimed before JDA starts. A live claim owned by
 * another node fails startup. Renewal failure suspends the local Discord
 * runtime so ambiguous ownership fails closed.</p>
 */
public final class XrossStaticShardLeaseManager implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(XrossStaticShardLeaseManager.class);
    private static final String NAMESPACE = "xross-cluster";
    private static final String COLLECTION_SUFFIX = "static-shard-leases";
    private static final int CAS_ATTEMPTS = 8;

    private final XrossDbClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String collection;
    private final String nodeId;
    private final String botApplicationId;
    private final int totalShards;
    private final List<Integer> shardIds;
    private final long leaseMillis;
    private final int heartbeatSeconds;
    private final Runnable leaseLossHandler;
    private final Map<Integer, XrossDbRecord> held = new LinkedHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean lost = new AtomicBoolean();
    private ScheduledExecutorService scheduler;

    public XrossStaticShardLeaseManager(
            XrossDbClient client,
            String clusterId,
            String nodeId,
            String discordToken,
            int totalShards,
            Set<Integer> shardIds,
            int heartbeatSeconds,
            int leaseSeconds,
            Runnable leaseLossHandler
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.collection = requireId(clusterId, "clusterId") + "--" + COLLECTION_SUFFIX;
        this.nodeId = requireId(nodeId, "nodeId");
        this.botApplicationId = applicationId(discordToken);
        if (totalShards < 1) throw new IllegalArgumentException("totalShards must be positive.");
        this.totalShards = totalShards;
        this.shardIds = Objects.requireNonNull(shardIds, "shardIds").stream().sorted().toList();
        if (this.shardIds.isEmpty()) throw new IllegalArgumentException("STATIC shard leases require explicit shardIds.");
        if (this.shardIds.stream().anyMatch(id -> id < 0 || id >= totalShards)) {
            throw new IllegalArgumentException("Every shardId must be within totalShards.");
        }
        if (heartbeatSeconds < 1 || leaseSeconds <= heartbeatSeconds * 2) {
            throw new IllegalArgumentException("Shard lease duration must exceed two heartbeat intervals.");
        }
        this.heartbeatSeconds = heartbeatSeconds;
        this.leaseMillis = Duration.ofSeconds(leaseSeconds).toMillis();
        this.leaseLossHandler = Objects.requireNonNull(leaseLossHandler, "leaseLossHandler");
    }

    public synchronized void acquireAll() {
        if (closed.get()) throw new IllegalStateException("Shard lease manager is closed.");
        if (!held.isEmpty()) throw new IllegalStateException("Shard leases were already acquired.");
        try {
            ensureLayout();
            for (int shardId : shardIds) held.put(shardId, acquire(shardId));
        } catch (RuntimeException failure) {
            releaseAllBestEffort();
            throw failure;
        }
        LOGGER.info("Node {} acquired STATIC ShardLease entries {} for totalShards={}.", nodeId, shardIds, totalShards);
    }

    private void ensureLayout() {
        XrossDbKey key = new XrossDbKey(NAMESPACE, collection, botApplicationId + ":layout");
        for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
            Optional<XrossDbRecord> current = client.read(key);
            if (current.isPresent()) {
                StaticShardLayout layout = mapper.convertValue(current.get().payload(), StaticShardLayout.class);
                if (!botApplicationId.equals(layout.botApplicationId()) || totalShards != layout.totalShards()) {
                    throw new IllegalStateException("STATIC shard layout TOTAL_SHARDS mismatch. Stop all nodes and perform the coordinated layout migration first.");
                }
                return;
            }
            try {
                client.write(key, mapper.valueToTree(new StaticShardLayout(botApplicationId, totalShards)), 0L);
                return;
            } catch (XrossDbConflictException conflict) {
                if (attempt + 1 == CAS_ATTEMPTS) throw conflict;
            }
        }
    }

    public synchronized void startRenewal() {
        if (held.size() != shardIds.size()) throw new IllegalStateException("All shard leases must be acquired before renewal starts.");
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "xross-static-shard-lease-" + nodeId);
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::renewAllSafely, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
    }

    public List<Integer> heldShardIds() {
        synchronized (this) {
            return List.copyOf(held.keySet());
        }
    }

    private XrossDbRecord acquire(int shardId) {
        XrossDbKey key = key(shardId);
        for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
            long now = System.currentTimeMillis();
            Optional<XrossDbRecord> current = client.read(key);
            long expectedRevision = current.map(XrossDbRecord::revision).orElse(0L);
            long acquiredAt = now;
            if (current.isPresent()) {
                StaticShardLease existing = decode(current.get());
                if (!sameIdentity(existing, shardId)) {
                    throw new IllegalStateException("ShardLease identity mismatch for shard " + shardId + ".");
                }
                if (!nodeId.equals(existing.nodeId()) && existing.leaseUntil() > now) {
                    throw new IllegalStateException("Shard " + shardId + " has a non-expired lease owned by node " + existing.nodeId() + ".");
                }
                if (nodeId.equals(existing.nodeId())) acquiredAt = existing.acquiredAt();
            }
            StaticShardLease next = new StaticShardLease(botApplicationId, totalShards, shardId, nodeId,
                    acquiredAt, Math.addExact(now, leaseMillis));
            try {
                return client.write(key, mapper.valueToTree(next), expectedRevision);
            } catch (XrossDbConflictException conflict) {
                if (attempt + 1 == CAS_ATTEMPTS) throw conflict;
            }
        }
        throw new IllegalStateException("Could not acquire shard lease " + shardId + ".");
    }

    private synchronized void renewAll() {
        if (closed.get() || lost.get()) return;
        long now = System.currentTimeMillis();
        Map<Integer, XrossDbRecord> renewed = new LinkedHashMap<>();
        for (int shardId : shardIds) {
            XrossDbRecord currentRecord = client.read(key(shardId))
                    .orElseThrow(() -> new IllegalStateException("ShardLease disappeared for shard " + shardId + "."));
            StaticShardLease current = decode(currentRecord);
            if (!sameIdentity(current, shardId) || !nodeId.equals(current.nodeId())) {
                throw new IllegalStateException("ShardLease ownership changed for shard " + shardId + ".");
            }
            StaticShardLease next = new StaticShardLease(botApplicationId, totalShards, shardId, nodeId,
                    current.acquiredAt(), Math.addExact(now, leaseMillis));
            renewed.put(shardId, client.write(key(shardId), mapper.valueToTree(next), currentRecord.revision()));
        }
        held.clear();
        held.putAll(renewed);
    }

    private void renewAllSafely() {
        try {
            renewAll();
        } catch (RuntimeException failure) {
            if (lost.compareAndSet(false, true)) {
                LOGGER.error("STATIC ShardLease renewal failed; suspending locally owned Discord shards.", failure);
                leaseLossHandler.run();
            }
        }
    }

    private synchronized void releaseAllBestEffort() {
        List<Integer> ids = new ArrayList<>(held.keySet());
        ids.sort(Comparator.naturalOrder());
        for (int shardId : ids) {
            try {
                Optional<XrossDbRecord> current = client.read(key(shardId));
                if (current.isEmpty()) continue;
                StaticShardLease lease = decode(current.get());
                if (sameIdentity(lease, shardId) && nodeId.equals(lease.nodeId())) {
                    client.delete(key(shardId), current.get().revision());
                }
            } catch (RuntimeException failure) {
                LOGGER.warn("Could not release STATIC ShardLease for shard {}; it will expire.", shardId, failure);
            }
        }
        held.clear();
    }

    private StaticShardLease decode(XrossDbRecord record) {
        return mapper.convertValue(record.payload(), StaticShardLease.class);
    }

    private boolean sameIdentity(StaticShardLease lease, int shardId) {
        return botApplicationId.equals(lease.botApplicationId())
                && totalShards == lease.totalShards()
                && shardId == lease.shardId();
    }

    private XrossDbKey key(int shardId) {
        return new XrossDbKey(NAMESPACE, collection, botApplicationId + ":" + totalShards + ":" + shardId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ScheduledExecutorService currentScheduler;
        synchronized (this) {
            currentScheduler = scheduler;
            scheduler = null;
        }
        if (currentScheduler != null) currentScheduler.shutdownNow();
        releaseAllBestEffort();
        try {
            client.close();
        } catch (Exception failure) {
            LOGGER.warn("Could not close STATIC ShardLease database client cleanly.", failure);
        }
    }

    static String applicationId(String token) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Discord token is required for ShardLease identity.");
        String first = token.trim().split("\\.", 2)[0];
        try {
            int padding = (4 - first.length() % 4) % 4;
            String decoded = new String(Base64.getUrlDecoder().decode(first + "=".repeat(padding)), StandardCharsets.UTF_8);
            if (!decoded.matches("[0-9]{2,32}")) throw new IllegalArgumentException("Discord token application identity is invalid.");
            return decoded;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Discord token application identity could not be decoded.", invalid);
        }
    }

    private static String requireId(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new IllegalArgumentException(field + " contains unsupported characters.");
        }
        return value;
    }

    private record StaticShardLease(
            String botApplicationId,
            int totalShards,
            int shardId,
            String nodeId,
            long acquiredAt,
            long leaseUntil
    ) { }

    private record StaticShardLayout(String botApplicationId, int totalShards) { }
}
