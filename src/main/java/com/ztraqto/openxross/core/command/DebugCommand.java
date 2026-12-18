package com.ztraqto.openxross.core.command;

import com.ztraqto.openxross.api.command.CommandContext;
import com.ztraqto.openxross.api.command.SlashCommand;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

import java.util.List;

/** Shows effective bot permissions, including channel overwrites, to server managers. */
public final class DebugCommand extends SlashCommand {
    static final List<Permission> POSTING = SetupAudit.CHANNEL_REQUIRED;

    public DebugCommand() {
        super("debug", "Botの権限と閲覧できるチャンネルを確認");
        setDefaultMemberPermissions(DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));
        addOption(new OptionData(OptionType.CHANNEL, "channel", "詳しく確認するテキストチャンネル", false));
        setHelp("/debug [channel]", "Botの実効権限と、取得できたテキストチャンネルを確認します。");
    }

    @Override public void execute(CommandContext ctx) {
        Guild guild = ctx.getEvent().getGuild();
        if (guild == null) {
            ctx.reply("サーバー内で実行してください。", true);
            return;
        }
        Member member = ctx.getEvent().getMember();
        if (member == null || !member.hasPermission(Permission.ADMINISTRATOR)) {
            ctx.reply("サーバーの管理者権限が必要です。", true);
            return;
        }
        var option = ctx.getOption("channel");
        TextChannel selected = null;
        if (option != null) {
            if (!(option.getAsChannel() instanceof TextChannel channel)) {
                ctx.reply("テキストチャンネルを指定してください。", true);
                return;
            }
            selected = channel;
        }
        ctx.reply(buildReport(guild, ctx.getEvent().getJDA(), selected), true);
    }

    static String buildReport(Guild guild, JDA jda, TextChannel selected) {
        Member self = guild.getSelfMember();
        StringBuilder result = new StringBuilder("**Bot診断** · " + guild.getName() + "\n");
        result.append("Bot: ").append(self.getEffectiveName()).append("\n");
        result.append("Gateway: メンバー(任意) ")
                .append(jda.getGatewayIntents().contains(GatewayIntent.GUILD_MEMBERS) ? "✅" : "無効(任意)")
                .append(" / メッセージ内容(任意) ")
                .append(jda.getGatewayIntents().contains(GatewayIntent.MESSAGE_CONTENT) ? "✅" : "無効(任意)")
                .append(" / プレゼンス(任意) ")
                .append(jda.getGatewayIntents().contains(GatewayIntent.GUILD_PRESENCES) ? "✅" : "無効")
                .append("\n");
        if (selected != null) {
            TextChannel channel = selected;
            result.append("対象: ").append(channel.getAsMention()).append("\n");
            for (Permission permission : POSTING) {
                result.append(self.hasPermission(channel, permission) ? "✅ " : "❌ ")
                        .append(SetupAudit.permissionName(permission)).append("\n");
            }
        } else {
            long visible = guild.getTextChannels().stream()
                    .filter(channel -> self.hasPermission(channel, Permission.VIEW_CHANNEL)).count();
            result.append("取得済みテキストチャンネル: ").append(guild.getTextChannels().size())
                    .append(" / 閲覧可: ").append(visible).append("\n");
            for (TextChannel channel : guild.getTextChannels()) {
                result.append(self.hasPermission(channel, Permission.VIEW_CHANNEL) ? "✅ " : "❌ ")
                        .append("#").append(channel.getName());
                List<Permission> missing = SetupAudit.missing(self, channel, POSTING);
                if (!missing.isEmpty()) result.append(" · 不足: ").append(missing.stream()
                        .map(SetupAudit::permissionName).limit(3).toList());
                result.append("\n");
                if (result.length() > 1700) break;
            }
            result.append("チャンネルがキャッシュにない場合、この一覧では確認できません。\n");
        }
        result.append("設定の確認・修正: `/auto setup` または `/auto setup channel:`");
        return SetupAudit.trim(result.toString());
    }
}
