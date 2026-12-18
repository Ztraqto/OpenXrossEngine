package com.ztraqto.openxross.service;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.DiscordLocale;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import com.ztraqto.openxross.api.command.CommandContext;
import com.ztraqto.openxross.api.command.CommandCatalogEntry;
import com.ztraqto.openxross.api.command.HelpInfo;
import com.ztraqto.openxross.api.command.SetupGuide;
import com.ztraqto.openxross.api.command.SlashCommand;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.api.rollout.Ring;
import com.ztraqto.openxross.api.rollout.RingRollout;
import com.ztraqto.openxross.api.rollout.RolloutContext;
import com.ztraqto.openxross.api.rollout.RolloutFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

public class CommandService implements IService {

    private static final Logger logger = LoggerFactory.getLogger(CommandService.class);
    private XrossEngine engine;
    private final PauseService pauseService;
    private final LocaleService localeService;
    private final Map<String, SlashCommand> commandMap = new ConcurrentHashMap<>();
    private final Map<String, RawCommandRegistration> rawCommandMap = new ConcurrentHashMap<>();
    private volatile Runnable commandSetListener;
    private volatile java.util.function.Consumer<List<CommandData>> globalSyncRecorder;

    public CommandService(PauseService pauseService) {
        this(pauseService, null);
    }

    public CommandService(PauseService pauseService, LocaleService localeService) {
        this.pauseService = pauseService;
        this.localeService = localeService;
    }

    @Override
    public void init(XrossEngine engine) {
        this.engine = engine;
    }

    @Override
    public void shutdown() {
        commandSetListener = null;
        globalSyncRecorder = null;
        commandMap.clear();
        rawCommandMap.clear();
    }

    /** Notified (without arguments) whenever the registered command set changes. Set once after READY. */
    public void setCommandSetListener(Runnable listener) {
        this.commandSetListener = listener;
    }

    /** Receives the exact command list of every successful manual global sync (1.9.4). */
    public void setGlobalSyncRecorder(java.util.function.Consumer<List<CommandData>> recorder) {
        this.globalSyncRecorder = recorder;
    }

    /** Snapshot of every command that a global sync would publish. */
    public List<CommandData> globalCommandSnapshot() {
        return buildAllCommandData();
    }

    private void notifyCommandSetChanged() {
        Runnable listener = commandSetListener;
        if (listener == null) return;
        try {
            listener.run();
        } catch (RuntimeException failure) {
            logger.warn("Command set listener failed.", failure);
        }
    }

    @Override
    public String getName() {
        return "CommandService";
    }

    // 登録処理 (メモリへの追加のみ)
    public void register(XrossPlugin plugin, SlashCommand command) {
        if (commandMap.containsKey(command.getName()) || rawCommandMap.containsKey(command.getName())) {
            throw new IllegalStateException("Duplicate command name: /" + command.getName());
        }
        validateRingGate(plugin, command);
        command.setPlugin(plugin);
        if (commandMap.putIfAbsent(command.getName(), command) != null) {
            throw new IllegalStateException("Duplicate command name: /" + command.getName());
        }
        logger.info("Registered command: /{} (Plugin: {})", command.getName(), plugin != null ? plugin.getMeta().getId() : "SYSTEM");
        notifyCommandSetChanged();
    }

    public void register(XrossPlugin plugin, CommandData command) {
        if (commandMap.containsKey(command.getName()) || rawCommandMap.containsKey(command.getName())) {
            throw new IllegalStateException("Duplicate command name: /" + command.getName());
        }
        if (rawCommandMap.putIfAbsent(command.getName(), new RawCommandRegistration(plugin, command)) != null) {
            throw new IllegalStateException("Duplicate command name: /" + command.getName());
        }
        logger.info(
                "Registered listener-backed command: /{} (Plugin: {})",
                command.getName(),
                plugin != null ? plugin.getMeta().getId() : "SYSTEM"
        );
        notifyCommandSetChanged();
    }

    public void unregisterAll(XrossPlugin plugin) {
        boolean removed = commandMap.values().removeIf(cmd -> cmd.getPlugin() == plugin);
        removed |= rawCommandMap.values().removeIf(registration -> registration.plugin() == plugin);
        if (removed) notifyCommandSetChanged();
    }

    // ===================================================================================
    // 同期処理 (手動実行用)
    // ===================================================================================

