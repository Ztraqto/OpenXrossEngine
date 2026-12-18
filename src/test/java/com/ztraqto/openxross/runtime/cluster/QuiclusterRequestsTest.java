package com.ztraqto.openxross.runtime.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.cluster.XrossClusterNodeState;
import com.ztraqto.openxross.api.cluster.XrossClusterPhase;
import com.ztraqto.openxross.api.database.*;
import com.ztraqto.openxross.config.XrossClusterConfiguration;
import com.ztraqto.openxross.config.XrossClusterMode;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class QuiclusterRequestsTest {
    private final Memory database = new Memory();
    private final AtomicLong now = new AtomicLong(1000);
    private final QuiclusterRequests requests = new QuiclusterRequests(database, now::get);

    private void active(String cluster) {
        var store = new XrossDbClusterStore(database, cluster);
        store.writeTopology(new XrossClusterTopology(1, 2, XrossClusterPhase.ACTIVE, "existing", now.get(), "test", Map.of("existing", List.of(0, 1))), 0);
        store.writeLeader(new XrossClusterLease("existing", now.get() + 60_000, 1), 0);
        requests.advertiseCluster("123", cluster);
    }

    @Test
    void approvalIsApplicationBoundSingleUseAndDurableAcrossRestart() {
        active("production");
        var first = requests.create("123", 100);
        assertTrue(database.read(new XrossDbKey("xross-quick-join", "requests", first.id())).isPresent());
        assertEquals(1, requests.pending("123").size());
        assertTrue(requests.pending("456").isEmpty());
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "456", "production", "new-node", 45));
        assertEquals("new-node", requests.approve(first.id(), "123", "production", "new-node", 45).nodeId());
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "123", "production", "other", 45));
        now.set(2000);
        assertEquals("new-node", new QuiclusterRequests(database, now::get).read(first.id()).orElseThrow().nodeId());
        assertTrue(requests.pending("123").isEmpty());
    }

    @Test
    void approvalCopiesExistingCoordinationPolicyAndRequiresStableTopology() {
        active("production");
        var request = requests.create("123", 100);
        var cluster = XrossClusterConfiguration.builder().mode(XrossClusterMode.AUTO).clusterId("production")
                .nodeTimeoutSeconds(90).heartbeatSeconds(10).coordinationLossTimeoutSeconds(60).build();
        var approved = requests.approve(request.id(), "123", "new-node", cluster);
        assertEquals(90, approved.policy().nodeTimeoutSeconds());
        assertEquals(10, approved.policy().heartbeatSeconds());
        assertEquals(60, approved.policy().coordinationLossTimeoutSeconds());
        var store = new XrossDbClusterStore(database, "production");
        store.writeTopology(new XrossClusterTopology(2, 2, XrossClusterPhase.PREPARING, "existing", now.get(), "rebalancing", Map.of()), 1);
        assertThrows(IllegalStateException.class, () -> requests.requireActiveCluster("production"));
    }

    @Test
    void rejectsExpiredUnavailableAmbiguousAndInvalidAssignments() {
        var first = requests.create("123", 100);
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "123", "missing", "node", 45));
        active("production");
        assertThrows(IllegalArgumentException.class, () -> requests.approve(first.id(), "123", "production", "../node", 45));
        active("other");
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "123", "production", "node", 45));
        now.set(1100);
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "123", "production", "node", 45));
        assertTrue(requests.pending("123").isEmpty());
    }

    @Test
    void rejectsLiveNodeAndSerializesConcurrentReservations() throws Exception {
        active("production");
        var store = new XrossDbClusterStore(database, "production");
        store.writeNode(new XrossClusterNodeRecord("live", "test", 0, now.get(), true, 0, 0, 0, List.of(0), XrossClusterNodeState.RUNNING));
        var first = requests.create("123", 100);
        assertThrows(IllegalStateException.class, () -> requests.approve(first.id(), "123", "production", "live", 45));
        var second = requests.create("123", 100);
        var gate = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(() -> approve(gate, first.id()));
            var b = executor.submit(() -> approve(gate, second.id()));
            gate.countDown();
            assertEquals(1, a.get() + b.get());
        } finally {
            executor.shutdownNow();
        }
    }

    private int approve(CountDownLatch gate, String id) throws InterruptedException {
        gate.await();
        try {
            requests.approve(id, "123", "production", "new-node", 45);
            return 1;
        } catch (IllegalStateException | XrossDbConflictException expected) { return 0; }
    }

    @Test
    void staleProcessCannotRenewOrDeleteRecreatedNodeRecord() throws Exception {
        var configuration = XrossClusterConfiguration.builder().mode(XrossClusterMode.AUTO).clusterId("production").nodeId("node").build();
        var stale = new XrossOrchestrator(new XrossEngine(), configuration, database, "local-token");
        var heartbeat = XrossOrchestrator.class.getDeclaredMethod("heartbeat", XrossClusterNodeState.class, long.class, long.class, List.class);
        heartbeat.setAccessible(true);
        heartbeat.invoke(stale, XrossClusterNodeState.JOINING, 0L, 0L, List.of());
        var store = new XrossDbClusterStore(database, "production");
        store.deleteNode("node");
        store.writeNode(new XrossClusterNodeRecord("node", "test", 1, System.currentTimeMillis(), true, 0, 0, 0, List.of(), XrossClusterNodeState.RUNNING));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> heartbeat.invoke(stale, XrossClusterNodeState.JOINING, 0L, 0L, List.of()));
        stale.close();
        assertEquals(1, store.readNode("node").orElseThrow().startedAt());
    }

    @Test
    void autoStartupCannotOverwriteLiveNodeOrDeleteItOnFailedStart() throws Exception {
        var configuration = XrossClusterConfiguration.builder().mode(XrossClusterMode.AUTO).clusterId("production").nodeId("node").build();
        var first = new XrossOrchestrator(new XrossEngine(), configuration, database, "local-token");
        var duplicate = new XrossOrchestrator(new XrossEngine(), configuration, database, "local-token");
        var heartbeat = XrossOrchestrator.class.getDeclaredMethod("heartbeat", XrossClusterNodeState.class, long.class, long.class, List.class);
        heartbeat.setAccessible(true);
        heartbeat.invoke(first, XrossClusterNodeState.JOINING, 0L, 0L, List.of());
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> heartbeat.invoke(duplicate, XrossClusterNodeState.JOINING, 0L, 0L, List.of()));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        duplicate.close();
        assertTrue(new XrossDbClusterStore(database, "production").readNode("node").isPresent());
        first.close();
        assertTrue(new XrossDbClusterStore(database, "production").readNode("node").isEmpty());
    }

    static class Memory implements XrossDbClient {
        final Map<XrossDbKey, XrossDbRecord> records = new LinkedHashMap<>();
        public synchronized Optional<XrossDbRecord> read(XrossDbKey key) { return Optional.ofNullable(records.get(key)); }
        public synchronized XrossDbRecord write(XrossDbKey key, JsonNode payload, long revision) {
            var old = records.get(key);
            long actual = old == null ? 0 : old.revision();
            if (revision != ANY_REVISION && actual != revision) throw new XrossDbConflictException("CAS conflict");
            var value = new XrossDbRecord(key, payload.deepCopy(), actual + 1, 0);
            records.put(key, value);
            return value;
        }
        public synchronized boolean delete(XrossDbKey key, long revision) {
            var old = records.get(key);
            if (old == null) return false;
            if (revision != ANY_REVISION && old.revision() != revision) throw new XrossDbConflictException("CAS conflict");
            return records.remove(key) != null;
        }
        public synchronized XrossDbPage scanPage(String namespace, String collection, String afterKey, int limit) {
            return new XrossDbPage(records.values().stream().filter(record -> record.key().namespace().equals(namespace) && record.key().collection().equals(collection)).toList(), null);
        }
        public XrossDbBatchResult applyBatch(List<XrossDbMutation> mutations) { throw new UnsupportedOperationException(); }
        public void verifyConnection() { }
    }
}
