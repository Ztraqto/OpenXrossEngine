package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.service.XrossConsoleService;
import net.dv8tion.jda.api.JDA;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Volatile recovery information, transferred only over the authenticated local link. */
record SupervisorContext(String token, long consoleChannelId, long consoleGuildId, Set<Long> configuredAdministrators, int totalShards,
                     List<Integer> shardIds, boolean clustered) {
    SupervisorContext {
        configuredAdministrators = configuredAdministrators == null ? Set.of() : Set.copyOf(configuredAdministrators);
        shardIds = shardIds == null ? List.of() : List.copyOf(shardIds);
    }

    static SupervisorContext capture(XrossEngine engine) {
        var config = engine.getConfiguration();
        var admin = new TreeSet<>(config.botAdministratorIds());
        long channel = 0;
        var services = engine.getServiceManager();
        if (services != null) {
            XrossConsoleService console = services.getService(XrossConsoleService.class);
            if (console != null) {
                channel = console.getChannelId();
            }
        }
        var manager = engine.getShardManager();
        long guildId = 0;
        if (manager != null && channel != 0) {
            var consoleChannel = manager.getTextChannelById(channel);
            if (consoleChannel != null) guildId = consoleChannel.getGuild().getIdLong();
        }
        List<Integer> shards = manager == null ? List.of() : manager.getShards().stream()
                .filter(jda -> jda.getStatus() == JDA.Status.CONNECTED)
                .map(jda -> jda.getShardInfo().getShardId()).sorted().toList();
        boolean clustered = config.cluster().enabled() || config.shards().shardIds().size() != config.shards().totalShards();
        return new SupervisorContext(config.discordToken(), channel, guildId, admin, config.shards().totalShards(), shards, clustered);
    }

    boolean usable() {
        return token != null && !token.isBlank() && totalShards > 0 && !shardIds.isEmpty() &&
                shardIds.stream().allMatch(shard -> shard >= 0 && shard < totalShards) &&
                shardIds.stream().distinct().count() == shardIds.size();
    }

    @Override public String toString() { return "SupervisorContext[redacted]"; }
}