    /**
     * 現在のコマンド定義を Global Scope (全サーバー) に反映する。
     * 反映には最大1時間かかる場合がある。
     */
    public void syncCommandsGlobal() {
        JDA jda = engine.getJda();
        if (jda == null) return;

        List<CommandData> dataList = buildAllCommandData();

        logger.info("Syncing {} commands to GLOBAL...", dataList.size());
        jda.updateCommands().addCommands(dataList).queue(
                s -> {
                    logger.info("Global commands sync requested successfully.");
                    var recorder = globalSyncRecorder;
                    if (recorder != null) recorder.accept(List.copyOf(dataList));
                },
                e -> logger.error("Failed to sync global commands.", e)
        );
    }

    /**
     * 現在のコマンド定義を 指定したGuild (サーバー) にのみ反映する。
     * 即時反映されるため、開発や検証に使用する。
     */
    public void syncCommandsGuild(Guild guild) {
        if (guild == null) return;

        List<CommandData> dataList = buildAllCommandData();

        logger.info("Syncing {} commands to GUILD: {}...", dataList.size(), guild.getName());
        guild.updateCommands().addCommands(dataList).queue(
                s -> logger.info("Guild commands synced to '{}'.", guild.getName()),
                e -> logger.error("Failed to sync guild commands.", e)
        );
    }

    /** Removes every application command currently registered in global scope. */
    public CompletableFuture<Integer> deleteCommandsGlobal() {
        JDA jda = engine == null ? null : engine.getJda();
        if (jda == null) return CompletableFuture.failedFuture(new IllegalStateException("JDA is unavailable."));
        return jda.retrieveCommands().submit().thenCompose(existing ->
                jda.updateCommands().submit().thenApply(ignored -> existing.size()));
    }

