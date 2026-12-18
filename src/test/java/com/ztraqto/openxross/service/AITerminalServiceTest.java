package com.ztraqto.openxross.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AITerminalServiceTest {

    @TempDir
    Path temporaryDirectory;

    private HttpServer server;
    private AITerminalService service;
    private ExecutorService serverWorkers;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverWorkers = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(serverWorkers);
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        if (service != null) {
            service.shutdown();
        }
        if (server != null) {
            server.stop(0);
        }
        serverWorkers.shutdownNow();
    }

    @Test
    void readsCompletedAiReportResponse() throws Exception {
        server.createContext("/v1/chat/completions", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(body.contains("system instruction"));
            assertTrue(body.contains("user prompt"));
            assertTrue(body.contains("\"stream\":false"));
            assertTrue(body.contains("\"chat_template_kwargs\":{\"enable_thinking\":false}"));
            assertTrue(body.contains("Required fields: schemaVersion(integer, always 1)"));
            assertTrue(body.contains("category must be NONE or one of the allowed categories"));
            assertTrue(body.contains("/no_think"));
            assertTrue(body.contains("\"max_tokens\":512"));
            assertTrue(body.contains("\"response_format\":{\"type\":\"json_schema\""));
            assertTrue(body.contains("\"additionalProperties\":false"));
            assertTrue(body.contains("\"pattern\":\"^[A-Z][A-Z0-9_]{0,31}$\""));
            assertTrue(body.contains("\"type\":\"image_url\""));
            assertTrue(body.contains("data:image/png;base64,AA=="));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write("{\"choices\":[{\"message\":{\"content\":\"Hello\"}}]}"
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        writeSettings(server.getAddress().getPort(), "ai-report-internal-nano", 0, 60, 1, 10);
        service = new AITerminalService(temporaryDirectory.resolve("xecute.aits.settings.json"));
        service.init(null);

        AIChat chat = service.promptComplete("ai-report-internal-nano", "system instruction", "user prompt", "data:image/png;base64,AA==");
        assertEquals("Hello", chat.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(AIChat.Status.COMPLETED, chat.status());
        assertEquals("Hello", chat.text());
    }

    @Test
    void rejectsReasoningOnlyResponsesAsEmpty() throws Exception {
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write("{\"choices\":[{\"message\":{\"reasoning_content\":\"thinking\",\"content\":\"\"}}]}"
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        writeSettings(server.getAddress().getPort(), "ai-report-internal-nano", 0, 60, 1, 10);
        service = new AITerminalService(temporaryDirectory.resolve("xecute.aits.settings.json"));
        service.init(null);

        AIChat chat = service.promptComplete("ai-report-internal-nano", "system", "prompt", null);
        ExecutionException exception = assertThrows(ExecutionException.class,
                () -> chat.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        AIChat.Failure failure = (AIChat.Failure) exception.getCause();
        assertEquals("EMPTY_RESPONSE", failure.error().code());
        assertTrue(failure.error().message().contains("reasoning content"));
    }

    @Test
    void timesOutAnOpenEventStream() throws Exception {
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                writeEvent(output, "{\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking\"}}]}");
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.start();
        writeSettings(server.getAddress().getPort(), "local", 0, 60, 1, 10, 1);
        service = new AITerminalService(temporaryDirectory.resolve("xecute.aits.settings.json"));
        service.init(null);

        AIChat chat = service.prompt("local", "system", "prompt");
        ExecutionException exception = assertThrows(ExecutionException.class,
                () -> chat.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        AIChat.Failure failure = (AIChat.Failure) exception.getCause();
        assertEquals("REQUEST_TIMEOUT", failure.error().code());
    }

    @Test
    void rateLimitedRequestsRemainVisibleInTheProfileQueue() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger requestCount = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            int current = requestCount.incrementAndGet();
            if (current == 1) {
                firstStarted.countDown();
                try {
                    releaseFirst.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                writeEvent(output, "{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}");
                output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        writeSettings(server.getAddress().getPort(), "local", 1, 1, 1, 5);
        service = new AITerminalService(temporaryDirectory.resolve("xecute.aits.settings.json"));
        service.init(null);

        AIChat first = service.prompt("local", "", "first");
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
        AIChat second = service.prompt("local", "", "second");
        assertEquals(1, service.getQueuedPrompts("local").size());
        assertEquals(second.id(), service.getQueuedPrompts("local").get(0).chatId());
        assertEquals(AIQueuedPrompt.QueueReason.RATE_LIMIT,
                service.getQueuedPrompts("local").get(0).reason());

        releaseFirst.countDown();
        assertEquals("ok", first.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals("ok", second.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(2, requestCount.get());
    }

    @Test
    void stalledHttpErrorTimesOutAndReleasesTheOnlyWorker() throws Exception {
        AtomicInteger received = new AtomicInteger();
        CountDownLatch errorStarted = new CountDownLatch(1);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try (exchange) {
                if (received.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(429, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    errorStarted.countDown();
                    awaitRelease();
                } else {
                    exchange.sendResponseHeaders(200, 0);
                    writeEvent(exchange.getResponseBody(), "{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}");
                    writeEvent(exchange.getResponseBody(), "[DONE]");
                }
            }
        });
        initialize(1);
        AIChat first = service.prompt("local", "", "first");
        assertTrue(errorStarted.await(5, TimeUnit.SECONDS));
        AIChat second = service.prompt("local", "", "second");
        assertEquals("REQUEST_TIMEOUT", failureCode(first));
        assertEquals("ok", second.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(2, received.get());
    }

    @Test
    void rejectsOversizedChunkedJsonAndRecovers() throws Exception {
        assertRejectedResponse("{\"padding\":[" + ("\"" + "x".repeat(20000) + "\",").repeat(110) + "0]}", false,
                "RESPONSE_TOO_LARGE");
    }

    @Test
    void declaredOversizeIsRejectedBeforeReadingAndNextRequestRuns() throws Exception {
        AtomicInteger received = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try (exchange) {
                if (received.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(200, AITerminalService.MAX_RESPONSE_BYTES + 1L);
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    awaitRelease();
                } else {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8));
                }
            }
        });
        initialize(10);
        assertEquals("RESPONSE_TOO_LARGE", failureCode(service.promptComplete("local", "", "first", null)));
        assertEquals("ok", service.promptComplete("local", "", "second", null)
                .completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }

    @Test
    void cancellationBeforeWorkerStartsReleasesActiveSlotExactlyOnce() throws Exception {
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                writeEvent(exchange.getResponseBody(), "{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}");
                writeEvent(exchange.getResponseBody(), "[DONE]");
            }
        });
        initialize(10);
        ExecutorService blockedWorker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
        CountDownLatch workerOccupied = new CountDownLatch(1);
        blockedWorker.submit(() -> {
            workerOccupied.countDown();
            awaitRelease();
        });
        assertTrue(workerOccupied.await(5, TimeUnit.SECONDS));
        var workersField = AITerminalService.class.getDeclaredField("workers");
        workersField.setAccessible(true);
        ((ExecutorService) workersField.get(service)).shutdownNow();
        workersField.set(service, blockedWorker);
        AIChat cancelled = service.prompt("local", "", "cancel before start");
        assertTrue(cancelled.cancel());
        AIChat second = service.prompt("local", "", "second");
        release.countDown();
        assertEquals("ok", second.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals("ok", service.prompt("local", "", "third").completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }

    @Test
    void rejectsOversizedUnterminatedSseLineAndRecovers() throws Exception {
        assertRejectedResponse("data: " + "x".repeat(AITerminalService.MAX_EVENT_CHARS + 1), true,
                "RESPONSE_TOO_LARGE");
    }

    @Test
    void rejectsOversizedMultiLineSseEventAndRecovers() throws Exception {
        assertRejectedResponse(("data: " + "x".repeat(20000) + "\n").repeat(54) + "\n", true,
                "RESPONSE_TOO_LARGE");
    }

    @Test
    void rejectsAccumulatedTextBeforeAppendingBeyondLimitAndRecovers() throws Exception {
        String event = "data: {\"choices\":[{\"delta\":{\"content\":\"" + "x".repeat(20000) + "\"}}]}\n\n";
        assertRejectedResponse(event.repeat(54), true, "RESPONSE_TOO_LARGE");
    }

    @Test
    void rejectsDeepJsonUsingSecureMapperAndRecovers() throws Exception {
        assertRejectedResponse("{\"padding\":" + "[".repeat(200) + "0" + "]".repeat(200) + "}", false,
                "REQUEST_FAILED");
    }

    @Test
    void globalQueueCountBudgetAndExternalProfilesAreReleasedOnCancel() throws Exception {
        CountDownLatch started = blockLocalRequest();
        initialize(30);
        AIChat blocker = service.prompt("local", "", "blocker");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        List<AIChat> queued = new ArrayList<>();
        for (int index = 1; index <= AITerminalService.MAX_QUEUED_REQUESTS; index++) {
            queued.add(external(index, "small", null));
        }
        AIChat rejected = external(1000, "small", null);
        assertEquals("QUEUE_BUDGET_EXCEEDED", failureCode(rejected));
        assertEquals(AITerminalService.MAX_QUEUED_REQUESTS + 1, service.getQueuedPrompts().size());
        assertTrue(queued.remove(0).cancel());
        AIChat accepted = external(1000, "small", null);
        assertEquals(AIChat.Status.QUEUED, accepted.status());
        assertTrue(accepted.cancel());
        queued.forEach(chat -> assertTrue(chat.cancel()));
        assertEquals(java.util.Set.of("local"), service.getQueuedPrompts().keySet());
        blocker.cancel();
    }

    @Test
    void globalQueueByteBudgetReturnsOnCancelAndRejectsHugePromptsBeforeCreatingState() throws Exception {
        CountDownLatch started = blockLocalRequest();
        initialize(30);
        AIChat blocker = service.prompt("local", "", "blocker");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        String image = "data:image/png;base64," + "A".repeat(11_999_000);
        AIChat first = external(1, "small", image);
        AIChat second = external(2, "small", image);
        assertEquals("QUEUE_BUDGET_EXCEEDED", failureCode(external(3, "small", image)));
        assertEquals(3, service.getQueuedPrompts().size());
        assertTrue(first.cancel());
        AIChat replacement = external(3, "small", image);
        assertEquals(AIChat.Status.QUEUED, replacement.status());
        assertTrue(second.cancel());
        assertTrue(replacement.cancel());
        assertThrows(IllegalArgumentException.class,
                () -> external(4, "x".repeat(AITerminalService.MAX_PROMPT_CHARS + 1), null));
        assertThrows(IllegalArgumentException.class, () -> service.promptExternal(4, "openai", "model", "secret",
                "x".repeat(AITerminalService.MAX_PROMPT_CHARS), "user", null));
        assertEquals(java.util.Set.of("local"), service.getQueuedPrompts().keySet());
        blocker.cancel();
    }

    @Test
    void externalProfilePolicyDoesNotRetainApiKeyAndRequestsKeepTheirOwnKey() throws Exception {
        CountDownLatch started = blockLocalRequest();
        initialize(30);
        AIChat blocker = service.prompt("local", "", "blocker");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        AIChat first = external(1, "first", null);
        AIChat second = service.promptExternal(1, "openai", "model", "different-key", "", "second", null);
        var field = AITerminalService.class.getDeclaredField("profileStates");
        field.setAccessible(true);
        Object state = ((java.util.Map<?, ?>) field.get(service)).get("external-openai-1");
        var profileField = state.getClass().getDeclaredField("profile");
        profileField.setAccessible(true);
        var policy = (com.ztraqto.openxross.config.AITerminalSettings.Profile) profileField.get(state);
        assertEquals(null, policy.apiKey());
        var requestsField = AITerminalService.class.getDeclaredField("requests");
        requestsField.setAccessible(true);
        var requests = (java.util.Map<?, ?>) requestsField.get(service);
        Object firstRequest = requests.get(first.id());
        var endpointField = firstRequest.getClass().getDeclaredField("endpoint");
        endpointField.setAccessible(true);
        assertEquals("secret", ((com.ztraqto.openxross.config.AITerminalSettings.Profile) endpointField.get(firstRequest)).apiKey());
        assertEquals("different-key", ((com.ztraqto.openxross.config.AITerminalSettings.Profile) endpointField.get(requests.get(second.id()))).apiKey());
        first.cancel();
        second.cancel();
        blocker.cancel();
    }

    private CountDownLatch blockLocalRequest() {
        CountDownLatch started = new CountDownLatch(1);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().flush();
                started.countDown();
                awaitRelease();
            }
        });
        return started;
    }

    private AIChat external(long guild, String prompt, String image) {
        return service.promptExternal(guild, "openai", "model", "secret", "", prompt, image);
    }

    private void initialize(int timeoutSeconds) throws IOException {
        server.start();
        writeSettings(server.getAddress().getPort(), "local", 0, 60, 1, 10, timeoutSeconds);
        service = new AITerminalService(temporaryDirectory.resolve("xecute.aits.settings.json"));
        service.init(null);
    }

    private void assertRejectedResponse(String response, boolean streaming, String code) throws Exception {
        AtomicInteger received = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                String body = received.incrementAndGet() == 1 ? response :
                        "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}";
                exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            }
        });
        initialize(10);
        AIChat first = streaming ? service.prompt("local", "", "first")
                : service.promptComplete("local", "", "first", null);
        assertEquals(code, failureCode(first));
        assertTrue(first.text().length() <= AIChat.MAX_TEXT_CHARS);
        AIChat second = service.promptComplete("local", "", "second", null);
        assertEquals("ok", second.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }

    private static String failureCode(AIChat chat) {
        ExecutionException exception = assertThrows(ExecutionException.class,
                () -> chat.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        return ((AIChat.Failure) exception.getCause()).error().code();
    }

    private void awaitRelease() {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeSettings(int port, String profile, int maxRequests, int windowSeconds,
                               int maxConcurrent, int maxQueued) throws IOException {
        writeSettings(port, profile, maxRequests, windowSeconds, maxConcurrent, maxQueued, 300);
    }

    private void writeSettings(int port, String profile, int maxRequests, int windowSeconds,
                               int maxConcurrent, int maxQueued, int requestTimeoutSeconds) throws IOException {
        Files.writeString(temporaryDirectory.resolve("xecute.aits.settings.json"), """
                {
                  "version": 1,
                  "global": {"maxConcurrentRequests": 1},
                  "profiles": {
                    "%s": {
                      "baseUrl": "http://127.0.0.1:%d/v1",
                      "model": "test-model",
                      "requestTimeoutSeconds": %d,
                      "rateLimit": {
                        "maxRequests": %d,
                        "windowSeconds": %d,
                        "maxConcurrentRequests": %d,
                        "maxQueuedRequests": %d
                      }
                    }
                  }
                }
                """.formatted(profile, port, requestTimeoutSeconds, maxRequests, windowSeconds, maxConcurrent, maxQueued));
    }

    private static void writeEvent(OutputStream output, String json) throws IOException {
        output.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }
}
