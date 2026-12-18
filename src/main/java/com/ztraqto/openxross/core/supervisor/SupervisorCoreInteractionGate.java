package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.shard.XrossShardWorkTracker;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.callbacks.IAutoCompleteCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Objects;

/** Gates synchronous core interaction dispatch while a shard is draining. */
public final class SupervisorCoreInteractionGate implements EventListener {
    private static final Logger LOG = LoggerFactory.getLogger(SupervisorCoreInteractionGate.class);
    private final XrossShardWorkTracker work;
    private final List<EventListener> listeners;

    public SupervisorCoreInteractionGate(XrossShardWorkTracker work, List<EventListener> listeners) {
        this.work = Objects.requireNonNull(work);
        this.listeners = List.copyOf(listeners);
    }

    @Override public void onEvent(GenericEvent event) {
        if (!(event instanceof GenericInteractionCreateEvent interaction) || !isCoreInteraction(event)) {
            dispatch(event);
            return;
        }
        var ticket = work.beginSupervisorCore(event.getJDA().getShardInfo().getShardId());
        if (ticket == null) {
            reject(interaction);
            return;
        }
        try (ticket) { dispatch(event); }
    }

    private boolean isCoreInteraction(GenericEvent event) {
        if (event instanceof net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent) return true;
        if (!(event instanceof net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent button)) return false;
        String id = button.getComponentId();
        return id.startsWith("xpa:") || id.startsWith("xhelp:") ||
                id.equals(com.ztraqto.openxross.core.command.EditorLinkResponse.RELOAD_GUILD) ||
                id.equals(com.ztraqto.openxross.core.command.EditorLinkResponse.RELOAD_USER) ||
                id.equals(com.ztraqto.openxross.core.command.EditorLinkResponse.RELOAD_ADMIN);
    }

    private void dispatch(GenericEvent event) {
        for (EventListener listener : listeners) {
            try { listener.onEvent(event); }
            catch (RuntimeException failure) { LOG.warn("Core interaction listener failed", failure); }
        }
    }

    private void reject(GenericInteractionCreateEvent event) {
        try {
            var interaction = event.getInteraction();
            if (interaction instanceof IAutoCompleteCallback autocomplete) autocomplete.replyChoices(List.of()).queue();
            else if (interaction instanceof IReplyCallback reply) reply.reply("Engine is updating. Please try again shortly.").setEphemeral(true).queue();
        } catch (RuntimeException failure) {
            LOG.debug("Could not acknowledge an interaction during shard drain", failure);
        }
    }
}