    /** Removes every application command currently registered for one guild. */
    public CompletableFuture<Integer> deleteCommandsGuild(Guild guild) {
        if (guild == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Guild is required."));
        return guild.retrieveCommands().submit().thenCompose(existing ->
                guild.updateCommands().submit().thenApply(ignored -> existing.size()));
    }

    List<SlashCommandData> buildCommandData() {
        List<SlashCommandData> dataList = new ArrayList<>();

        for (SlashCommand cmd : commandMap.values()) {
            if (isLegacyAutoCommandHidden(cmd)) continue;
            SlashCommandData data = Commands.slash(
                    cmd.getName(),
                    getDefaultText(cmd, "description", cmd.getDescription())
            );
            if (cmd.getInteractionContexts() != null) data.setContexts(cmd.getInteractionContexts());
            if (cmd.getIntegrationTypes() != null) data.setIntegrationTypes(cmd.getIntegrationTypes());
            if (cmd.getDefaultMemberPermissions() != null) {
                data.setDefaultPermissions(cmd.getDefaultMemberPermissions());
            }
            data.setNameLocalizations(cmd.getNameLocalizations());
            data.setDescriptionLocalizations(cmd.getDescriptionLocalizations());
            applyLocalizations(cmd, data);

            // サブコマンドがあるかどうかで登録方法を変える
            if (!cmd.getSubcommands().isEmpty() || !cmd.getSubcommandGroups().isEmpty()) {
                // サブコマンドがある場合 (例: /manager add ...)
                data.addSubcommands(cmd.getSubcommands());
                data.addSubcommandGroups(cmd.getSubcommandGroups());
            } else {
                // サブコマンドがない場合 (例: /hello [user])
                data.addOptions(cmd.getOptions());
            }

            dataList.add(data);
        }
        return dataList;
    }

    List<CommandData> buildAllCommandData() {
        List<CommandData> data = new ArrayList<>(buildCommandData());
        rawCommandMap.values().stream()
                .map(RawCommandRegistration::command)
                .sorted(java.util.Comparator.comparing(CommandData::getName))
                .forEach(data::add);
        return data;
    }

    public String getLocalizedDescription(SlashCommand command, DiscordLocale locale) {
        String localized = getLocalizations(command, "description").get(locale);
        return localized == null ? command.getDescription(locale) : localized;
    }

    public String getLocalizedCommandText(
            SlashCommand command,
            long guildId,
            String suffix,
            String fallback
    ) {
        return getLocalizedCommandText(command, guildId, 0L, suffix, fallback);
    }

    public String getLocalizedCommandText(
            SlashCommand command,
            long guildId,
            long userId,
            String suffix,
            String fallback
    ) {
        if (localeService == null) {
            return fallback;
        }
        String key = commandKey(command, suffix);
        String translated = command.getPlugin() == null
                ? localeService.getSystemText(guildId, userId, key)
                : localeService.get(command.getPlugin(), guildId, userId, key);
        return key.equals(translated) ? fallback : translated;
    }

    private void applyLocalizations(SlashCommand command, SlashCommandData data) {
        getLocalizations(command, "name").forEach(data::setNameLocalization);
        getLocalizations(command, "description").forEach(data::setDescriptionLocalization);
        command.getOptions().forEach(option -> applyOptionLocalizations(command, "option", option));
        command.getSubcommands().forEach(subcommand -> applySubcommandLocalizations(command, subcommand));
    }

    private void applySubcommandLocalizations(SlashCommand command, SubcommandData subcommand) {
        String base = "subcommand." + subcommand.getName();
        subcommand.setDescription(getDefaultText(command, base + ".description", subcommand.getDescription()));
        getLocalizations(command, base + ".name").forEach(subcommand::setNameLocalization);
        getLocalizations(command, base + ".description").forEach(subcommand::setDescriptionLocalization);
        subcommand.getOptions().forEach(option ->
                applyOptionLocalizations(command, base + ".option", option)
        );
    }

    private void applyOptionLocalizations(SlashCommand command, String prefix, OptionData option) {
        String base = prefix + "." + option.getName();
        option.setDescription(getDefaultText(command, base + ".description", option.getDescription()));
        option.setNameLocalizations(Map.of());
        getLocalizations(command, base + ".description").forEach(option::setDescriptionLocalization);
        for (Command.Choice choice : option.getChoices()) {
            choice.setName(getDefaultText(
                    command,
                    base + ".choice." + choice.getAsString(),
                    choice.getName()
            ));
            getLocalizations(command, base + ".choice." + choice.getAsString())
                    .forEach(choice::setNameLocalization);
        }
    }

    private Map<DiscordLocale, String> getLocalizations(SlashCommand command, String suffix) {
        if (localeService == null) {
            return Map.of();
        }
        return localeService.getDiscordLocalizations(command.getPlugin(), commandKey(command, suffix));
    }

    private String getDefaultText(SlashCommand command, String suffix, String fallback) {
        if (localeService == null) {
            return fallback;
        }
        return localeService.getDefaultText(command.getPlugin(), commandKey(command, suffix), fallback);
    }

    private static String commandKey(SlashCommand command, String suffix) {
        return "cmd." + command.getName() + "." + suffix;
    }

    /**
     * 登録されている全コマンドのリストを取得する（読み取り専用）
     */
    public java.util.Collection<SlashCommand> getAllCommands() {
        return java.util.Collections.unmodifiableCollection(commandMap.values());
    }

    /**
     * 名前でコマンドを検索する
     */
    public SlashCommand getCommand(String name) {
        return commandMap.get(name);
    }

    /** Returns the first registered slash command that provides the setup guide integration. */
    public Optional<SetupGuide> setupGuide() {
        return commandMap.values().stream()
                .filter(SetupGuide.class::isInstance)
                .sorted(Comparator.comparing(SlashCommand::getName))
                .map(SetupGuide.class::cast)
                .findFirst();
    }

    private boolean isLegacyAutoCommandHidden(SlashCommand command) {
        return "auto".equals(command.getName()) && setupGuide().isPresent();
    }

    public List<CommandCatalogEntry> getCommandCatalog(long guildId) {
        return getCommandCatalog(guildId, 0L);
    }

    public List<CommandCatalogEntry> getCommandCatalog(long guildId, long userId) {
        ArrayList<CommandCatalogEntry> entries = new ArrayList<>();
        commandMap.values().stream()
                .filter(command -> isCatalogVisible(command, userId))
                .forEach(command -> entries.add(toCatalogEntry(command, guildId, userId)));
        rawCommandMap.values().forEach(registration -> entries.add(toCatalogEntry(registration, guildId, userId)));
        entries.sort(Comparator
                .comparing(CommandCatalogEntry::pluginName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(CommandCatalogEntry::name, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(entries);
    }

    public Optional<CommandCatalogEntry> getCommandCatalogEntry(String name, long guildId) {
        return getCommandCatalogEntry(name, guildId, 0L);
    }

    public Optional<CommandCatalogEntry> getCommandCatalogEntry(String name, long guildId, long userId) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        SlashCommand command = commandMap.get(name);
        if (command != null) {
            return isCatalogVisible(command, userId)
                    ? Optional.of(toCatalogEntry(command, guildId, userId))
                    : Optional.empty();
        }
        RawCommandRegistration registration = rawCommandMap.get(name);
        return registration == null ? Optional.empty() : Optional.of(toCatalogEntry(registration, guildId, userId));
    }

    private CommandCatalogEntry toCatalogEntry(SlashCommand command, long guildId, long userId) {
        HelpInfo help = command.getHelpInfo();
        String description = getLocalizedCommandText(command, guildId, userId, "description", command.getDescription());
        String usage = help == null
                ? "/" + command.getName()
                : getLocalizedCommandText(command, guildId, userId, "help.usage", help.getUsage());
        String detail = help == null
                ? description
                : getLocalizedCommandText(command, guildId, userId, "help.detail", help.getDetail());
        return new CommandCatalogEntry(
                command.getName(),
                description,
                usage,
                detail,
                help == null ? List.of() : help.getExamples(),
                pluginId(command.getPlugin()),
                pluginName(command.getPlugin()),
                false
        );
    }

    private CommandCatalogEntry toCatalogEntry(RawCommandRegistration registration, long guildId, long userId) {
        CommandData command = registration.command();
        boolean contextMenu = !(command instanceof SlashCommandData);
        String description = command instanceof SlashCommandData slashCommand
                ? slashCommand.getDescription()
                : contextMenuDescription(guildId, userId);
        return new CommandCatalogEntry(
                command.getName(),
                description,
                contextMenu ? command.getName() : "/" + command.getName(),
                description,
                List.of(),
                pluginId(registration.plugin()),
                pluginName(registration.plugin()),
                contextMenu
        );
    }

    private String contextMenuDescription(long guildId, long userId) {
        if (localeService == null) {
            return "Context-menu action";
        }
        String translated = localeService.getSystemText(guildId, userId, "help.context-menu");
        return "help.context-menu".equals(translated) ? "Context-menu action" : translated;
    }

    private static String pluginId(XrossPlugin plugin) {
        return plugin == null ? "XROSS-SYSTEM" : plugin.getMeta().getId();
    }

    private static String pluginName(XrossPlugin plugin) {
        return plugin == null ? "System" : plugin.getMeta().getName();
    }

    private boolean isCatalogVisible(SlashCommand command, long userId) {
        if (isLegacyAutoCommandHidden(command)) return false;
        // Before init there is no authenticated caller context (unit tests and
        // command-definition tooling). Runtime catalogs always have an engine.
        if (engine == null) return true;
        return switch (command.getName()) {
            case "xross-admin-editor" ->
                    engine.getConfiguration().botAdministratorIds().contains(userId);
            case "xross-console", "master-volume" -> {
                XrossConsoleService console = engine.getServiceManager().getService(XrossConsoleService.class);
                yield console != null && console.isAdministrator(userId);
            }
            default -> true;
        };
    }

    // ===================================================================================
    // 実行処理
    // ===================================================================================

    public void dispatch(SlashCommandInteractionEvent event) {
        String commandName = event.getName();
        if ("auto".equals(commandName)) {
            Optional<SetupGuide> guide = setupGuide();
            if (guide.isPresent()) {
                event.reply("初期設定ガイドはこちらです: " + guide.get().setupCommandMention())
                        .setEphemeral(true)
                        .queue();
                return;
            }
        }
        SlashCommand command = commandMap.get(commandName);

        if (command == null) {
            RawCommandRegistration raw = rawCommandMap.get(commandName);
            if (raw != null) {
                long userId = event.getUser().getIdLong();
                String rawPluginId = raw.plugin() == null ? "SYSTEM" : raw.plugin().getMeta().getId();
                if (!pauseService.canExecute(userId, rawPluginId, commandName)) {
                event.reply(systemText(event, "error.command-paused", "このコマンドは一時停止中です。"))
                        .setEphemeral(true).queue();
                }
                // Listener-backed context commands execute in their JDA listener.
                return;
            }
            // Discord上にはあるがBot内部にない場合
            event.reply(systemText(event, "error.command-not-registered", "コマンド定義がBot内に見つかりません。"))
                    .setEphemeral(true).queue();
            return;
        }

        // System Command (Pluginがnull) はPauseチェックをバイパスする、等の特例措置を入れることも可能
        // ここでは通常通りチェックする
        String pluginId = (command.getPlugin() != null) ? command.getPlugin().getMeta().getId() : "SYSTEM";
        long userId = event.getUser().getIdLong();

        if (!pauseService.canExecute(userId, pluginId, commandName)) {
            event.reply(systemText(event, "error.command-paused", "このコマンドは一時停止中です。"))
                    .setEphemeral(true).queue();
            return;
        }

        if (!ringPermits(command, event)) {
            event.reply(systemText(event, "error.command-ring", "このコマンドはこのサーバーではまだ利用できません。"))
                    .setEphemeral(true).queue();
            return;
        }

        XrossPlugin owner = command.getPlugin();
        boolean baton = owner != null && owner.isBatonEnabled();
        try (var ticket = baton ? com.ztraqto.openxross.api.plugin.BatonTasks.enter(owner.getBatonWorkTracker()) : null) {
            if (baton && ticket == null) {
                event.reply("更新中です。しばらくしてからもう一度お試しください。")
                        .setEphemeral(true).queue();
                return;
            }
            // 【修正】ここで command インスタンスを渡す
            CommandContext ctx = new CommandContext(engine, event, command);
            command.execute(ctx);
        } catch (Exception e) {
            logger.error("Error executing command: /" + commandName, e);
            if (event.isAcknowledged()) {
                event.getHook().sendMessage(systemText(event, "error.internal", "内部エラーが発生しました。"))
                        .setEphemeral(true).queue();
            } else {
                event.reply(systemText(event, "error.internal", "内部エラーが発生しました。"))
                        .setEphemeral(true).queue();
            }
        }
    }

    /** Ring Rollout (1.9.0): a {@link Ring} command needs a plugin rollout that knows the ring. */
    static void validateRingGate(XrossPlugin plugin, SlashCommand command) {
        Ring ring = command.getClass().getAnnotation(Ring.class);
        if (ring == null) return;
        RingRollout rollout = plugin == null ? null : plugin.getRingRollout();
        if (rollout == null) {
            throw new IllegalStateException("/" + command.getName() + " uses @Ring but its plugin has not defined a Ring Rollout.");
        }
        if (rollout.ringIndex(ring.value()) < 0) {
            throw new IllegalStateException("/" + command.getName() + " uses unknown ring '" + ring.value()
                    + "'; known rings: " + rollout.rings() + ".");
        }
        if (!ring.feature().isEmpty()) {
            rollout.registerFeature(RolloutFeature.rolledOutThrough(ring.feature(), ring.value()));
        }
    }

    /** Fails closed on any resolution error. */
    static boolean ringPermits(SlashCommand command, Long guildId) {
        Ring ring = command.getClass().getAnnotation(Ring.class);
        if (ring == null) return true;
        try {
            RingRollout rollout = command.getPlugin() == null ? null : command.getPlugin().getRingRollout();
            if (rollout == null) return false;
            RolloutContext context = guildId == null ? RolloutContext.global() : RolloutContext.guild(guildId);
            if (!ring.feature().isEmpty()) return rollout.enabled(ring.feature(), context);
            int limit = rollout.ringIndex(ring.value());
            int actual = rollout.ringIndex(rollout.ring(context));
            return limit >= 0 && actual >= 0 && actual <= limit;
        } catch (RuntimeException failure) {
            logger.warn("Ring Rollout gate for /{} failed; denying.", command.getName(), failure);
            return false;
        }
    }

    private static boolean ringPermits(SlashCommand command, SlashCommandInteractionEvent event) {
        return ringPermits(command, event.getGuild() == null ? null : event.getGuild().getIdLong());
    }

    private String systemText(SlashCommandInteractionEvent event, String key, String fallback) {
        if (localeService == null) return fallback;
        long guildId = event.getGuild() == null ? 0L : event.getGuild().getIdLong();
        String translated = localeService.getSystemText(guildId, event.getUser().getIdLong(), key);
        return key.equals(translated) ? fallback : translated;
    }

    private record RawCommandRegistration(XrossPlugin plugin, CommandData command) {
    }
}
