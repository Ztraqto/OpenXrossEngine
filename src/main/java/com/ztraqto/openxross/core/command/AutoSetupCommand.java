package com.ztraqto.openxross.core.command;

import com.ztraqto.openxross.api.command.CommandContext;
import com.ztraqto.openxross.api.command.SlashCommand;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.api.setup.SetupRequirement;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.requests.ErrorResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Guided setup with an optional, narrowly scoped bot channel override. */
public final class AutoSetupCommand extends SlashCommand {
    private static final Logger logger = LoggerFactory.getLogger(AutoSetupCommand.class);
    /** Maximum concurrently admitted diagnostics (unchanged from 1.7.0). */
    static final int MAX_CONCURRENT_AUDITS = 8;
    /** Upper bound for one diagnostic, including the fresh member lookup. */
    static final Duration AUDIT_TIMEOUT = Duration.ofSeconds(30);
    private static final BoundedAuditRunner AUDITS =
            BoundedAuditRunner.create("xross-auto-setup", MAX_CONCURRENT_AUDITS, AUDIT_TIMEOUT);

    static final String BUSY_MESSAGE = "設定診断が混み合っています。少し待って再実行してください。";
    static final String FAILED_MESSAGE = "診断に失敗しました。時間をおいて再実行してください。";
    static final String TIMEOUT_MESSAGE = "診断が時間内に完了しませんでした。時間をおいて再実行するか、`plugin` を指定して対象を絞ってください。";

