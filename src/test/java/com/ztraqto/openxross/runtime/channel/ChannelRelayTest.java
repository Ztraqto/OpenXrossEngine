package com.ztraqto.openxross.runtime.channel;

import com.ztraqto.openxross.api.channel.ChannelUtil;
import com.ztraqto.openxross.db.InProcessXrossDbClient;
import com.ztraqto.openxross.db.MapXrossDbRepository;
import com.ztraqto.openxross.db.XrossDbGateway;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class ChannelRelayTest {
    @Test void deliversAcrossNodesRoutesGuildAndNeverRepeatsCompletedRequest() throws Exception {
        var db = new InProcessXrossDbClient(new XrossDbGateway(MapXrossDbRepository.memory()));
        var firstCalls = new AtomicInteger();
        var secondCalls = new AtomicInteger();
        var first = new ChannelRelay(db, "cluster", "123", () -> new ChannelRelay.Ownership(2, List.of(0)), (target, text, owner) -> {
            firstCalls.incrementAndGet();
            List<ChannelUtil.Delivery> many = new ArrayList<>();
            for (int i = 0; i < 120; i++) many.add(new ChannelUtil.Delivery(i + 1, 3L, null));
            return CompletableFuture.completedFuture(many);
        });
        var second = new ChannelRelay(db, "cluster", "123", () -> new ChannelRelay.Ownership(2, List.of(1)), (target, text, owner) -> {
            secondCalls.incrementAndGet();
            return CompletableFuture.completedFuture(List.of(new ChannelUtil.Delivery(1L << 22, 4L, null)));
        });
        try {
            first.start(); second.start();
            var result = first.send(ChannelUtil.Target.systemChannel(), "broadcast").get(12, TimeUnit.SECONDS);
            assertEquals(121, result.size());
            var targeted = first.send(ChannelUtil.Target.named("news").inGuild(1L << 22), "one").get(12, TimeUnit.SECONDS);
            assertEquals(1, targeted.size());
            Thread.sleep(2500);
            assertEquals(1, firstCalls.get());
            assertEquals(2, secondCalls.get());
            second.close();
            var error = assertThrows(ExecutionException.class, () -> first.send(ChannelUtil.Target.systemChannel(), "incomplete").get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("Not all shards"));
            assertEquals(1, firstCalls.get());
            assertEquals(120, first.send(ChannelUtil.Target.systemChannel().inGuild(2L << 22), "available shard").get(8, TimeUnit.SECONDS).size());
            assertEquals(2, firstCalls.get());
        } finally { first.close(); second.close(); }
    }

    @Test void rejectsOverlappingOwnershipBeforeAnySend() throws Exception {
        var db = new InProcessXrossDbClient(new XrossDbGateway(MapXrossDbRepository.memory()));
        var calls = new AtomicInteger();
        ChannelRelay.Sender sender = (target, message, owned) -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(List.of()); };
        var one = new ChannelRelay(db, "cluster", "123", () -> new ChannelRelay.Ownership(1, List.of(0)), sender);
        var two = new ChannelRelay(db, "cluster", "123", () -> new ChannelRelay.Ownership(1, List.of(0)), sender);
        try {
            one.start(); two.start();
            var error = assertThrows(ExecutionException.class, () -> one.send(ChannelUtil.Target.systemChannel(), "overlap").get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("overlapping"));
            assertEquals(0, calls.get());
        } finally { one.close(); two.close(); }
    }

    @Test void detectsOwnershipChangeBeforeCompleting() throws Exception {
        var db = new InProcessXrossDbClient(new XrossDbGateway(MapXrossDbRepository.memory()));
        var current = new AtomicReference<>(new ChannelRelay.Ownership(1, List.of(0)));
        var dispatch = new CompletableFuture<List<ChannelUtil.Delivery>>();
        var started = new CompletableFuture<Void>();
        var relay = new ChannelRelay(db, "cluster", "123", current::get, (target, message, owned) -> { started.complete(null); return dispatch; });
        try {
            relay.start();
            var result = relay.send(ChannelUtil.Target.systemChannel(), "hello");
            started.get(6, TimeUnit.SECONDS);
            current.set(new ChannelRelay.Ownership(1, List.of()));
            Thread.sleep(2500);
            dispatch.complete(List.of(new ChannelUtil.Delivery(10, 20L, null)));
            var error = assertThrows(ExecutionException.class, () -> result.get(8, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("ownership changed"));
        } finally { relay.close(); }
    }

    @Test void reportsWorkerFailureAsUnknownOutcome() throws Exception {
        var db = new InProcessXrossDbClient(new XrossDbGateway(MapXrossDbRepository.memory()));
        var relay = new ChannelRelay(db, "cluster", "123", () -> new ChannelRelay.Ownership(1, List.of(0)),
                (target, message, owned) -> CompletableFuture.failedFuture(new IllegalStateException("delivery failed")));
        try {
            relay.start();
            var error = assertThrows(ExecutionException.class, () -> relay.send(ChannelUtil.Target.systemChannel(), "hello").get(8, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("other outcomes may be unknown"));
        } finally { relay.close(); }
    }

    @Test void relaysThroughAuthenticatedHttpDatabase() throws Exception {
        int port;
        try (var reservation = new java.net.ServerSocket(0)) { port = reservation.getLocalPort(); }
        String token = "test-token-" + "x".repeat(32);
        var config = com.ztraqto.openxross.config.XrossDbConfiguration.builder()
                .backend(com.ztraqto.openxross.config.XrossDbBackend.MEMORY).bindAddress("127.0.0.1")
                .serverUrl("http://127.0.0.1").port(port).authToken(token).build();
        var server = new com.ztraqto.openxross.db.XrossDbHttpServer(config, new XrossDbGateway(MapXrossDbRepository.memory()));
        server.start();
        var db1 = new com.ztraqto.openxross.db.RemoteXrossDbClient(config);
        var db2 = new com.ztraqto.openxross.db.RemoteXrossDbClient(config);
        var one = new ChannelRelay(db1, "cluster", "123", () -> new ChannelRelay.Ownership(2, List.of(0)),
                (target, message, owned) -> CompletableFuture.completedFuture(List.of(new ChannelUtil.Delivery(1, 11L, null))));
        var two = new ChannelRelay(db2, "cluster", "123", () -> new ChannelRelay.Ownership(2, List.of(1)),
                (target, message, owned) -> CompletableFuture.completedFuture(List.of(new ChannelUtil.Delivery(2, 22L, null))));
        try {
            one.start(); two.start();
            assertEquals(2, one.send(ChannelUtil.Target.systemChannel(), "HTTP").get(20, TimeUnit.SECONDS).size());
        } finally { one.close(); two.close(); db1.close(); db2.close(); server.stop(); }
    }
}
