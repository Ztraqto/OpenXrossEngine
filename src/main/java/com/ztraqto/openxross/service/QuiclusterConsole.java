package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbRecord;
import com.ztraqto.openxross.runtime.cluster.QuiclusterRequests;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.container.Container;
import net.dv8tion.jda.api.components.textdisplay.TextDisplay;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.sharding.ShardManager;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/** Console-only, administrator-authorized approval of remote enrollment. */
final class QuiclusterConsole extends ListenerAdapter implements AutoCloseable {
    private static final String PREFIX = "xross-quicluster:";
    private static final String LEGACY_PREFIX = "xross-quick-join:";
    private final XrossConsoleService console;
    private final XrossEngine engine;
    private final XrossDbClient database;
    private final ShardManager shards;
    private final String applicationId;
    private final QuiclusterRequests requests;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Xross-Quicluster");
        thread.setDaemon(true);
        return thread;
    });

    QuiclusterConsole(XrossConsoleService console, XrossEngine engine, XrossDbClient database, ShardManager shards, String applicationId) {
        this.console = console;
        this.engine = engine;
        this.database = database;
        this.shards = shards;
        this.applicationId = applicationId;
        this.requests = new QuiclusterRequests(database, System::currentTimeMillis);
        shards.addEventListener(this);
        executor.scheduleWithFixedDelay(this::poll, 0, 5, TimeUnit.SECONDS);
    }

    private void poll() {
        try {
            var cluster = engine.getConfiguration().cluster();
            if (!cluster.autoManaged()) return;
            requests.advertiseCluster(applicationId, cluster.clusterId());
            requests.requireUniqueCluster(applicationId, cluster.clusterId());
            var channel = shards.getTextChannelById(console.getChannelId());
            if (channel == null) return;
            for (var request : requests.pending(applicationId)) {
                if (request.createdAt() + 10_000 > System.currentTimeMillis()) continue;
                XrossDbKey noticeKey = new XrossDbKey("xross-quick-join", "notices", request.id());
                var current = database.read(noticeKey);
                long now = System.currentTimeMillis();
                if (current.isPresent() && current.get().payload().path("retryAt").asLong() > now) continue;
                XrossDbRecord claim = database.write(noticeKey, mapper.createObjectNode().put("retryAt", now + 30_000), current.map(XrossDbRecord::revision).orElse(0L));
                var card = Container.of(TextDisplay.of("## Xross Quicluster\nA new machine requests to join this bot's AUTO cluster.\nRequest: `" + request.id() + "`\nCompare this ID with the new machine before approving. Expires <t:" + request.expiresAt() / 1000 + ":R>. The bot token must be configured locally on that machine."),
                        ActionRow.of(Button.primary(PREFIX + request.id(), "Set node ID and approve")));
                channel.sendMessageComponents(card).useComponentsV2(true).queue(message -> {
                    try {
                        database.write(noticeKey, mapper.createObjectNode().put("retryAt", request.expiresAt()).put("messageId", message.getId()), claim.revision());
                    } catch (RuntimeException failure) {
                        LoggerFactory.getLogger(QuiclusterConsole.class).debug("Quicluster notice receipt update failed", failure);
                    }
                }, failure -> LoggerFactory.getLogger(QuiclusterConsole.class).warn("Quicluster console delivery failed; will retry", failure));
            }
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(QuiclusterConsole.class).debug("Quicluster poll deferred", failure);
        }
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (requestId(event.getComponentId()) == null) return;
        if (!authorized(event.getUser().getIdLong(), event.getChannel().getIdLong())) {
            event.reply("Only bot administrators in the bound Xross Console can approve Quicluster.").setEphemeral(true).queue();
            return;
        }
        event.replyModal(Modal.create(event.getComponentId(), "Xross Quicluster")
                .addComponents(Label.of("Unique node ID (lowercase)", TextInput.create("node-id", TextInputStyle.SHORT).setRequired(true).setMinLength(1).setMaxLength(128).build())).build()).queue();
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (requestId(event.getModalId()) == null) return;
        if (!authorized(event.getUser().getIdLong(), event.getChannel().getIdLong())) {
            event.reply("Only bot administrators in the bound Xross Console can approve Quicluster.").setEphemeral(true).queue();
            return;
        }
        var input = event.getValue("node-id");
        if (input == null) {
            event.reply("Node ID is required.").setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(hook -> executor.execute(() -> {
            try {
                var cluster = engine.getConfiguration().cluster();
                requests.approve(requestId(event.getModalId()), applicationId, input.getAsString().trim(), cluster);
                hook.editOriginal("Approved. The new machine will join the existing AUTO cluster and receive its shard assignment.").queue();
            } catch (IllegalArgumentException | IllegalStateException failure) {
                hook.editOriginal(failure.getMessage()).queue();
            } catch (RuntimeException failure) {
                hook.editOriginal("Approval could not be committed. Retry; the request may already have been approved.").queue();
            }
        }));
    }

    static String requestId(String componentId) {
        if (componentId.startsWith(PREFIX)) return componentId.substring(PREFIX.length());
        if (componentId.startsWith(LEGACY_PREFIX)) return componentId.substring(LEGACY_PREFIX.length());
        return null;
    }

    private boolean authorized(long userId, long channelId) {
        return engine.getConfiguration().cluster().autoManaged() && channelId == console.getChannelId() && console.isAdministrator(userId);
    }

    @Override
    public void close() {
        shards.removeEventListener(this);
        executor.shutdownNow();
    }
}