    public AutoSetupCommand() {
        super("auto", "Botを使うための初期設定を案内");
        setDefaultMemberPermissions(DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));
        addSubcommand(new net.dv8tion.jda.api.interactions.commands.build.SubcommandData(
                "setup", "必要な権限を調べ、チャンネル権限を設定")
                .addOptions(new OptionData(OptionType.CHANNEL, "channel", "Botが利用するテキストチャンネル", false),
                        new OptionData(OptionType.STRING, "plugin", "確認するプラグインID（省略時はすべて）", false),
                        new OptionData(OptionType.BOOLEAN, "apply", "不足したチャンネル権限をBotに付与", false)));
        setHelp("/auto setup [channel] [plugin] [apply]", "不足権限を調べます。apply:true は指定チャンネルのBot権限だけを更新します。");
    }

    @Override public void execute(CommandContext ctx) {
        Guild guild = ctx.getEvent().getGuild();
        Member actor = ctx.getEvent().getMember();
        if (guild == null || actor == null) {
            ctx.reply("サーバー内で実行してください。", true);
            return;
        }
        if (!actor.hasPermission(Permission.ADMINISTRATOR)) {
            ctx.reply("サーバーの管理者権限が必要です。", true);
            return;
        }
        var channelOption = ctx.getOption("channel");
        TextChannel channel = null;
        if (channelOption != null) {
            if (!(channelOption.getAsChannel() instanceof TextChannel selected)) {
                ctx.reply("テキストチャンネルを指定してください。", true);
                return;
            }
            channel = selected;
        }
        boolean apply = ctx.getOption("apply") != null && ctx.getOption("apply").getAsBoolean();
        if (apply && channel == null) {
            ctx.reply("自動設定には `channel` を指定してください。", true);
            return;
        }
        String pluginId = ctx.getOptionAsString("plugin");
        var plugins = ctx.getEngine().getPluginManager().getEnabledPlugins();
        if (pluginId != null && plugins.stream().noneMatch(p -> p.getMeta().getId().equalsIgnoreCase(pluginId))) {
            ctx.reply("指定されたプラグインは有効ではありません。プラグインIDを確認してください。", true);
            return;
        }
        TextChannel selectedChannel = channel;
        BoundedAuditRunner.Permit permit = AUDITS.tryAcquire();
        if (permit == null) {
            ctx.reply(BUSY_MESSAGE, true);
            return;
        }
        ctx.getEvent().deferReply(true).queue(
                hook -> runAudit(permit, hook, "Auto setup", guild, actor,
                        timedOut -> auditAndApply(guild, actor, selectedChannel, apply, pluginId, plugins, hook, timedOut)),
                error -> permit.release());
    }

    static void showFromHelp(XrossEngine engine, ButtonInteractionEvent event) {
        Guild guild = event.getGuild();
        Member actor = event.getMember();
        if (guild == null || actor == null || !actor.hasPermission(Permission.ADMINISTRATOR)) {
            event.reply("サーバーの管理者権限が必要です。").setEphemeral(true).queue();
            return;
        }
        List<XrossPlugin> plugins = engine.getPluginManager().getEnabledPlugins();
        BoundedAuditRunner.Permit permit = AUDITS.tryAcquire();
        if (permit == null) {
            event.reply(BUSY_MESSAGE).setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(
                hook -> runAudit(permit, hook, "Help setup", guild, actor,
                        timedOut -> auditAndApply(guild, actor, null, false, null, plugins, hook, timedOut)),
                error -> permit.release());
    }

    /** Runs a diagnostic on the dedicated executor; the first outcome wins the reply. */
    private static void runAudit(BoundedAuditRunner.Permit permit, InteractionHook hook, String label,
                                 Guild guild, Member actor, Consumer<AtomicBoolean> audit) {
        AtomicBoolean timedOut = new AtomicBoolean();
        boolean scheduled = AUDITS.execute(permit, () -> {
            try {
                audit.accept(timedOut);
            } catch (RuntimeException error) {
                if (timedOut.get() || Thread.currentThread().isInterrupted()) return;
                logger.error("{} failed guild={} actor={}", label, guild.getId(), actor.getId(), error);
                hook.editOriginal(FAILED_MESSAGE).queue();
            }
        }, () -> {
            timedOut.set(true);
            logger.warn("{} timed out after {} guild={} actor={}", label, AUDITS.timeout(), guild.getId(), actor.getId());
            hook.editOriginal(TIMEOUT_MESSAGE).queue();
        });
        if (!scheduled) {
            hook.editOriginal(BUSY_MESSAGE).queue();
        }
    }

    /** Result of re-checking a freshly retrieved actor immediately before a write. */
    enum ApplyGate { ALLOWED, ACTOR_NOT_ADMINISTRATOR, ACTOR_CANNOT_MANAGE_PERMISSIONS, BOT_CANNOT_MANAGE_PERMISSIONS }

    static ApplyGate applyGate(Member freshActor, Member self, GuildChannel channel) {
        if (freshActor == null || !freshActor.hasPermission(Permission.ADMINISTRATOR)) {
            return ApplyGate.ACTOR_NOT_ADMINISTRATOR;
        }
        if (!freshActor.hasPermission(channel, Permission.MANAGE_PERMISSIONS)) {
            return ApplyGate.ACTOR_CANNOT_MANAGE_PERMISSIONS;
        }
        if (!self.hasPermission(channel, Permission.MANAGE_PERMISSIONS)) {
            return ApplyGate.BOT_CANNOT_MANAGE_PERMISSIONS;
        }
        return ApplyGate.ALLOWED;
    }

    /**
     * Re-reads the actor from Discord, bypassing JDA's member cache, so a role or
     * administrator removal after the command was issued is honoured. Runs on the
     * audit executor (never on a JDA callback thread), so blocking is permitted.
     */
    static Member refreshActor(Guild guild, Member stale) {
        return guild.retrieveMemberById(stale.getIdLong()).useCache(false).complete();
    }

    /**
     * Discord answers 403 (50013 Missing Permissions / 50001 Missing Access) when
     * the Bot tries to allow a permission in an overwrite that it does not itself
     * hold; JDA may reject the same case locally with a {@link PermissionException}.
     */
    static boolean isPermissionDenied(Throwable error) {
        Throwable failure = error;
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        if (failure instanceof PermissionException) return true;
        if (failure instanceof ErrorResponseException response) {
            return response.getErrorResponse() == ErrorResponse.MISSING_PERMISSIONS
                    || response.getErrorResponse() == ErrorResponse.MISSING_ACCESS
                    || (response.getResponse() != null && response.getResponse().code == 403);
        }
        return false;
    }

    static String permissionDeniedGuidance(List<Permission> requested) {
        return "❌ Discordがこの権限変更を拒否しました（403: 権限不足）。\n"
                + "Discordの仕様により、Botは自分がサーバー（ロール）で持っていない権限を、チャンネルの上書きで自分に付与できません。\n"
                + "次のどちらかを管理者が行ってください:\n"
                + "・サーバー設定 → ロール で、Botのロールに "
                + requested.stream().map(SetupAudit::permissionName).toList() + " を付与する\n"
                + "・チャンネル設定 → 権限 で、Bot（またはBotのロール）にこれらの権限を手動で許可する\n"
                + "あわせてBotの「権限の管理」とロールの並び順も確認し、`/debug channel:` で結果を確認してください。";
    }

    private static void auditAndApply(Guild guild, Member actor, TextChannel channel,
                                      boolean apply, String pluginId,
                                      List<XrossPlugin> plugins,
                                      InteractionHook hook, AtomicBoolean timedOut) {
        SetupAudit.RequirementScan scan = SetupAudit.requirements(guild, plugins, pluginId);
        List<SetupRequirement> declared = scan.requirements();
        Member self = guild.getSelfMember();
        StringBuilder report = new StringBuilder("**初期設定の診断** · " + guild.getName() + "\n");
        report.append("有効なプラグイン: ").append(plugins.size()).append("\n");
        if (!scan.failedPlugins().isEmpty()) {
            report.append("⚠️ 必要権限を取得できないプラグイン: ")
                    .append(String.join(", ", scan.failedPlugins())).append("。設定結果は不完全です。\n");
        }
        int unmet = 0;
        int unknown = 0;
        for (SetupRequirement requirement : declared) {
            SetupAudit.RequirementStatus status = SetupAudit.status(guild, requirement);
            if (status == SetupAudit.RequirementStatus.SATISFIED) continue;
            if (status == SetupAudit.RequirementStatus.UNKNOWN_CHANNEL) unknown++;
            else unmet++;
            report.append(status == SetupAudit.RequirementStatus.UNKNOWN_CHANNEL ? "⚠️ チャンネルを取得できません: " : "❌ ")
                    .append(requirement.purpose()).append(" · ")
                    .append(SetupAudit.permissionName(requirement.permission()));
            if (requirement.channelId() != 0) report.append(" · <#").append(requirement.channelId()).append(">");
            report.append("\n");
            if (report.length() > 1250) break;
        }
        if (unmet == 0 && unknown == 0 && scan.failedPlugins().isEmpty())
            report.append("✅ プラグインの申告済み権限は満たしています。\n");
        if (channel != null) {
            LinkedHashSet<Permission> required = new LinkedHashSet<>(SetupAudit.CHANNEL_REQUIRED);
            for (SetupRequirement requirement : declared) {
                if (requirement.channelId() == channel.getIdLong()) required.add(requirement.permission());
            }
            List<Permission> missing = SetupAudit.missing(self, channel, new ArrayList<>(required));
            List<Permission> grantable = missing.stream().filter(SetupAudit.AUTO_GRANTABLE::contains).toList();
            report.append("対象: ").append(channel.getAsMention()).append("\n");
            if (missing.isEmpty()) {
                report.append("✅ 閲覧・投稿・埋め込み・履歴の読み取りに必要な権限があります。\n");
            } else {
                report.append("❌ 不足: ").append(missing.stream().map(SetupAudit::permissionName).toList()).append("\n");
            }
            if (apply && !missing.isEmpty() && grantable.isEmpty()) {
                report.append("この権限は自動変更の対象外です。Discordのチャンネル設定で確認してください。\n");
            } else if (apply && !grantable.isEmpty()) {
                Member freshActor;
                try {
                    freshActor = refreshActor(guild, actor);
                } catch (RuntimeException error) {
                    if (Thread.currentThread().isInterrupted()) return;
                    logger.warn("Auto setup could not re-check actor guild={} actor={}", guild.getId(), actor.getId(), error);
                    hook.editOriginal(SetupAudit.trim(report
                            + "実行者の権限を再確認できなかったため、変更しませんでした。時間をおいて再実行してください。")).queue();
                    return;
                }
                if (timedOut.get()) {
                    // The timeout reply has been sent; never write after the user was told it failed.
                    return;
                }
                ApplyGate gate = applyGate(freshActor, self, channel);
                if (gate == ApplyGate.ACTOR_NOT_ADMINISTRATOR) {
                    report.append("設定を変更できません。実行者にサーバーの管理者権限がありません。\n");
                } else if (gate != ApplyGate.ALLOWED) {
                    report.append("設定を変更できません。実行者とBotに「権限の管理」が必要です。サーバー設定で付与してください。\n");
                } else {
                    String before = SetupAudit.trim(report.toString());
                    TextChannel target = channel;
                    Consumer<Throwable> onFailure = error -> {
                        if (isPermissionDenied(error)) {
                            logger.info("Auto setup permission update denied by Discord guild={} channel={} actor={} permissions={}",
                                    guild.getId(), target.getId(), actor.getId(), grantable);
                            hook.editOriginal(SetupAudit.trim(before + permissionDeniedGuidance(grantable))).queue();
                        } else {
                            logger.warn("Auto setup permission update failed guild={} channel={} actor={}",
                                    guild.getId(), target.getId(), actor.getId(), error);
                            hook.editOriginal(SetupAudit.trim(before + "❌ 権限を更新できませんでした。時間をおいて再実行してください。")).queue();
                        }
                    };
                    try {
                        target.upsertPermissionOverride(self).grant(grantable).queue(
                                ignored -> {
                                    logger.info("Auto setup granted Bot channel permissions guild={} channel={} actor={} permissions={}",
                                            guild.getId(), target.getId(), actor.getId(), grantable);
                                    hook.editOriginal(SetupAudit.trim(before + "✅ 自動設定可能なBot専用チャンネル権限を更新しました。`/debug channel:` で残りを確認してください。")).queue();
                                },
                                onFailure);
                    } catch (RuntimeException localRejection) {
                        // JDA validates overwrite permissions before sending the request.
                        onFailure.accept(localRejection);
                    }
                    return;
                }
            }
        } else {
            report.append("投稿先を確認するには `channel` を選択してください。\n");
        }
        report.append("サーバー全体の権限・Developer PortalのIntentはDiscordで管理者が設定してください。")
                .append(" `apply:true` は選択したチャンネルのBot専用権限だけを変更します。");
        hook.editOriginal(SetupAudit.trim(report.toString())).queue();
    }
}
