package com.ztraqto.openxross.db;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.ztraqto.openxross.api.database.XrossDbException;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbMutation;
import com.ztraqto.openxross.config.XrossDbBackend;
import com.ztraqto.openxross.config.XrossDbConfiguration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RemoteXrossDbClientSecurityTest {
    private static final XrossDbKey KEY = new XrossDbKey("test", "records", "one");

    @Test
    void rejectsNullResponsesTrailingJsonAndNonAdvancingPages() throws Exception {
        try (Fixture fixture = new Fixture()) {
            AtomicReference<String> response = new AtomicReference<>("null");
            AtomicInteger status = new AtomicInteger(200);
            fixture.server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status.get(), body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            fixture.start();
            RemoteXrossDbClient client = fixture.client(0, Duration.ofSeconds(3));
            assertThrows(XrossDbException.class, client::verifyConnection);
            status.set(500);
            assertThrows(XrossDbException.class, client::verifyConnection);
            status.set(200);
            response.set("""
                    {"status":"ok","protocolVersion":1} {}
                    """);
            assertThrows(XrossDbException.class, client::verifyConnection);
            response.set("""
                    {"records":[{"key":{"namespace":"test","collection":"records","key":"one"},
                    "payload":{},"revision":1,"updatedAt":1}],"nextKey":"one"}
                    """);
            assertEquals("one", client.scanPage("test", "records", null, 1).nextKey());
            assertThrows(XrossDbException.class, () -> client.scanPage("test", "records", "one", 1));
            assertThrows(XrossDbException.class, () -> client.scanPage("test", "other", null, 1));
        }
    }

    @Test
    void rejectsChunkedResponseLargerThanMaximum() throws Exception {
        try (Fixture fixture = new Fixture()) {
            byte[] oversized = new byte[RemoteXrossDbClient.MAX_RESPONSE_BYTES + 1];
            fixture.server.createContext("/health", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(oversized);
                }
            });
            fixture.start();
            assertThrows(XrossDbException.class, fixture.client(0)::verifyConnection);
        }
    }

    @Test
    void rejectsDeclaredOversizeWithoutWaitingForBody() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.server.createContext("/health", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, RemoteXrossDbClient.MAX_RESPONSE_BYTES + 1L);
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    fixture.awaitRelease();
                }
            });
            fixture.start();
            XrossDbException failure = assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> assertThrows(XrossDbException.class, fixture.client(0)::verifyConnection));
            assertTrue(failure.getCause().getMessage().contains("maximum allowed size"));
        }
    }

    @Test
    void bodyDeadlineCoversStalledChunkedResponseAndClientRemainsUsable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            AtomicInteger requests = new AtomicInteger();
            fixture.server.createContext("/health", exchange -> {
                if (requests.incrementAndGet() == 1) {
                    fixture.stall(exchange);
                } else {
                    try (exchange) {
                        byte[] health = "{\"status\":\"ok\",\"protocolVersion\":1}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, health.length);
                        exchange.getResponseBody().write(health);
                    }
                }
            });
            fixture.start();
            RemoteXrossDbClient client = fixture.client(0);
            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> assertThrows(XrossDbException.class, client::verifyConnection));
            client.verifyConnection();
            assertEquals(2, requests.get());
        }
    }

    @Test
    void stalledReadRetriesButMutationsDoNotRetry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            AtomicInteger reads = new AtomicInteger();
            AtomicInteger writes = new AtomicInteger();
            AtomicInteger deletes = new AtomicInteger();
            AtomicInteger batches = new AtomicInteger();
            fixture.server.createContext("/v1/records/read", exchange -> {
                reads.incrementAndGet();
                fixture.stall(exchange);
            });
            fixture.server.createContext("/v1/records/write", exchange -> {
                writes.incrementAndGet();
                fixture.stall(exchange);
            });
            fixture.server.createContext("/v1/records/delete", exchange -> {
                deletes.incrementAndGet();
                fixture.stall(exchange);
            });
            fixture.server.createContext("/v1/records/batch", exchange -> {
                batches.incrementAndGet();
                fixture.stall(exchange);
            });
            fixture.start();
            RemoteXrossDbClient client = fixture.client(1);
            var payload = JsonNodeFactory.instance.objectNode();
            assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
                assertThrows(XrossDbException.class, () -> client.read(KEY));
                assertThrows(XrossDbException.class, () -> client.write(KEY, payload, -1));
                assertThrows(XrossDbException.class, () -> client.delete(KEY, -1));
                assertThrows(XrossDbException.class, () -> client.applyBatch(List.of(XrossDbMutation.delete(KEY, -1))));
            });
            assertEquals(2, reads.get());
            assertEquals(1, writes.get());
            assertEquals(1, deletes.get());
            assertEquals(1, batches.get());
        }
    }

    @Test
    void interruptCancelsStalledRequestRestoresFlagAndDoesNotRetry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            AtomicInteger requests = new AtomicInteger();
            fixture.server.createContext("/health", exchange -> {
                requests.incrementAndGet();
                fixture.stall(exchange);
            });
            fixture.start();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            RemoteXrossDbClient client = fixture.client(2, Duration.ofSeconds(10));
            Thread reader = new Thread(() -> {
                try {
                    client.verifyConnection();
                } catch (Throwable exception) {
                    failure.set(exception);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            reader.setDaemon(true);
            reader.start();
            try {
                assertTrue(fixture.started.await(2, TimeUnit.SECONDS));
                reader.interrupt();
                reader.join(2000);
                assertFalse(reader.isAlive());
                assertInstanceOf(XrossDbException.class, failure.get());
                assertTrue(interrupted.get());
                assertEquals(1, requests.get());
            } finally {
                reader.interrupt();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);

        Fixture() throws IOException {
            server.setExecutor(executor);
        }

        void start() {
            server.start();
        }

        RemoteXrossDbClient client(int retries) {
            return client(retries, Duration.ofMillis(300));
        }

        RemoteXrossDbClient client(int retries, Duration timeout) {
            return new RemoteXrossDbClient(XrossDbConfiguration.builder()
                    .backend(XrossDbBackend.MEMORY)
                    .serverUrl("http://127.0.0.1")
                    .port(server.getAddress().getPort())
                    .authToken("x".repeat(32))
                    .readRetryCount(retries)
                    .requestTimeout(timeout)
                    .build());
        }

        void stall(HttpExchange exchange) throws IOException {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
                started.countDown();
                awaitRelease();
            }
        }

        void awaitRelease() {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
