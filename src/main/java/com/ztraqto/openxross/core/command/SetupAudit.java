package com.ztraqto.openxross.core.command;

import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.api.setup.SetupRequirement;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;

import java.util.ArrayList;
import java.util.List;

final class SetupAudit {
    private SetupAudit() { }

    /**
     * Channel permissions the Bot needs to operate in a text channel. Shared by
     * {@code /debug} and {@code /auto setup} so both report the same gaps
     * (1.7.0 omitted Read Message History from {@code /auto setup}).
     */
    static final List<Permission> CHANNEL_REQUIRED = List.of(
            Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS,
            Permission.MESSAGE_HISTORY);

    /** Channel permissions {@code /auto setup apply:true} may add to the Bot's own member override. */
    static final List<Permission> AUTO_GRANTABLE = List.of(
            Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS,
            Permission.MESSAGE_HISTORY, Permission.MESSAGE_ATTACH_FILES, Permission.MESSAGE_ADD_REACTION);

    record RequirementScan(List<SetupRequirement> requirements, List<String> failedPlugins) { }

    static RequirementScan requirements(Guild guild, List<XrossPlugin> plugins, String pluginId) {
        List<SetupRequirement> result = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (XrossPlugin plugin : plugins) {
            if (pluginId != null && !pluginId.isBlank()
                    && !plugin.getMeta().getId().equalsIgnoreCase(pluginId)) continue;
            try {
                List<SetupRequirement> declared = plugin.getSetupRequirements(guild);
                if (declared != null) result.addAll(declared.stream().filter(r -> r != null).toList());
            } catch (RuntimeException ignored) {
                failures.add(plugin.getMeta().getId());
            }
        }
        return new RequirementScan(List.copyOf(result), List.copyOf(failures));
    }

    enum RequirementStatus { SATISFIED, MISSING, UNKNOWN_CHANNEL }

    static RequirementStatus status(Guild guild, SetupRequirement requirement) {
        Member self = guild.getSelfMember();
        if (requirement.channelId() == 0) return self.hasPermission(requirement.permission())
                ? RequirementStatus.SATISFIED : RequirementStatus.MISSING;
        GuildChannel channel = guild.getGuildChannelById(requirement.channelId());
        if (channel == null) return RequirementStatus.UNKNOWN_CHANNEL;
        return self.hasPermission(channel, requirement.permission())
                ? RequirementStatus.SATISFIED : RequirementStatus.MISSING;
    }

    static List<Permission> missing(Member self, GuildChannel channel, List<Permission> required) {
        return required.stream().filter(permission -> !self.hasPermission(channel, permission)).toList();
    }

    static String permissionName(Permission permission) {
        return permission.getName();
    }

    static String trim(String value) {
        return value.length() <= 1900 ? value : value.substring(0, 1840) + "\n…残りは省略しました。対象チャンネルを指定して再実行してください。";
    }
}
