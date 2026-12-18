package com.ztraqto.openxross.launcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorRecoveryConsoleTest {
    @Test void reportsAndRestrictsControlsToCurrentMessageAndAdministrators() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var posted = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        server.createContext("/api/oauth2/applications/@me", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, "{\"owner\":{\"id\":\"8\"},\"team\":{\"owner_user_id\":\"9\",\"members\":[{\"membership_state\":2,\"role\":\"admin\",\"user\":{\"id\":\"10\"}},{\"membership_state\":2,\"role\":\"developer\",\"user\":{\"id\":\"11\"}}]}}");
        });
        server.createContext("/api/channels/111/messages", exchange -> {
            posted.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, "{\"id\":\"222\"}");
        });
        server.start();
        var opened = new AtomicInteger();
        var closed = new AtomicInteger();
        var selected = new AtomicReference<SupervisorRecoveryConsole.Action>();
        var restartId = new AtomicReference<String>();
        var context = new SupervisorContext("fake-token", 111, 1, Set.of(7L), 1, List.of(0), false);
        var console = new SupervisorRecoveryConsole(context, action -> { selected.set(action); return true; }, HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/"), (ctx, listener) -> {
                    opened.incrementAndGet(); listener.markReady(0); return () -> closed.incrementAndGet();
                });
        try {
            assertTrue(console.start());
            assertEquals("Bot fake-token", auth.get());
            var body = new ObjectMapper().readTree(posted.get());
            assertEquals(0, body.path("allowed_mentions").path("parse").size());
            String restart = body.path("components").get(0).path("components").get(0).path("custom_id").asText();
            restartId.set(restart);
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, console.authorizedAction(restart, 111, 222, 7));
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, console.authorizedAction(restart, 111, 222, 8));
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, console.authorizedAction(restart, 111, 222, 9));
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, console.authorizedAction(restart, 111, 222, 10));
            assertNull(console.authorizedAction(restart, 111, 222, 11));
            assertNull(console.authorizedAction(restart, 111, 333, 7));
            assertNull(console.authorizedAction(restart, 444, 222, 7));
            assertNull(console.authorizedAction("supervisor:old:restart", 111, 222, 7));
            var userId = new java.util.concurrent.atomic.AtomicLong(7);
            var user = proxy(net.dv8tion.jda.api.entities.User.class, (self, method, args) -> method.getName().equals("getIdLong") ? userId.get() : null);
            var channel = proxy(net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class, (self, method, args) -> method.getName().equals("getIdLong") ? 111L : null);
            var hook = proxy(net.dv8tion.jda.api.interactions.InteractionHook.class, (self, method, args) -> null);
            var reply = proxy(net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class, (self, method, args) -> {
                if (method.getName().equals("setEphemeral")) return self;
                if (method.getName().equals("queue") && args != null && args.length > 0) {
                    @SuppressWarnings("unchecked") var success = (java.util.function.Consumer<net.dv8tion.jda.api.interactions.InteractionHook>) args[0];
                    success.accept(hook);
                }
                return null;
            });
            var button = proxy(net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction.class, (self, method, args) -> switch (method.getName()) {
                case "getComponentId" -> restart;
                case "getMessageIdLong" -> 222L;
                case "getChannel" -> channel;
                case "getUser" -> user;
                case "reply" -> reply;
                default -> null;
            });
            var jda = proxy(net.dv8tion.jda.api.JDA.class, (self, method, args) -> null);
            var event = new net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent(jda, 0, button);
            console.onEvent(event);
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, selected.get());
            selected.set(null);
            userId.set(11);
            console.onEvent(event);
            assertNull(selected.get());
            assertFalse(console.confirmShutdown(7, 1000));
            assertTrue(console.confirmShutdown(7, 2000));
            assertFalse(console.confirmShutdown(7, 50000));
            assertEquals(1, opened.get());
        } finally { console.close(); server.stop(0); }
        assertEquals(1, closed.get());
        assertNull(console.authorizedAction(restartId.get(), 111, 222, 7));
    }

    @Test void clusteredRecoveryPollsAuthorizedReactionsWithoutConnectingGateway() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var posted = new AtomicReference<String>();
        server.createContext("/api/oauth2/applications/@me", exchange -> respond(exchange, "{}"));
        server.createContext("/api/channels/111/messages", exchange -> { posted.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)); respond(exchange, "{\"id\":\"222\"}"); });
        server.createContext("/api/channels/111/messages/222/reactions", exchange -> {
            if (exchange.getRequestMethod().equals("PUT")) { respond(exchange, "{}"); return; }
            String path = exchange.getRequestURI().getPath();
            respond(exchange, path.endsWith("🔄") ? "[{\"id\":\"7\",\"bot\":false},{\"id\":\"11\",\"bot\":false},{\"id\":\"7\",\"bot\":true}]" : "[]");
        });
        server.start();
        var opened = new AtomicInteger();
        var calls = new AtomicInteger();
        var selected = new AtomicReference<SupervisorRecoveryConsole.Action>();
        var delivered = new java.util.concurrent.CountDownLatch(1);
        var console = new SupervisorRecoveryConsole(new SupervisorContext("fake-token", 111, 1, Set.of(7L), 2, List.of(0), true),
                action -> { selected.set(action); calls.incrementAndGet(); delivered.countDown(); return true; }, HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/"),
                (ctx, listener) -> { opened.incrementAndGet(); return () -> { }; });
        try {
            assertTrue(console.start());
            assertTrue(delivered.await(8, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(SupervisorRecoveryConsole.Action.RESTART, selected.get());
            Thread.sleep(3500);
            assertEquals(1, calls.get());
            assertEquals(0, opened.get());
            assertTrue(new ObjectMapper().readTree(posted.get()).path("components").isMissingNode());
        } finally { console.close(); server.stop(0); }
    }

    @Test void repliesToCommandsWithLocalizedOfflineAndMaintenanceMessages() {
        var title = new AtomicReference<String>();
        var replies = new AtomicInteger();
        var action = proxy(net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class, (self, method, args) -> switch (method.getName()) {
            case "setEphemeral" -> self;
            case "queue" -> { replies.incrementAndGet(); yield null; }
            default -> null;
        });
        var interaction = proxy(net.dv8tion.jda.api.interactions.callbacks.IReplyCallback.class, (self, method, args) -> switch (method.getName()) {
            case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.JAPANESE;
            case "replyEmbeds" -> {
                var embed = (net.dv8tion.jda.api.entities.MessageEmbed) args[0];
                title.set(embed.getTitle());
                yield action;
            }
            default -> null;
        });
        var jda = proxy(net.dv8tion.jda.api.JDA.class, (self, method, args) -> null);
        var event = new net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent(jda, 0, interaction);
        var console = new SupervisorRecoveryConsole(new SupervisorContext("fake", 0, 0, Set.of(), 1, List.of(0), false), ignored -> true);
        console.onEvent(event);
        assertEquals("現在オフラインです", title.get());
        console.setHalted(true);
        console.onEvent(event);
        assertEquals("メンテナンス中です", title.get());
        assertEquals(2, replies.get());
    }

    @Test void doesNotOfferReactionControlsWhenDiscordCannotReadReactions() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/oauth2/applications/@me", exchange -> respond(exchange, "{}"));
        server.createContext("/api/channels/111/messages", exchange -> respond(exchange, "{\"id\":\"222\"}"));
        server.createContext("/api/channels/111/messages/222/reactions", exchange -> {
            if (exchange.getRequestMethod().equals("PUT")) { respond(exchange, "{}"); return; }
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        server.start();
        var console = new SupervisorRecoveryConsole(new SupervisorContext("fake-token", 111, 1, Set.of(7L), 2, List.of(0), true),
                ignored -> true, HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/"),
                (ctx, listener) -> { throw new AssertionError("Gateway must not start"); });
        try { assertFalse(console.start()); }
        finally { console.close(); server.stop(0); }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String value) throws java.io.IOException {
        byte[] body = value.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var output = exchange.getResponseBody()) { output.write(body); }
    }
}
