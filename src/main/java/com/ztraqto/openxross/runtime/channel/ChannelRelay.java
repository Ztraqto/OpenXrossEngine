package com.ztraqto.openxross.runtime.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.channel.ChannelUtil;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbConflictException;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Shared-database relay for ChannelUtil across independently owned shards. */
public final class ChannelRelay implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ChannelRelay.class);
    private static final String NAMESPACE = "xross-channel";
    private static final long MEMBER_TTL = Duration.ofSeconds(15).toMillis();
    private static final long REQUEST_TTL = Duration.ofMinutes(15).toMillis();
    private static final long CLEANUP_DELAY = Duration.ofMinutes(5).toMillis();
    private static final int CHUNK_SIZE = 50;
    private final XrossDbClient database;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String scope;
    private final String instance = UUID.randomUUID().toString();
    private final Supplier<Ownership> ownership;
    private final Sender sender;
    private final ScheduledExecutorService executor;
    private final ScheduledExecutorService heartbeats;
    private final java.util.concurrent.ExecutorService workers;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> handled = new HashMap<>();
    private volatile boolean closed;
    private Ownership observedOwnership;
    private long ownershipEpoch;

    public record Ownership(int totalShards, List<Integer> shards) {
        public Ownership { shards = List.copyOf(shards); }
    }
    public record Member(String instance, long expiresAt, Ownership ownership, long epoch) { }
    public record Participant(Ownership ownership, long epoch) { }
    public record Request(String id, long expiresAt, ChannelUtil.Target target, String message, Map<String, Participant> members) { }
    public record Completion(int chunks, String error) { }
    public record Chunk(List<ChannelUtil.Delivery> deliveries) { }
    @FunctionalInterface public interface Sender {
        CompletableFuture<List<ChannelUtil.Delivery>> send(ChannelUtil.Target target, String message, Ownership ownership);
    }
    private record Pending(Request request, CompletableFuture<List<ChannelUtil.Delivery>> future) { }

    public ChannelRelay(XrossDbClient database, String clusterId, String applicationId, Supplier<Ownership> ownership,
                        Sender sender) {
        this.database = database;
        this.scope = digest(clusterId + "\n" + applicationId);
        this.ownership = ownership;
        this.sender = sender;
        this.executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Xross-ChannelRelay");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeats = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Xross-ChannelHeartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.workers = new java.util.concurrent.ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(128), task -> {
            Thread thread = new Thread(task, "Xross-ChannelDelivery");
            thread.setDaemon(true);
            return thread;
        }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    public void start() {
        heartbeat();
        heartbeats.scheduleWithFixedDelay(this::safeHeartbeat, 2, 2, TimeUnit.SECONDS);
        executor.scheduleWithFixedDelay(this::safeTick, 0, 2, TimeUnit.SECONDS);
    }

    public CompletableFuture<List<ChannelUtil.Delivery>> send(ChannelUtil.Target target, String message) {
        CompletableFuture<List<ChannelUtil.Delivery>> future = new CompletableFuture<>();
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Channel relay is closed"));
        try { executor.execute(() -> {
            try {
                Map<String, Participant> members = membersFor(target);
                String id = UUID.randomUUID().toString();
                Request request = new Request(id, System.currentTimeMillis() + REQUEST_TTL, target, message, members);
                database.write(requestKey(id), mapper.valueToTree(request), 0);
                pending.put(id, new Pending(request, future));
            } catch (Exception error) {
                future.completeExceptionally(error);
            }
        }); } catch (java.util.concurrent.RejectedExecutionException stopped) {
            future.completeExceptionally(new IllegalStateException("Channel relay is closed", stopped));
        }
        return future;
    }

    private Map<String, Participant> membersFor(ChannelUtil.Target target) {
        long now = System.currentTimeMillis();
        List<Member> members = scan(scope + "-members").stream()
                .map(record -> mapper.convertValue(record.payload(), Member.class)).filter(member -> member.expiresAt() > now).toList();
        Ownership local = ownership.get();
        if (local.totalShards() < 1) throw new IllegalStateException("Shard count is unavailable");
        Integer targetShard = target.guildId() == null ? null : (int) ((target.guildId() >>> 22) % local.totalShards());
        Map<Integer, String> ownerByShard = new HashMap<>();
        Map<String, Participant> participants = new HashMap<>();
        for (Member member : members) {
            Ownership owned = member.ownership();
            if (owned.totalShards() != local.totalShards()) throw new IllegalStateException("Shard counts differ across channel relay nodes");
            for (int shard : owned.shards()) {
                if (targetShard != null && shard != targetShard) continue;
                if (shard < 0 || shard >= owned.totalShards() || ownerByShard.putIfAbsent(shard, member.instance()) != null) {
                    throw new IllegalStateException("Shard ownership is invalid or overlapping");
                }
            }
            if (!owned.shards().isEmpty()) participants.put(member.instance(), new Participant(owned, member.epoch()));
        }
        if (targetShard != null) {
            String owner = ownerByShard.get(targetShard);
            if (owner == null) throw new IllegalStateException("The target shard has no active channel relay; no message was sent");
            return Map.of(owner, participants.get(owner));
        }
        if (ownerByShard.size() != local.totalShards()) throw new IllegalStateException("Not all shards have an active channel relay; no messages were sent");
        return Map.copyOf(participants);
    }

    private void safeTick() {
        if (closed) return;
        try {
            pruneMembers();
            processRequests();
            pollPending();
        } catch (Exception error) {
            LOG.warn("Channel relay database operation failed: {}", error.toString());
            failExpired();
        }
    }

    private synchronized void heartbeat() {
        Ownership current = ownership.get();
        if (!current.equals(observedOwnership)) { observedOwnership = current; ownershipEpoch++; }
        database.write(memberKey(), mapper.valueToTree(new Member(instance, System.currentTimeMillis() + MEMBER_TTL, current, ownershipEpoch)));
    }

    private void safeHeartbeat() {
        if (closed) return;
        try { heartbeat(); } catch (Exception error) { LOG.warn("Channel relay heartbeat failed: {}", error.toString()); }
    }

    private void pruneMembers() {
        long now = System.currentTimeMillis();
        for (XrossDbRecord record : scan(scope + "-members")) {
            Member member = mapper.convertValue(record.payload(), Member.class);
            if (member.expiresAt() + CLEANUP_DELAY >= now) continue;
            try { database.delete(record.key(), record.revision()); } catch (XrossDbConflictException ignored) { }
        }
    }

    private void processRequests() {
        long now = System.currentTimeMillis();
        handled.entrySet().removeIf(entry -> entry.getValue() < now);
        for (XrossDbRecord record : scan(scope + "-requests")) {
            Request request = mapper.convertValue(record.payload(), Request.class);
            if (request.expiresAt() + CLEANUP_DELAY < now) {
                cleanup(request);
                handled.remove(request.id());
                continue;
            }
            Participant expected = request.members().get(instance);
            if (expected == null || request.expiresAt() <= now || handled.containsKey(request.id())) continue;
            try {
                database.write(responseKey(request.id(), instance + "-claim"), mapper.createObjectNode().put("at", now), 0);
            } catch (XrossDbConflictException claimed) {
                handled.put(request.id(), request.expiresAt() + CLEANUP_DELAY);
                continue;
            }
            handled.put(request.id(), request.expiresAt() + CLEANUP_DELAY);
            try { workers.execute(() -> dispatch(request, expected)); }
            catch (java.util.concurrent.RejectedExecutionException busy) { finish(request, null, new IllegalStateException("Channel delivery queue is full", busy)); }
        }
    }

    private void dispatch(Request request, Participant participant) {
        if (closed || request.expiresAt() <= System.currentTimeMillis()) return;
        try {
            Ownership expected = participant.ownership();
            Ownership actual = ownership.get();
            var registered = database.read(memberKey()).map(record -> mapper.convertValue(record.payload(), Member.class));
            if (registered.isEmpty() || registered.get().epoch() != participant.epoch() ||
                    !new HashSet<>(actual.shards()).equals(new HashSet<>(expected.shards())) || actual.totalShards() != expected.totalShards()) {
                finish(request, null, new IllegalStateException("Shard ownership changed before delivery"));
                return;
            }
            sender.send(request.target(), request.message(), expected).whenComplete((deliveries, error) -> {
                try { workers.execute(() -> finish(request, deliveries, error)); }
                catch (java.util.concurrent.RejectedExecutionException busy) { finish(request, deliveries, error); }
            });
        } catch (Exception error) {
            finish(request, null, error);
        }
    }

    private void finish(Request request, List<ChannelUtil.Delivery> deliveries, Throwable error) {
        if (closed || request.expiresAt() <= System.currentTimeMillis()) return;
        try {
            int chunks = 0;
            if (error == null) {
                for (int i = 0; i < deliveries.size(); i += CHUNK_SIZE) {
                    Chunk chunk = new Chunk(List.copyOf(deliveries.subList(i, Math.min(i + CHUNK_SIZE, deliveries.size()))));
                    database.write(responseKey(request.id(), instance + "-" + chunks++), mapper.valueToTree(chunk), 0);
                }
            }
            String failure = error == null ? null : error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage());
            if (failure != null && failure.length() > 1024) failure = failure.substring(0, 1024);
            database.write(responseKey(request.id(), instance + "-done"), mapper.valueToTree(new Completion(chunks, failure)), 0);
        } catch (Exception failure) {
            LOG.warn("Could not record channel delivery result: {}", failure.toString());
        }
    }

    private void pollPending() {
        for (Pending current : List.copyOf(pending.values())) {
            Request request = current.request();
            if (request.expiresAt() <= System.currentTimeMillis()) {
                pending.remove(request.id());
                current.future().completeExceptionally(new IllegalStateException("Channel delivery timed out; some outcomes may be unknown"));
                continue;
            }
            List<ChannelUtil.Delivery> deliveries = new ArrayList<>();
            boolean done = true;
            for (String node : request.members().keySet()) {
                var marker = database.read(responseKey(request.id(), node + "-done"));
                if (marker.isEmpty()) { done = false; break; }
                Completion completion = mapper.convertValue(marker.get().payload(), Completion.class);
                if (completion.error() != null) {
                    pending.remove(request.id());
                    current.future().completeExceptionally(new IllegalStateException("Channel delivery failed on node " + node + ": " + completion.error() + "; other outcomes may be unknown"));
                    done = false;
                    break;
                }
                for (int i = 0; i < completion.chunks(); i++) {
                    var record = database.read(responseKey(request.id(), node + "-" + i)).orElseThrow(() -> new IllegalStateException("Channel delivery result chunk is missing"));
                    deliveries.addAll(mapper.convertValue(record.payload(), Chunk.class).deliveries());
                }
            }
            if (!done) continue;
            boolean stable = request.members().entrySet().stream().allMatch(entry -> {
                var record = database.read(new XrossDbKey(NAMESPACE, scope + "-members", entry.getKey()));
                if (record.isEmpty()) return false;
                Member member = mapper.convertValue(record.get().payload(), Member.class);
                return member.expiresAt() > System.currentTimeMillis() && member.epoch() == entry.getValue().epoch() && member.ownership().equals(entry.getValue().ownership());
            });
            pending.remove(request.id());
            if (stable) current.future().complete(List.copyOf(deliveries));
            else current.future().completeExceptionally(new IllegalStateException("Shard ownership changed during delivery; outcomes may be incomplete"));
        }
    }

    private void failExpired() {
        long now = System.currentTimeMillis();
        for (Pending item : List.copyOf(pending.values())) {
            if (item.request().expiresAt() <= now && pending.remove(item.request().id(), item)) {
                item.future().completeExceptionally(new IllegalStateException("Channel delivery timed out while the database was unavailable; outcomes may be unknown"));
            }
        }
    }

    private void cleanup(Request request) {
        for (XrossDbRecord record : scan("r-" + request.id())) {
            try { database.delete(record.key(), record.revision()); } catch (XrossDbConflictException ignored) { }
        }
        database.delete(requestKey(request.id()));
    }

    private XrossDbKey memberKey() { return new XrossDbKey(NAMESPACE, scope + "-members", instance); }
    private List<XrossDbRecord> scan(String collection) {
        List<XrossDbRecord> records = new ArrayList<>();
        String cursor = null;
        do {
            var page = database.scanPage(NAMESPACE, collection, cursor, 25);
            records.addAll(page.records());
            cursor = page.nextKey();
        } while (cursor != null);
        return records;
    }
    private XrossDbKey requestKey(String id) { return new XrossDbKey(NAMESPACE, scope + "-requests", id); }
    private XrossDbKey responseKey(String id, String key) { return new XrossDbKey(NAMESPACE, "r-" + id, key); }
    private static String digest(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8))).substring(0, 32); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public void close() {
        closed = true;
        executor.shutdownNow();
        heartbeats.shutdownNow();
        workers.shutdownNow();
        try { executor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        try { heartbeats.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        try { workers.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        for (Pending item : pending.values()) item.future().completeExceptionally(new IllegalStateException("Channel relay stopped; outcomes may be unknown"));
        pending.clear();
        try { database.delete(memberKey()); } catch (Exception error) { LOG.warn("Could not remove channel relay registration: {}", error.toString()); }
    }
}
