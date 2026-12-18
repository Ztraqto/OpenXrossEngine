package com.ztraqto.openxross.core.command;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.container.Container;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.command.CommandCatalogEntry;
import com.ztraqto.openxross.api.command.SetupGuide;
import com.ztraqto.openxross.api.components.EmbedContainer;
import com.ztraqto.openxross.core.editor.EditorAttachmentCodec;
import com.ztraqto.openxross.service.CommandService;
import com.ztraqto.openxross.service.EditorSessionService;
import com.ztraqto.openxross.service.LocaleService;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Handles the ephemeral, Components V2 action buttons rendered by /help. */
public final class HelpHomeListener extends ListenerAdapter {
    private static final Logger logger = LoggerFactory.getLogger(HelpHomeListener.class);
    private static final int PLUGINS_PER_PAGE = 10;
    private static final String PAGE_PREFIX = "xhelp:commands:";

    private final XrossEngine engine;
    private static final long MENTION_CACHE_MILLIS = 5 * 60_000L;
    private final Map<Long, MentionCacheEntry> mentionCaches = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, MentionCacheEntry> eldest) {
            return size() > 128;
        }
    };
    private final Set<Long> mentionRefreshes = ConcurrentHashMap.newKeySet();

    private record MentionCacheEntry(Map<String, String> mentions, long expiresAt) { }

    public HelpHomeListener(XrossEngine engine) {
        this.engine = engine;
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        switch (event.getComponentId()) {
            case "xhelp:commands" ->
                    event.deferReply(true).queue(hook -> showCommandList(event, 0, hook));
            case "xhelp:user-editor" -> openUserEditor(event);
            case "xhelp:debug" -> showDebug(event);
            case "xhelp:auto-setup" -> showAutoSetupOrGuide(event);
            case "xhelp:setup-guide" -> openSetupGuide(event);
            case "xhelp:guild-editor" -> openGuildEditor(event);
            case "xhelp:xross-admin-editor" -> openAdministratorEditor(event);
            case "xhelp:privacy" ->
                    event.replyEmbeds(PrivacyPolicyCommand.createEmbed(
                                    engine.getConfiguration().product(), engine.getProductName()))
                            .setEphemeral(true).queue();
            default -> handleCommandPage(event);
        }
    }

    private void showAutoSetupOrGuide(ButtonInteractionEvent event) {
        SetupGuide guide = registeredSetupGuide();
        if (guide == null) {
            AutoSetupCommand.showFromHelp(engine, event);
            return;
        }
        openSetupGuide(event, guide);
    }

    private void openSetupGuide(ButtonInteractionEvent event) {
        SetupGuide guide = registeredSetupGuide();
        if (guide == null) {
            event.reply("初期設定ガイドは現在利用できません。")
                    .setEphemeral(true)
                    .queue();
            return;
        }
        openSetupGuide(event, guide);
    }

    private void openSetupGuide(ButtonInteractionEvent event, SetupGuide guide) {
        if (event.getGuild() == null || event.getMember() == null
                || !event.getMember().hasPermission(Permission.ADMINISTRATOR)) {
            event.reply("サーバーの管理者権限が必要です。")
                    .setEphemeral(true)
                    .queue();
            return;
        }
        guide.openSetupGuide(event);
    }

    private SetupGuide registeredSetupGuide() {
        if (engine == null) return null;
        CommandService service = engine.getServiceManager().getService(CommandService.class);
        return service == null ? null : service.setupGuide().orElse(null);
    }

    private void showDebug(ButtonInteractionEvent event) {
        if (event.getGuild() == null || event.getMember() == null
                || !event.getMember().hasPermission(Permission.ADMINISTRATOR)) {
            event.reply("サーバーの管理者権限が必要です。").setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(hook ->
                hook.editOriginal(DebugCommand.buildReport(event.getGuild(), event.getJDA(), null)).queue());
    }

    private void handleCommandPage(ButtonInteractionEvent event) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith(PAGE_PREFIX)) return;
        try {
            int page = Integer.parseInt(componentId.substring(componentId.lastIndexOf(':') + 1));
            // Acknowledge before command-mention REST lookup. Discord otherwise expires the interaction.
            event.deferEdit().queue(hook -> showCommandList(event, page, hook));
        } catch (NumberFormatException exception) {
            event.reply("コマンド一覧のページ情報が壊れています。もう一度 `/help` を実行してください。")
                    .setEphemeral(true).queue();
        }
    }

    private void showCommandList(ButtonInteractionEvent event, int requestedPage, InteractionHook hook) {
        CommandService service = engine.getServiceManager().getService(CommandService.class);
        if (service == null) {
            hook.editOriginal(tr(event, "cmd.help.error.service-unavailable")).queue();
            return;
        }

        List<CommandCatalogEntry> catalog =
                service.getCommandCatalog(guildId(event), event.getUser().getIdLong());
        Map<String, List<CommandCatalogEntry>> grouped = catalog.stream().collect(Collectors.groupingBy(
                CommandCatalogEntry::pluginId, LinkedHashMap::new, Collectors.toList()));
        LinkedHashMap<String, String> pluginNames = new LinkedHashMap<>();
        if (grouped.containsKey("XROSS-SYSTEM")) {
            pluginNames.put("XROSS-SYSTEM", tr(event, "help.system"));
        }
        catalog.forEach(entry -> pluginNames.putIfAbsent(entry.pluginId(), entry.pluginName()));

        List<Map.Entry<String, String>> plugins = new ArrayList<>(pluginNames.entrySet());
        int pages = Math.max(1, (plugins.size() + PLUGINS_PER_PAGE - 1) / PLUGINS_PER_PAGE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        Map<String, String> mentions = commandMentions(event);

        EmbedBuilder embed = new EmbedBuilder()
                .setTitle(engine.getProductName() + " " + tr(event, "help.cmd-list")
                        + " (" + (page + 1) + "/" + pages + ")")
                .setDescription(page == 0
                        ? (mentions.isEmpty()
                                ? "コマンド名を確認できます。メンションは取得後に表示されます。"
                                : "コマンドのメンションを押すと、Discordの入力欄へそのコマンドを挿入できます。")
                        : null)
                .setColor(new Color(0, 153, 255));

        int start = page * PLUGINS_PER_PAGE;
        for (int index = start; index < Math.min(start + PLUGINS_PER_PAGE, plugins.size()); index++) {
            Map.Entry<String, String> plugin = plugins.get(index);
            String commands = grouped.getOrDefault(plugin.getKey(), List.of()).stream()
                    .map(entry -> displayCommand(entry, mentions))
                    .collect(Collectors.joining("  "));
            embed.addField(plugin.getValue(),
                    commands.isBlank() ? tr(event, "help.no-commands") : commands, false);
        }

        List<String> navigationIds = paginationComponentIds(page, pages);
        ActionRow navigation = ActionRow.of(
                Button.secondary(navigationIds.get(0), tr(event, "help.pagination.first"))
                        .withDisabled(page == 0),
                Button.secondary(navigationIds.get(1),
                                tr(event, "help.pagination.previous"))
                        .withDisabled(page == 0),
                Button.secondary(navigationIds.get(2),
                                tr(event, "help.pagination.next"))
                        .withDisabled(page + 1 >= pages),
                Button.secondary(navigationIds.get(3), tr(event, "help.pagination.last"))
                        .withDisabled(page + 1 >= pages)
        );
        Container content = EmbedContainer.of(embed.build(), navigation);
        hook.editOriginalComponents(content).useComponentsV2(true).queue();
    }

    private synchronized Map<String, String> commandMentions(ButtonInteractionEvent event) {
        long now = System.currentTimeMillis();
        long guildId = guildId(event);
        MentionCacheEntry cached = mentionCaches.get(guildId);
        if (cached != null && cached.expiresAt() > now) return cached.mentions();

        // Never block a Discord interaction thread on command-list REST calls.
        // One refresh per guild runs in the background; names remain usable meanwhile.
        refreshMentions(guildId, () -> {
            CompletableFuture<List<Command>> global = event.getJDA().retrieveCommands().submit()
                    .exceptionally(error -> List.of());
            CompletableFuture<List<Command>> local = event.getGuild() == null
                    ? CompletableFuture.completedFuture(List.of())
                    : event.getGuild().retrieveCommands().submit().exceptionally(error -> List.of());
            return global.thenCombine(local, (globalCommands, localCommands) -> {
                Map<String, String> mentions = new HashMap<>();
                globalCommands.forEach(command -> mentions.put(command.getName(),
                        "</" + command.getName() + ":" + command.getId() + ">"));
                localCommands.forEach(command -> mentions.put(command.getName(),
                        "</" + command.getName() + ":" + command.getId() + ">"));
                return Map.copyOf(mentions);
            });
        });
        return cached == null ? Map.of() : cached.mentions();
    }

    /**
     * Starts at most one background mention refresh per guild. The in-flight marker
     * is always removed: when the refresh completes (successfully or not) and also
     * when starting it throws synchronously (for example {@code submit()} rejected
     * during shutdown). Otherwise the guild would never refresh again.
     */
    synchronized void refreshMentions(long guildId, Supplier<CompletableFuture<Map<String, String>>> loader) {
        if (!mentionRefreshes.add(guildId)) return;
        boolean handedOff = false;
        try {
            CompletableFuture<Map<String, String>> refresh = loader.get();
            refresh.whenComplete((mentions, error) -> {
                synchronized (HelpHomeListener.this) {
                    try {
                        if (error == null && mentions != null) {
                            mentionCaches.put(guildId, new MentionCacheEntry(
                                    mentions, System.currentTimeMillis() + MENTION_CACHE_MILLIS));
                        }
                    } finally {
                        mentionRefreshes.remove(guildId);
                    }
                }
            });
            handedOff = true;
        } catch (RuntimeException error) {
            logger.warn("Could not start /help command mention refresh guild={}", guildId, error);
        } finally {
            if (!handedOff) mentionRefreshes.remove(guildId);
        }
    }

    boolean isMentionRefreshPending(long guildId) {
        return mentionRefreshes.contains(guildId);
    }

    synchronized Map<String, String> cachedMentions(long guildId) {
        MentionCacheEntry entry = mentionCaches.get(guildId);
        return entry == null ? Map.of() : entry.mentions();
    }

    private String displayCommand(CommandCatalogEntry entry, Map<String, String> mentions) {
        if (entry.contextMenu()) return "`" + entry.name() + "`";
        return mentions.getOrDefault(entry.name(), "`/" + entry.name() + "`");
    }

    private void openUserEditor(ButtonInteractionEvent event) {
        EditorSessionService editor = getEditor(event);
        if (editor == null) return;
        try {
            openAttachmentEditor(event, editor,
                    editor.createUserEditorAttachment(
                            event.getUser().getIdLong(), event.getUser().getEffectiveName()),
                    EditorLinkResponse.RELOAD_USER);
        } catch (Exception exception) {
            event.reply(tr(event, "help.editor.create-failed")).setEphemeral(true).queue();
        }
    }

    private void openGuildEditor(ButtonInteractionEvent event) {
        if (event.getGuild() == null || event.getMember() == null
                || !event.getMember().hasPermission(Permission.MANAGE_SERVER)) {
            event.reply(tr(event, "help.editor.manage-server-required")).setEphemeral(true).queue();
            return;
        }
        EditorSessionService editor = getEditor(event);
        if (editor == null) return;
        try {
            openAttachmentEditor(event, editor,
                    editor.createGuildEditorAttachment(event.getGuild(), event.getUser().getIdLong()),
                    EditorLinkResponse.RELOAD_GUILD);
        } catch (Exception exception) {
            event.reply(tr(event, "help.editor.create-failed")).setEphemeral(true).queue();
        }
    }

    private void openAdministratorEditor(ButtonInteractionEvent event) {
        if (!engine.getConfiguration().botAdministratorIds().contains(event.getUser().getIdLong())) {
            event.reply(tr(event, "help.admin-editor.not-authorized")).setEphemeral(true).queue();
            return;
        }
        EditorSessionService editor = getEditor(event);
        if (editor == null) return;
        try {
            openAttachmentEditor(event, editor,
                    editor.createAdminEditorAttachment(event.getUser().getIdLong()),
                    EditorLinkResponse.RELOAD_ADMIN);
        } catch (Exception exception) {
            event.reply(tr(event, "help.editor.create-failed")).setEphemeral(true).queue();
        }
    }

    private EditorSessionService getEditor(ButtonInteractionEvent event) {
        EditorSessionService editor = engine.getServiceManager().getService(EditorSessionService.class);
        if (!EditorCommand.isPngTransportReady(editor)) {
            event.reply(tr(event, "help.editor.not-configured")).setEphemeral(true).queue();
            return null;
        }
        return editor;
    }

    private void openAttachmentEditor(
            ButtonInteractionEvent event,
            EditorSessionService editor,
            EditorAttachmentCodec.EncryptedAttachment attachment,
            String reloadId
    ) {
        event.deferReply(true).queue(hook -> EditorLinkResponse.publish(
                hook, editor, attachment,
                tr(event, "help.editor.open"),
                tr(event, "help.editor.open"),
                tr(event, "help.editor.open-button"),
                tr(event, "cmd.editor.button.reload"),
                reloadId,
                tr(event, "help.editor.upload-failed")
        ));
    }

    private String tr(ButtonInteractionEvent event, String key, Object... args) {
        LocaleService locale = engine.getServiceManager().getService(LocaleService.class);
        return locale == null
                ? key
                : locale.getSystemText(guildId(event), event.getUser().getIdLong(), key, args);
    }

    private static long guildId(ButtonInteractionEvent event) {
        return event.getGuild() == null ? 0L : event.getGuild().getIdLong();
    }

    static List<String> paginationComponentIds(int page, int pages) {
        int lastPage = Math.max(0, pages - 1);
        int currentPage = Math.max(0, Math.min(page, lastPage));
        return List.of(
                PAGE_PREFIX + "first:0",
                PAGE_PREFIX + "previous:" + Math.max(0, currentPage - 1),
                PAGE_PREFIX + "next:" + Math.min(lastPage, currentPage + 1),
                PAGE_PREFIX + "last:" + lastPage
        );
    }
}
