package com.ztraqto.openxross.core.eeob;

import com.ztraqto.openxross.XrossEngine;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.sharding.ShardManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Sends the EEOB change notice to the bot administrators by DM. Recipients are the
 * administrators of the previous generation plus the current ones, so an attacker
 * who swaps {@code discord.administratorIds} cannot silence the notice.
 */
final class EeobNotifier {
    private static final Logger logger = LoggerFactory.getLogger("OpenXross.EEOB");

    private EeobNotifier() {
    }

    static void deliver(XrossEngine engine, EeobNotice notice) {
        Set<Long> recipients = new LinkedHashSet<>();
        for (String id : notice.recipientIds()) {
            try {
                recipients.add(Long.parseLong(id));
            } catch (NumberFormatException ignored) {
                // Filtered when the state was written.
            }
        }
        if (engine.getConfiguration() != null) recipients.addAll(engine.getConfiguration().botAdministratorIds());
        ShardManager shards = engine.getShardManager();
        if (shards == null || recipients.isEmpty()) {
            logger.warn("EEOB change notice was not sent by DM ({}); it is in the log and {}/audit.log.",
                    shards == null ? "no Discord runtime" : "no discord.administratorIds configured",
                    EeobStore.STORE_DIRECTORY);
            return;
        }
        String text = notice.message();
        for (long id : recipients) {
            shards.retrieveUserById(id)
                    .flatMap(User::openPrivateChannel)
                    .flatMap(channel -> channel.sendMessage(text)
                            .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)))
                    .queue(
                            ignored -> logger.info("EEOB change notice sent to administrator {}.", id),
                            failure -> logger.warn("EEOB change notice could not be sent to administrator {}: {}",
                                    id, failure.getClass().getSimpleName()));
        }
    }
}
