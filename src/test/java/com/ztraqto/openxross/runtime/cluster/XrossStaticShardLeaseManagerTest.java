package com.ztraqto.openxross.runtime.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.api.database.XrossDbBatchResult;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbConflictException;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbMutation;
import com.ztraqto.openxross.api.database.XrossDbPage;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class XrossStaticShardLeaseManagerTest {
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("123456789012345678".getBytes(StandardCharsets.UTF_8)) + ".signature.parts";

    @Test
    void rejectsDuplicateLiveOwnershipAndAllowsExplicitRelease() {
        InMemoryClient client = new InMemoryClient();
        XrossStaticShardLeaseManager first = manager(client, "node-a", Set.of(0, 1));
        XrossStaticShardLeaseManager duplicate = manager(client, "node-b", Set.of(1));

        first.acquireAll();
        assertEquals(List.of(0, 1), first.heldShardIds());
        assertThrows(IllegalStateException.class, duplicate::acquireAll);

        first.close();
        duplicate.acquireAll();
        assertEquals(List.of(1), duplicate.heldShardIds());
        duplicate.close();
    }

    @Test
    void rejectsMismatchedTotalShardsForTheSameBotLayout() {
        InMemoryClient client = new InMemoryClient();
        XrossStaticShardLeaseManager first = manager(client, "node-a", 4, Set.of(0));
        first.acquireAll();
        first.close();

        XrossStaticShardLeaseManager mismatched = manager(client, "node-b", 5, Set.of(0));
        assertThrows(IllegalStateException.class, mismatched::acquireAll);
        mismatched.close();
    }

    private static XrossStaticShardLeaseManager manager(InMemoryClient client, String nodeId, Set<Integer> shards) {
        return manager(client, nodeId, 4, shards);
    }

    private static XrossStaticShardLeaseManager manager(InMemoryClient client, String nodeId, int totalShards, Set<Integer> shards) {
        return new XrossStaticShardLeaseManager(client, "ads-production", nodeId, TOKEN,
                totalShards, shards, 5, 30, () -> { });
    }

    static final class InMemoryClient implements XrossDbClient {
        private final Map<XrossDbKey, XrossDbRecord> records = new LinkedHashMap<>();
        private long clock;

        @Override
        public synchronized Optional<XrossDbRecord> read(XrossDbKey key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized XrossDbRecord write(XrossDbKey key, JsonNode payload, long expectedRevision) {
            XrossDbRecord previous = records.get(key);
            verify(previous, expectedRevision);
            XrossDbRecord next = new XrossDbRecord(key, payload.deepCopy(),
                    previous == null ? 1 : previous.revision() + 1, ++clock);
            records.put(key, next);
            return next;
        }

        @Override
        public synchronized boolean delete(XrossDbKey key, long expectedRevision) {
            XrossDbRecord previous = records.get(key);
            verify(previous, expectedRevision);
            return records.remove(key) != null;
        }

        @Override
        public synchronized XrossDbPage scanPage(String namespace, String collection, String afterKey, int limit) {
            return new XrossDbPage(List.of(), null);
        }

        @Override
        public XrossDbBatchResult applyBatch(List<XrossDbMutation> mutations) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void verifyConnection() { }

        private static void verify(XrossDbRecord previous, long expectedRevision) {
            if (expectedRevision == ANY_REVISION) return;
            long actual = previous == null ? 0 : previous.revision();
            if (actual != expectedRevision) throw new XrossDbConflictException("CAS conflict");
        }
    }
}
