package com.ztraqto.openxross.api.channel;

import com.ztraqto.openxross.XrossEngine;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.sharding.ShardManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Sends to guilds managed by this engine instance. */
public final class ChannelUtil {
    private final XrossEngine engine;
    public ChannelUtil(XrossEngine engine) { this.engine = Objects.requireNonNull(engine); }

    public record Target(String channelName, Long guildId) {
        public Target {
            if (channelName != null && (channelName.isBlank() || channelName.length() > 100)) throw new IllegalArgumentException("Invalid channel name");
            if (guildId != null && guildId <= 0) throw new IllegalArgumentException("Invalid guild ID");
        }
        public static Target systemChannel() { return new Target(null, null); }
        public static Target named(String name) { return new Target(Objects.requireNonNull(name), null); }
        public Target inGuild(long id) { return new Target(channelName, id); }
    }
    public record Delivery(long guildId, Long channelId, String error) {
        public boolean succeeded() { return error == null; }
    }
    public CompletableFuture<List<Delivery>> send(Target target, String message) {
        Objects.requireNonNull(target);
        if (message == null || message.isBlank() || message.length() > 2000) throw new IllegalArgumentException("Message must contain 1 to 2000 characters");
        if (engine.getConfiguration() != null && (engine.getConfiguration().cluster().enabled() ||
                engine.getConfiguration().shards().shardIds().size() != engine.getConfiguration().shards().totalShards())) {
            var relay = engine.getChannelRelay();
            if (relay == null) throw new IllegalStateException("Cross-process channel relay is not running");
            return relay.send(target, message);
        }
        return sendLocal(target, message, null);
    }

    /** Internal worker entry point; ownership confines delivery to the claimed shards. */
    public CompletableFuture<List<Delivery>> sendLocal(Target target, String message, com.ztraqto.openxross.runtime.channel.ChannelRelay.Ownership ownership) {
        ShardManager shards = engine.getShardManager();
        if (shards == null) throw new IllegalStateException("Discord is not running");
        List<Guild> guilds = target.guildId() == null ? shards.getGuilds() : Optional.ofNullable(shards.getGuildById(target.guildId())).stream().toList();
        if (target.guildId() != null && guilds.isEmpty()) return CompletableFuture.completedFuture(List.of(new Delivery(target.guildId(), null, "Guild is not managed by this engine")));
        if (target.guildId() != null && ownership != null && !ownership.shards().contains(guilds.get(0).getJDA().getShardInfo().getShardId())) {
            return CompletableFuture.completedFuture(List.of(new Delivery(target.guildId(), null, "Guild is not on the assigned shard")));
        }
        List<CompletableFuture<Delivery>> deliveries = new ArrayList<>();
        for (Guild guild : guilds) {
            if (ownership != null && !ownership.shards().contains(guild.getJDA().getShardInfo().getShardId())) continue;
            List<GuildMessageChannel> channels = new ArrayList<>();
            if (target.channelName() == null) Optional.ofNullable(guild.getSystemChannel()).ifPresent(channels::add);
            else {
                channels.addAll(guild.getTextChannelsByName(target.channelName(), false));
                channels.addAll(guild.getNewsChannelsByName(target.channelName(), false));
            }
            if (channels.size() != 1) {
                deliveries.add(CompletableFuture.completedFuture(new Delivery(guild.getIdLong(), null, channels.isEmpty() ? "Channel not found" : "Channel name is ambiguous")));
                continue;
            }
            GuildMessageChannel channel = channels.get(0);
            try {
                deliveries.add(channel.sendMessage(message).setAllowedMentions(java.util.Collections.emptyList()).submit().handle((sent, error) -> new Delivery(guild.getIdLong(), channel.getIdLong(), deliveryError(error))));
            } catch (RuntimeException error) {
                deliveries.add(CompletableFuture.completedFuture(new Delivery(guild.getIdLong(), channel.getIdLong(), deliveryError(error))));
            }
        }
        return CompletableFuture.allOf(deliveries.toArray(CompletableFuture[]::new)).thenApply(ignored -> deliveries.stream().map(CompletableFuture::join).toList());
    }

    private static String deliveryError(Throwable error) {
        if (error == null) return null;
        String value = error.toString();
        return value.length() <= 1024 ? value : value.substring(0, 1024);
    }
}
