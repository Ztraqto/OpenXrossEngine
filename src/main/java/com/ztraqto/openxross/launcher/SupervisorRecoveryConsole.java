package com.ztraqto.openxross.launcher;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.DiscordLocale;
import net.dv8tion.jda.api.interactions.callbacks.IAutoCompleteCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.sharding.ShardManager;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Discord recovery connection, created only while a standalone Engine is stopped. */
final class SupervisorRecoveryConsole extends ListenerAdapter implements SupervisorRecovery {
    enum Action { RESTART, PREVIOUS, HALT, SHUTDOWN }
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SupervisorContext context;
    private final Predicate<Action> actions;
    private final HttpClient http;
    private final URI api;
    private final GatewayFactory gateways;
    private final String nonce = UUID.randomUUID().toString().replace("-", "");
    private final ConcurrentHashMap<Long, Long> shutdownConfirmations = new ConcurrentHashMap<>();
    private volatile AutoCloseable gateway;
    private volatile long reportId;
    private volatile boolean halted;
    private final java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);
    private final Object actionLock = new Object();
    private volatile Set<Long> administrators;
    private final java.util.Map<Action, String> reactionEmoji = java.util.Map.of(
            Action.RESTART, "🔄", Action.PREVIOUS, "⏮", Action.HALT, "⏸", Action.SHUTDOWN, "⏹");
    private final java.util.Map<Action, Set<Long>> seenReactions = new java.util.EnumMap<>(Action.class);
    private volatile java.util.concurrent.ScheduledExecutorService reactionPoller;
    private volatile java.util.concurrent.ScheduledExecutorService administratorRefresh;
    private final java.util.concurrent.CountDownLatch ready;
    private long replyWindow;
    private int replyCount;

    SupervisorRecoveryConsole(SupervisorContext context, Predicate<Action> actions) {
        this(context, actions, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), URI.create("https://discord.com/api/v10/"), SupervisorRecoveryConsole::openGateway);
    }

    SupervisorRecoveryConsole(SupervisorContext context, Predicate<Action> actions, HttpClient http, URI api, GatewayFactory gateways) {
        this.context = context;
        this.actions = actions;
        this.http = http;
        this.api = api;
        this.gateways = gateways;
        this.administrators = context.configuredAdministrators();
        this.ready = new java.util.concurrent.CountDownLatch(1);
    }

    @FunctionalInterface interface GatewayFactory {
        AutoCloseable open(SupervisorContext context, SupervisorRecoveryConsole listener) throws Exception;
    }

    @Override public boolean start() {
        if (!context.usable()) return false;
        boolean gatewayAllowed = !context.clustered() && context.shardIds().size() == context.totalShards();
        try { administrators = fetchAdministrators(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        catch (Exception failure) { System.err.println("Supervisor: application administrators could not be refreshed; configured administrators remain available."); }
        boolean controlPossible = gatewayAllowed && context.consoleChannelId() > 0 && context.consoleGuildId() > 0 &&
                !administrators.isEmpty() && context.shardIds().contains((int) ((context.consoleGuildId() >>> 22) % context.totalShards()));
        boolean reactionControl = !gatewayAllowed && context.consoleChannelId() > 0 && !administrators.isEmpty();
        if (context.consoleChannelId() > 0) {
            try { reportId = postReport(controlPossible, reactionControl); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            catch (Exception failure) { System.err.println("Supervisor: could not send the recovery report (" + failure.getClass().getSimpleName() + ")."); }
        }
        if (!gatewayAllowed) {
            System.err.println("Supervisor: offline Gateway is disabled for shared or partial shard ownership.");
            boolean available = reactionControl && reportId > 0 && startReactionPolling();
            if (available) startAdministratorRefresh();
            return available;
        }
        try {
            gateway = gateways.open(context, this);
            if (controlPossible && reportId > 0 && !ready.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("Supervisor: offline Gateway did not become ready.");
                return false;
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("Supervisor: offline Gateway could not start (" + failure.getClass().getSimpleName() + ").");
            return false;
        }
        boolean available = controlPossible && reportId > 0;
        if (available) startAdministratorRefresh();
        return available;
    }

    @Override public void onReady(net.dv8tion.jda.api.events.session.ReadyEvent event) {
        markReady(event.getJDA().getShardInfo().getShardId());
    }

    void markReady(int shardId) {
        if (context.consoleGuildId() > 0 && shardId == (int) ((context.consoleGuildId() >>> 22) % context.totalShards())) ready.countDown();
    }

    private Set<Long> fetchAdministrators() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(api.resolve("oauth2/applications/@me"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + context.token()).GET().build();
        HttpResponse<byte[]> response = boundedRequest(request);
        if (response.statusCode() != 200) throw new IOException("Discord administrator lookup failed");
        {
            JsonNode root = JSON.readTree(response.body());
            if (root == null || !root.isObject()) throw new IOException("Invalid Discord administrator response");
            Set<Long> result = new java.util.HashSet<>(context.configuredAdministrators());
            addId(result, root.path("owner").path("id"));
            JsonNode team = root.path("team");
            addId(result, team.path("owner_user_id"));
            for (JsonNode member : team.path("members")) {
                String role = member.path("role").asText();
                if (member.path("membership_state").asInt() == 2 && (role.equalsIgnoreCase("admin") || role.equalsIgnoreCase("owner"))) {
                    addId(result, member.path("user").path("id"));
                }
            }
            return Set.copyOf(result);
        }
    }

    private static void addId(Set<Long> result, JsonNode value) {
        String id = value.asText();
        if (id.matches("[0-9]{1,19}")) {
            try { long parsed = Long.parseLong(id); if (parsed > 0) result.add(parsed); } catch (NumberFormatException ignored) { }
        }
    }

    private static AutoCloseable openGateway(SupervisorContext context, SupervisorRecoveryConsole listener) {
        ShardManager manager = DefaultShardManagerBuilder.createLight(context.token(), List.of())
                .setShardsTotal(context.totalShards()).setShards(context.shardIds())
                .setEnableShutdownHook(false).setUseShutdownNow(true).addEventListeners(listener).build();
        return () -> {
            List<JDA> shards = List.copyOf(manager.getShards());
            manager.shutdown();
            for (JDA shard : shards) {
                try {
                    if (!shard.awaitShutdown(Duration.ofSeconds(10))) {
                        shard.shutdownNow();
                        if (!shard.awaitShutdown(Duration.ofSeconds(5))) throw new IllegalStateException("Offline Gateway shard did not stop");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    shard.shutdownNow();
                    throw new IllegalStateException("Interrupted while stopping offline Gateway", interrupted);
                }
            }
        };
    }

    private long postReport(boolean withButtons, boolean withReactions) throws IOException, InterruptedException {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("content", withButtons ? "Supervisor: Engine stopped unexpectedly. An administrator can select a recovery action." : withReactions ?
                "Supervisor: Engine stopped. Administrators: 🔄 restart, ⏮ previous generation, ⏸ keep stopped, ⏹ stop Supervisor. To confirm stopping Supervisor, remove and add ⏹ again within 30 seconds." :
                "Supervisor: Engine stopped unexpectedly. Discord recovery controls are unavailable on this node.");
        payload.putObject("allowed_mentions").putArray("parse");
        if (withButtons) {
            ArrayNode buttons = payload.putArray("components").addObject().put("type", 1).putArray("components");
            button(buttons, "Restart Engine", "restart", 1);
            button(buttons, "Previous generation", "previous", 2);
            button(buttons, "Keep stopped", "halt", 2);
            button(buttons, "Stop Supervisor", "shutdown", 4);
        }
        HttpRequest request = HttpRequest.newBuilder(api.resolve("channels/" + context.consoleChannelId() + "/messages"))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + context.token())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build();
        HttpResponse<byte[]> response = boundedRequest(request);
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IOException("Discord report failed");
        {
            JsonNode result = JSON.readTree(response.body());
            if (result == null || !result.isObject()) throw new IOException("Invalid Discord report response");
            String id = result.path("id").asText();
            if (!id.matches("[0-9]{1,19}")) throw new IOException("Invalid Discord report ID");
            return Long.parseLong(id);
        }
    }

    private HttpResponse<byte[]> boundedRequest(HttpRequest request) throws IOException, InterruptedException {
        var future = http.sendAsync(request, ignored -> new LimitedBody());
        try { return future.get(12, java.util.concurrent.TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException timeout) { future.cancel(true); throw new IOException("Discord request timed out", timeout); }
        catch (java.util.concurrent.ExecutionException failure) { throw new IOException("Discord request failed", failure.getCause()); }
        catch (InterruptedException interrupted) { future.cancel(true); throw interrupted; }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private static final int LIMIT = 1_048_576;
        private final java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        private final java.util.concurrent.CompletableFuture<byte[]> body = new java.util.concurrent.CompletableFuture<>();
        private java.util.concurrent.Flow.Subscription subscription;
        @Override public java.util.concurrent.CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<java.nio.ByteBuffer> buffers) {
            for (java.nio.ByteBuffer buffer : buffers) {
                if (buffer.remaining() > LIMIT - output.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Discord response exceeded the size limit"));
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(output.toByteArray()); }
    }

    private void button(ArrayNode buttons, String label, String action, int style) {
        buttons.addObject().put("type", 2).put("style", style).put("label", label).put("custom_id", "supervisor:" + nonce + ":" + action);
    }

    private boolean startReactionPolling() {
        Set<Action> enabled = java.util.EnumSet.noneOf(Action.class);
        for (Action action : Action.values()) {
            try {
                HttpRequest request = authorizedRequest(reactionPath(action) + "/@me").PUT(HttpRequest.BodyPublishers.noBody()).build();
                HttpResponse<byte[]> response = boundedRequest(request);
                if (response.statusCode() >= 200 && response.statusCode() < 300) enabled.add(action);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            } catch (IOException failure) {
                System.err.println("Supervisor: could not add a recovery reaction.");
            }
        }
        if (enabled.isEmpty()) return false;
        for (var iterator = enabled.iterator(); iterator.hasNext();) {
            Action action = iterator.next();
            try { reactionUsers(action); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            catch (IOException failure) { iterator.remove(); }
        }
        if (enabled.isEmpty()) return false;
        if (enabled.size() < reactionEmoji.size()) notice("Some Supervisor recovery reactions are unavailable; use one of the reactions shown on this report.");
        reactionPoller = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Supervisor-RecoveryReactions");
            thread.setDaemon(true);
            return thread;
        });
        reactionPoller.scheduleWithFixedDelay(() -> pollReactions(enabled), 0, 3, java.util.concurrent.TimeUnit.SECONDS);
        return true;
    }

    private void startAdministratorRefresh() {
        administratorRefresh = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Supervisor-RecoveryAdministrators");
            thread.setDaemon(true);
            return thread;
        });
        administratorRefresh.scheduleWithFixedDelay(() -> {
            if (!active.get()) return;
            try { administrators = fetchAdministrators(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            catch (IOException failure) { administrators = context.configuredAdministrators(); }
        }, 60, 60, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void pollReactions(Set<Action> enabled) {
        if (!active.get()) return;
        for (Action action : enabled) {
            if (!active.get() || Thread.currentThread().isInterrupted()) return;
            try {
                Set<Long> current = reactionUsers(action);
                Set<Long> previous = seenReactions.getOrDefault(action, Set.of());
                seenReactions.put(action, current);
                for (long user : current) {
                    if (previous.contains(user) || !administrators.contains(user)) continue;
                    if (action == Action.SHUTDOWN && !confirmShutdown(user, System.currentTimeMillis())) {
                        notice("Remove and add the stop reaction again within 30 seconds to confirm stopping Supervisor.");
                        continue;
                    }
                    boolean accepted;
                    synchronized (actionLock) { accepted = active.get() && administrators.contains(user) && actions.test(action); }
                    if (!accepted && active.get()) notice("Another recovery action is already pending.");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception failure) {
                System.err.println("Supervisor: could not poll recovery reactions (" + failure.getClass().getSimpleName() + ").");
            }
        }
    }

    private Set<Long> reactionUsers(Action action) throws IOException, InterruptedException {
        Set<Long> users = new java.util.HashSet<>();
        String after = null;
        for (int page = 0; page < 10; page++) {
            String path = reactionPath(action) + "?limit=100" + (after == null ? "" : "&after=" + after);
            HttpResponse<byte[]> response = boundedRequest(authorizedRequest(path).GET().build());
            if (response.statusCode() != 200) throw new IOException("Discord reaction lookup failed");
            JsonNode entries = JSON.readTree(response.body());
            if (entries == null || !entries.isArray()) throw new IOException("Invalid Discord reaction response");
            String last = null;
            for (JsonNode user : entries) {
                String id = user.path("id").asText();
                if (!id.matches("[0-9]{1,19}")) continue;
                last = id;
                if (!user.path("bot").asBoolean(false)) addId(users, user.path("id"));
            }
            if (entries.size() < 100) return Set.copyOf(users);
            if (last == null || last.equals(after)) throw new IOException("Invalid Discord reaction pagination");
            after = last;
        }
        throw new IOException("Discord reaction list exceeds the recovery limit");
    }

    private String reactionPath(Action action) {
        String emoji = java.net.URLEncoder.encode(reactionEmoji.get(action), java.nio.charset.StandardCharsets.UTF_8);
        return "channels/" + context.consoleChannelId() + "/messages/" + reportId + "/reactions/" + emoji;
    }

    private HttpRequest.Builder authorizedRequest(String path) {
        return HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + context.token());
    }

    @Override public void onGenericInteractionCreate(GenericInteractionCreateEvent event) {
        if (!active.get()) return;
        var interaction = event.getInteraction();
        if (interaction instanceof ButtonInteraction button && button.getComponentId().startsWith("supervisor:")) {
            handleButton(button);
            return;
        }
        if (!allowReply()) return;
        if (interaction instanceof IAutoCompleteCallback autocomplete) {
            autocomplete.replyChoices(List.of()).queue();
        } else if (interaction instanceof IReplyCallback reply) {
            boolean japanese = interaction.getUserLocale() == DiscordLocale.JAPANESE;
            String title = japanese ? (halted ? "メンテナンス中です" : "現在オフラインです") : (halted ? "Maintenance in progress" : "The bot is currently offline");
            String description = japanese ? "しばらくしてから再度お試しください。" : "Please try again later.";
            reply.replyEmbeds(new EmbedBuilder().setTitle(title).setDescription(description).setColor(0xe7a83e).build()).setEphemeral(true).queue();
        }
    }

    private void handleButton(ButtonInteraction button) {
        Action action = authorizedAction(button.getComponentId(), button.getChannel().getIdLong(), button.getMessageIdLong(), button.getUser().getIdLong());
        if (action == null) {
            button.reply("This recovery action is unavailable or you are not authorized.").setEphemeral(true).queue();
            return;
        }
        if (action == Action.SHUTDOWN && !confirmShutdown(button.getUser().getIdLong(), System.currentTimeMillis())) {
            button.reply("Click Stop Supervisor again within 30 seconds to confirm.").setEphemeral(true).queue();
            return;
        }
        button.reply("Submitting recovery action.").setEphemeral(true).queue(hook -> {
            boolean accepted;
            synchronized (actionLock) { accepted = active.get() && administrators.contains(button.getUser().getIdLong()) && actions.test(action); }
            if (!accepted) hook.sendMessage("This recovery action is no longer available or another action is pending.").setEphemeral(true).queue();
        }, ignored -> { });
    }

    Action authorizedAction(String id, long channel, long message, long user) {
        if (!active.get() || reportId <= 0 || channel != context.consoleChannelId() || message != reportId || !administrators.contains(user)) return null;
        String prefix = "supervisor:" + nonce + ":";
        if (!id.startsWith(prefix)) return null;
        return switch (id.substring(prefix.length())) {
            case "restart" -> Action.RESTART;
            case "previous" -> Action.PREVIOUS;
            case "halt" -> Action.HALT;
            case "shutdown" -> Action.SHUTDOWN;
            default -> null;
        };
    }

    boolean confirmShutdown(long user, long now) {
        Long prior = shutdownConfirmations.remove(user);
        if (prior != null && now >= prior && now - prior <= 30000) return true;
        shutdownConfirmations.put(user, now);
        return false;
    }

    private synchronized boolean allowReply() {
        long second = System.currentTimeMillis() / 1000;
        if (replyWindow != second) { replyWindow = second; replyCount = 0; }
        return ++replyCount <= 40;
    }

    @Override public void setHalted(boolean value) { halted = value; }

    @Override public void notice(String message) {
        if (context.consoleChannelId() <= 0) return;
        try {
            ObjectNode payload = JSON.createObjectNode().put("content", message);
            payload.putObject("allowed_mentions").putArray("parse");
            HttpRequest request = HttpRequest.newBuilder(api.resolve("channels/" + context.consoleChannelId() + "/messages"))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + context.token()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build();
            HttpResponse<byte[]> response = boundedRequest(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IOException("Discord notice failed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            System.err.println("Supervisor: could not send a recovery notice.");
        }
    }

    @Override public void close() {
        synchronized (actionLock) { active.set(false); }
        var poller = reactionPoller;
        reactionPoller = null;
        if (poller != null) {
            poller.shutdownNow();
            try {
                if (!poller.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Recovery reaction polling did not stop");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while stopping recovery reaction polling", interrupted);
            }
        }
        var refresh = administratorRefresh;
        administratorRefresh = null;
        if (refresh != null) {
            refresh.shutdownNow();
            try {
                if (!refresh.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Recovery administrator refresh did not stop");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while stopping recovery administrator refresh", interrupted);
            }
        }
        AutoCloseable manager = gateway;
        gateway = null;
        if (manager != null) {
            try { manager.close(); } catch (Exception failure) { throw new IllegalStateException("Offline Gateway could not be stopped", failure); }
        }
        if (reportId > 0) {
            try {
                ObjectNode payload = JSON.createObjectNode().put("content", "Supervisor: this recovery report is no longer active.");
                payload.putArray("components");
                payload.putObject("allowed_mentions").putArray("parse");
                HttpRequest request = HttpRequest.newBuilder(api.resolve("channels/" + context.consoleChannelId() + "/messages/" + reportId))
                        .timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + context.token()).header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build();
                HttpResponse<byte[]> response = boundedRequest(request);
                if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IOException("Discord report update failed");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException failure) {
                System.err.println("Supervisor: could not retire the recovery report.");
            }
        }
    }
}
