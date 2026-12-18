package com.ztraqto.openxross.runtime.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import com.ztraqto.openxross.api.cluster.XrossClusterPhase;
import com.ztraqto.openxross.config.XrossClusterConfiguration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Requests carry application identity, never Discord or database credentials. */
public final class QuiclusterRequests {
    private static final String NAMESPACE = "xross-quick-join";
    private final XrossDbClient database;
    private final LongSupplier clock;
    private final ObjectMapper mapper = new ObjectMapper();

    public QuiclusterRequests(XrossDbClient database, LongSupplier clock) {
        this.database = database;
        this.clock = clock;
    }

    public Request create(String applicationId, long lifetimeMillis) {
        if (applicationId == null || !applicationId.matches("[0-9]{1,20}")) throw new IllegalArgumentException("Invalid application ID");
        if (lifetimeMillis <= 0 || lifetimeMillis > 900_000) throw new IllegalArgumentException("Invalid request lifetime");
        long now = clock.getAsLong();
        Request request = new Request(UUID.randomUUID().toString(), applicationId, now, Math.addExact(now, lifetimeMillis), null, null, null);
        database.write(key(request.id()), mapper.valueToTree(request), 0);
        return request;
    }

    public Optional<Request> read(String id) {
        return database.read(key(id)).map(record -> mapper.convertValue(record.payload(), Request.class));
    }

    public List<Request> pending(String applicationId) {
        return database.scan(NAMESPACE, "requests").stream()
                .map(record -> mapper.convertValue(record.payload(), Request.class))
                .filter(request -> applicationId.equals(request.applicationId()) && request.nodeId() == null && request.expiresAt() > clock.getAsLong())
                .toList();
    }

    public Request approve(String id, String applicationId, String clusterId, String nodeId, int nodeTimeoutSeconds) {
        return approve(id, applicationId, clusterId, nodeId, nodeTimeoutSeconds, null);
    }

    public Request approve(String id, String applicationId, String nodeId, XrossClusterConfiguration cluster) {
        if (!cluster.autoManaged()) throw new IllegalStateException("Quicluster requires AUTO mode");
        var policy = new Policy(cluster.heartbeatSeconds(), cluster.nodeTimeoutSeconds(), cluster.coordinationLossTimeoutSeconds(),
                cluster.leaderLeaseSeconds(), cluster.reconcileSeconds(), cluster.joinTimeoutSeconds(), cluster.transitionTimeoutSeconds(), cluster.startupLeaseSeconds());
        return approve(id, applicationId, cluster.clusterId(), nodeId, cluster.nodeTimeoutSeconds(), policy);
    }

    private Request approve(String id, String applicationId, String clusterId, String nodeId, int nodeTimeoutSeconds, Policy policy) {
        validateId(clusterId);
        validateId(nodeId);
        XrossDbRecord record = database.read(key(id)).orElseThrow(() -> new IllegalStateException("Request not found"));
        Request request = mapper.convertValue(record.payload(), Request.class);
        if (!applicationId.equals(request.applicationId())) throw new IllegalStateException("Discord application does not match");
        if (request.expiresAt() <= clock.getAsLong()) throw new IllegalStateException("Request expired; restart Quicluster on the new machine");
        if (request.nodeId() != null) throw new IllegalStateException("Request already approved");
        requireActiveCluster(clusterId);
        requireUniqueCluster(applicationId, clusterId);
        XrossDbClusterStore store = new XrossDbClusterStore(database, clusterId);
        if (store.readNode(nodeId).filter(node -> node.heartbeatAt() + nodeTimeoutSeconds * 1000L > clock.getAsLong()).isPresent()) {
            throw new IllegalStateException("Node ID is already active");
        }
        XrossDbKey reservationKey = new XrossDbKey(NAMESPACE, clusterId + "--nodes", nodeId);
        Optional<XrossDbRecord> current = database.read(reservationKey);
        if (current.isPresent() && current.get().payload().path("expiresAt").asLong() > clock.getAsLong()) {
            throw new IllegalStateException("Node ID is reserved by another Quicluster request");
        }
        var reservation = mapper.createObjectNode().put("requestId", id).put("expiresAt", request.expiresAt());
        XrossDbRecord reserved = database.write(reservationKey, reservation, current.map(XrossDbRecord::revision).orElse(0L));
        try {
            Request approved = new Request(request.id(), request.applicationId(), request.createdAt(), request.expiresAt(), clusterId, nodeId, policy);
            database.write(key(id), mapper.valueToTree(approved), record.revision());
            return approved;
        } catch (RuntimeException failure) {
            try { database.delete(reservationKey, reserved.revision()); } catch (RuntimeException ignored) { }
            throw failure;
        }
    }

    public void requireActiveCluster(String clusterId) {
        validateId(clusterId);
        XrossDbClusterStore store = new XrossDbClusterStore(database, clusterId);
        if (store.readTopology().filter(topology -> topology.phase() == XrossClusterPhase.ACTIVE).isEmpty() || store.readLeader().filter(lease -> lease.leaseUntil() > clock.getAsLong()).isEmpty()) {
            throw new IllegalStateException("Existing AUTO cluster is unavailable; Quicluster will not create a cluster");
        }
    }

    public void advertiseCluster(String applicationId, String clusterId) {
        requireActiveCluster(clusterId);
        database.write(new XrossDbKey(NAMESPACE, "clusters", applicationId + "--" + clusterId),
                mapper.createObjectNode().put("applicationId", applicationId).put("clusterId", clusterId).put("expiresAt", clock.getAsLong() + 30_000));
    }

    public void requireUniqueCluster(String applicationId, String clusterId) {
        var clusters = database.scan(NAMESPACE, "clusters").stream().map(XrossDbRecord::payload)
                .filter(value -> applicationId.equals(value.path("applicationId").asText()) && value.path("expiresAt").asLong() > clock.getAsLong())
                .map(value -> value.path("clusterId").asText()).distinct().toList();
        if (clusters.size() != 1 || !clusterId.equals(clusters.get(0))) throw new IllegalStateException("Quicluster requires exactly one active AUTO cluster for this Discord application");
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9._-]{0,127}")) throw new IllegalArgumentException("Use a lowercase node/cluster ID of 1-128 letters, digits, dots, underscores or hyphens");
    }

    private static XrossDbKey key(String id) {
        UUID.fromString(id);
        return new XrossDbKey(NAMESPACE, "requests", id);
    }

    public record Request(String id, String applicationId, long createdAt, long expiresAt, String clusterId, String nodeId, Policy policy) { }

    public record Policy(int heartbeatSeconds, int nodeTimeoutSeconds, int coordinationLossTimeoutSeconds, int leaderLeaseSeconds,
            int reconcileSeconds, int joinTimeoutSeconds, int transitionTimeoutSeconds, int startupLeaseSeconds) { }
}
