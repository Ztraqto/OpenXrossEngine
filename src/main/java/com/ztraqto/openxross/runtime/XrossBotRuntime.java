package com.ztraqto.openxross.runtime;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionDisconnectEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.sharding.ShardManager;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.runtime.XrossRuntime;
import com.ztraqto.openxross.core.EngineEventListener;
import com.ztraqto.openxross.core.PluginManager;
import com.ztraqto.openxross.core.ServiceManager;
import com.ztraqto.openxross.core.bus.PluginBus;
import com.ztraqto.openxross.core.command.LanguageCommand;
import com.ztraqto.openxross.core.command.EditorCommand;
import com.ztraqto.openxross.core.command.ServerSettingsCommand;
import com.ztraqto.openxross.core.command.EditorReloadListener;
import com.ztraqto.openxross.core.command.UserSettingsCommand;
import com.ztraqto.openxross.core.command.ApplySettingsCommand;
import com.ztraqto.openxross.core.command.MasterVolumeCommand;
import com.ztraqto.openxross.core.command.SystemHelpCommand;
import com.ztraqto.openxross.core.command.PrivacyPolicyCommand;
import com.ztraqto.openxross.core.command.HelpHomeListener;
import com.ztraqto.openxross.core.command.VolumeCommand;
import com.ztraqto.openxross.core.command.XrossSystemCommand;
import com.ztraqto.openxross.core.command.DebugCommand;
import com.ztraqto.openxross.core.command.AutoSetupCommand;
import com.ztraqto.openxross.core.command.XrossConsoleCommand;
import com.ztraqto.openxross.core.command.XrossAdminEditorCommand;
import com.ztraqto.openxross.service.CommandService;
import com.ztraqto.openxross.service.sync.CommandAutoSync;
import com.ztraqto.openxross.service.sync.CommandSyncStateStore;
import com.ztraqto.openxross.config.XrossLocalConfiguration;
import com.ztraqto.openxross.service.BotStatusService;
import com.ztraqto.openxross.service.XrossConsoleService;
import com.ztraqto.openxross.service.ShardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class XrossBotRuntime implements XrossRuntime {

    private static final Logger logger = LoggerFactory.getLogger(XrossBotRuntime.class);

    private final XrossEngine engine;
    private final String token;
    private final XrossDbClient databaseClient;

    private ShardManager shardManager;
    private com.ztraqto.openxross.runtime.channel.ChannelRelay channelRelay;
    private ServiceManager serviceManager;
    private PluginManager pluginManager;
    private PluginBus pluginBus;
    private boolean running;
    private final Set<Integer> liveShards = new TreeSet<>();
    private final java.util.Map<Integer, JDA> closingShards = new java.util.concurrent.ConcurrentHashMap<>();
    public synchronized boolean isShardStopped(int id) {
        JDA closing = closingShards.get(id);
        if (closing == null) return !liveShards.contains(id);
        return closing.getStatus() == JDA.Status.SHUTDOWN;
    }

    public XrossBotRuntime(XrossEngine engine, String token, XrossDbClient databaseClient) {
        this.engine = engine;
        this.token = token;
        this.databaseClient = databaseClient;
    }

    @Override
    public synchronized void start() throws Exception {
        if (running) {
            throw new IllegalStateException("Xross Bot runtime is already running.");
        }

        long bootStart = System.currentTimeMillis();
        logger.info("Starting Xross Bot runtime...");

        try {
            pluginBus = new PluginBus();
            serviceManager = new ServiceManager(engine, databaseClient);
            serviceManager.init();
            pluginManager = new PluginManager(engine);
            byte[] supervisorState = engine.consumeSupervisorHandoff();
            if (supervisorState != null) {
                try { pluginManager.prepareSupervisorState(supervisorState); }
                finally { java.util.Arrays.fill(supervisorState, (byte) 0); }
            }

            registerSystemCommands();
            connectDiscord();
            if (engine.getConfiguration().cluster().enabled() || engine.getConfiguration().shards().shardIds().size() != engine.getConfiguration().shards().totalShards()) {
                channelRelay = new com.ztraqto.openxross.runtime.channel.ChannelRelay(databaseClient, engine.getConfiguration().cluster().clusterId(), channelApplicationId(token), this::channelOwnership,
                        (target, message, ownership) -> engine.getChannelUtil().sendLocal(target, message, ownership));
                channelRelay.start();
            }
            ShardService shardService = serviceManager.getService(ShardService.class);
            if (shardService != null) {
                shardService.attach(shardManager);
            }
            serviceManager.getService(BotStatusService.class).attach(shardManager);
            serviceManager.getService(XrossConsoleService.class).attach(shardManager, pluginManager);
            pluginManager.loadAll();
            pluginManager.finishSupervisorStateRestore();
            startPluginWatcher(pluginManager::startWatching);
            startCommandAutoSync();

            running = true;
            logger.info("Xross Bot runtime started in {} ms.", System.currentTimeMillis() - bootStart);
        } catch (Exception exception) {
            stop();
            throw exception;
        }
    }

    private CommandAutoSync commandAutoSync;
    private java.util.concurrent.ScheduledExecutorService commandSyncScheduler;

    /**
     * Fingerprint-based global slash-command sync (1.9.4). Runs once after READY and plugin load,
     * then again (debounced) whenever the command set changes. Only the node that owns shard 0
     * performs it, so a multi-node cluster pushes the global command set exactly once.
     */
    private void startCommandAutoSync() {
        CommandService commandService = serviceManager.getService(CommandService.class);
        if (commandService == null || shardManager == null) return;
        boolean enabled = true;
        String stateFile = "data/" + CommandSyncStateStore.FILE_NAME;
        try {
            enabled = XrossLocalConfiguration.bool("commands.autoSync", CommandAutoSync.AUTOSYNC_ENV, true);
            stateFile = XrossLocalConfiguration.string("commands.stateFile", CommandAutoSync.STATE_FILE_ENV, stateFile);
        } catch (RuntimeException invalid) {
            logger.warn("Invalid command auto-sync configuration ({}); using defaults.", invalid.getMessage());
        }
        boolean force = Boolean.getBoolean(CommandAutoSync.FORCE_PROPERTY);
        ShardManager manager = shardManager;
        commandSyncScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "OpenXross-CommandSync");
            thread.setDaemon(true);
            return thread;
        });
        commandAutoSync = new CommandAutoSync(
                commandService::globalCommandSnapshot,
                () -> {
                    JDA shardZero = manager.getShardById(0);
                    return shardZero == null ? null : new JdaCommandGateway(shardZero);
                },
                () -> manager.getShardById(0) != null,
                new CommandSyncStateStore(java.nio.file.Path.of(stateFile).toAbsolutePath().normalize()),
                enabled, commandSyncScheduler, java.time.Clock.systemUTC());
        CommandAutoSync sync = commandAutoSync;
        commandService.setGlobalSyncRecorder(list -> {
            JDA shardZero = manager.getShardById(0);
            if (shardZero != null) sync.recordManualSync(new JdaCommandGateway(shardZero).applicationId(), list);
        });
        sync.scheduleStartupCheck(force);
        commandService.setCommandSetListener(sync::commandSetChanged);
    }

    private void stopCommandAutoSync() {
        if (serviceManager != null) {
            CommandService commandService = serviceManager.getService(CommandService.class);
            if (commandService != null) {
                commandService.setCommandSetListener(null);
                commandService.setGlobalSyncRecorder(null);
            }
        }
        if (commandAutoSync != null) {
            commandAutoSync.close();
            commandAutoSync = null;
        }
        if (commandSyncScheduler != null) {
            commandSyncScheduler.shutdownNow();
            commandSyncScheduler = null;
        }
    }

    private record JdaCommandGateway(JDA jda) implements CommandAutoSync.Gateway {
        @Override
        public String applicationId() {
            return jda.getSelfUser().getApplicationId();
        }

        @Override
        public java.util.concurrent.CompletableFuture<?> overwriteGlobal(List<net.dv8tion.jda.api.interactions.commands.build.CommandData> commands) {
            return jda.updateCommands().addCommands(commands).submit();
        }
    }

    static void startPluginWatcher(PluginWatcher watcher) {
        try {
            watcher.start();
        } catch (IOException exception) {
            logger.warn("Plugin hot reload is unavailable; continuing without directory watching.", exception);
        }
    }

    @FunctionalInterface
    interface PluginWatcher {
        void start() throws IOException;
    }

    @Override
    public synchronized void stop() {
        stopCommandAutoSync();
        // Notify stateful plugins before they are unloaded so they can persist
        // ephemeral shard-local state (for example preAd checkpoints) before a
        // reshard or normal shutdown.
        ShardService shardService = serviceManager != null ? serviceManager.getService(ShardService.class) : null;
        if (shardService != null && shardManager != null) {
            shardService.notifyStoppingAll();
        }

        if (pluginManager != null) {
            pluginManager.unloadAll();
            pluginManager = null;
        }
        if (channelRelay != null) {
            channelRelay.close();
            channelRelay = null;
        }

        if (serviceManager != null) {
            XrossConsoleService consoleService = serviceManager.getService(XrossConsoleService.class);
            if (consoleService != null) {
                consoleService.detach();
            }
        }

        if (shardManager != null) {
            List<JDA> shards = List.copyOf(shardManager.getShards());
            shardManager.shutdown();
            for (JDA shard : shards) {
                try {
                    if (!shard.awaitShutdown(Duration.ofSeconds(engine.getConfiguration().shards().shutdownTimeoutSeconds()))) {
                        shard.shutdownNow();
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    shard.shutdownNow();
                }
            }
            shardManager = null;
        }

        if (serviceManager != null) {
            serviceManager.shutdown();
            serviceManager = null;
        }

        if (databaseClient != null) {
            databaseClient.close();
        }
        pluginBus = null;

        if (running) {
            logger.info("Xross Bot runtime stopped.");
        }
        running = false;
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    public JDA getJda() {
        if (shardManager == null || shardManager.getShards().isEmpty()) {
            return null;
        }
        return shardManager.getShards().get(0);
    }

    public ShardManager getShardManager() {
        return shardManager;
    }

    public com.ztraqto.openxross.runtime.channel.ChannelRelay getChannelRelay() { return channelRelay; }

    /** Open the experimental Supervisor barrier only on a stable, fully owned standalone topology. */
    public synchronized com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain openSupervisorDrain() throws Exception {
        if (!running || shardManager == null || pluginManager == null || serviceManager == null) throw new IllegalStateException("Bot runtime is not running");
        var config = engine.getConfiguration();
        if (config.cluster().enabled() || config.shards().autoScaleEnabled() || config.shards().shardIds().size() != config.shards().totalShards()) {
            throw new IllegalStateException("Supervisor Engine drain requires a stable standalone shard topology");
        }
        ShardManager manager = shardManager;
        List<JDA> original = List.copyOf(manager.getShards());
        Set<Integer> expected = Set.copyOf(config.shards().shardIds());
        java.util.function.Supplier<Set<Integer>> connected = () -> manager.getShards().stream()
                .filter(jda -> jda.getStatus() == JDA.Status.CONNECTED)
                .map(jda -> jda.getShardInfo().getShardId()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (!connected.get().equals(expected) || original.size() != expected.size()) throw new IllegalStateException("Not all configured shards are connected");
        return com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain.open(pluginManager, serviceManager.getService(ShardService.class).work(), connected,
                () -> original.stream().allMatch(jda -> jda.getStatus() == JDA.Status.SHUTDOWN));
    }

    private com.ztraqto.openxross.runtime.channel.ChannelRelay.Ownership channelOwnership() {
        List<Integer> shards = shardManager == null ? List.of() : shardManager.getShards().stream()
                .filter(jda -> jda.getStatus() == JDA.Status.CONNECTED)
                .map(jda -> jda.getShardInfo().getShardId()).sorted().toList();
        return new com.ztraqto.openxross.runtime.channel.ChannelRelay.Ownership(engine.getConfiguration().shards().totalShards(), shards);
    }

    private static String channelApplicationId(String token) {
        String first = token.trim().split("\\.", 2)[0];
        String id = new String(java.util.Base64.getUrlDecoder().decode(first + "=".repeat((4 - first.length() % 4) % 4)), java.nio.charset.StandardCharsets.UTF_8);
        if (!id.matches("[0-9]{2,32}")) throw new IllegalArgumentException("Discord token application identity is invalid");
        return id;
    }

    public ServiceManager getServiceManager() {
        return serviceManager;
    }

    public PluginManager getPluginManager() {
        return pluginManager;
    }

    public PluginBus getPluginBus() {
        return pluginBus;
    }

    public void notifyTopologyChanging(int previousTotal, int newTotal) {
        if (serviceManager == null) return;
        ShardService shardService = serviceManager.getService(ShardService.class);
        if (shardService != null) shardService.notifyTopologyChanging(previousTotal, newTotal);
    }

    public void notifyTopologyChanged(int previousTotal, int newTotal) {
        if (serviceManager == null) return;
        ShardService shardService = serviceManager.getService(ShardService.class);
        if (shardService != null) shardService.notifyTopologyChanged(previousTotal, newTotal);
    }

    private void registerSystemCommands() {
        CommandService commandService = serviceManager.getService(CommandService.class);
        if (commandService == null) {
            throw new IllegalStateException("CommandService was not initialized.");
        }

        commandService.register(null, new XrossSystemCommand());
        commandService.register(null, new DebugCommand());
        commandService.register(null, new AutoSetupCommand());
        commandService.register(null, new SystemHelpCommand());
        commandService.register(null, new PrivacyPolicyCommand(engine));
        commandService.register(null, new LanguageCommand(engine));
        commandService.register(null, new VolumeCommand());
        commandService.register(null, new MasterVolumeCommand());
        commandService.register(null, new EditorCommand());
        commandService.register(null, new ServerSettingsCommand());
        commandService.register(null, new XrossAdminEditorCommand());
        commandService.register(null, new UserSettingsCommand());
        commandService.register(null, new ApplySettingsCommand());
        commandService.register(null, new XrossConsoleCommand());
    }

    private void connectDiscord() throws InterruptedException {
        boolean failover = engine.getShardFailover() != null;
        int expectedShards = failover ? 0 : engine.getConfiguration().shards().shardIds().size();
        CountDownLatch readyLatch = new CountDownLatch(expectedShards);
        boolean presenceEnabled = PrivacyCacheConfiguration.presenceEnabledFromRuntime();
        boolean messageContentEnabled = PrivacyCacheConfiguration.messageContentEnabledFromRuntime();
        boolean guildMembersEnabled = PrivacyCacheConfiguration.guildMembersEnabledFromRuntime();
        PrivacyCacheConfiguration.Profile cacheProfile = PrivacyCacheConfiguration.profile(
                System.getenv(PrivacyCacheConfiguration.PROFILE_ENV), guildMembersEnabled);
        // Validate before any builder/network work so unsupported combinations fail fast.
        PrivacyCacheConfiguration.validate(cacheProfile, presenceEnabled, guildMembersEnabled);
        DefaultShardManagerBuilder builder = DefaultShardManagerBuilder.createDefault(token);
        builder.setAudioModuleConfig(new net.dv8tion.jda.api.audio.AudioModuleConfig()
                .withDaveSessionFactory(new moe.kyokobot.libdave.jda.LDJDADaveSessionFactory(
                        new moe.kyokobot.libdave.NativeDaveFactory())));
        configureGateway(builder, cacheProfile, presenceEnabled, messageContentEnabled, guildMembersEnabled);
        logger.info("Discord gateway intents requested: {} (member cache profile={}; privileged opt-ins: "
                        + "MESSAGE_CONTENT={}, GUILD_MEMBERS={}, GUILD_PRESENCES={}).",
                requestedIntents(presenceEnabled, messageContentEnabled, guildMembersEnabled), cacheProfile,
                messageContentEnabled, guildMembersEnabled, presenceEnabled);
        builder.setBulkDeleteSplittingEnabled(false);
        builder.setShardsTotal(engine.getConfiguration().shards().totalShards());
        builder.setShards(engine.getConfiguration().shards().shardIdArray());
        builder.addEventListeners(new com.ztraqto.openxross.core.supervisor.SupervisorCoreInteractionGate(
                serviceManager.getService(ShardService.class).work(),
                List.of(new EngineEventListener(engine), new HelpHomeListener(engine), new EditorReloadListener(engine))));
        builder.addEventListeners(new ShardLifecycleAdapter(readyLatch, serviceManager.getService(ShardService.class)));
        if (failover) {
            builder.setUseShutdownNow(true);
            builder.setSessionController(new com.ztraqto.openxross.runtime.cluster.XrossFailoverSessionController(engine.getShardFailover()));
        }
        // A failover runtime initializes services/plugins without opening an unleased Gateway connection.
        shardManager = builder.build(!failover);

        int readyTimeoutSeconds = engine.getConfiguration().shards().readyTimeoutSeconds();
        if (!readyLatch.await(readyTimeoutSeconds, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Discord shards did not become ready within " + readyTimeoutSeconds + " seconds.");
        }
        logger.info(
                "Discord shards ready: {} of {} (configured total: {}).",
                expectedShards,
                expectedShards,
                engine.getConfiguration().shards().totalShards()
        );
    }

    /** Updates only the affected shards; the manager, plugins and surviving JDA instances stay alive. */
    public synchronized void applyLiveShardOwnership(Set<Integer> desired) {
        if (shardManager == null) return;
        for (int id : Set.copyOf(liveShards)) {
            if (!desired.contains(id)) {
                JDA shard = shardManager.getShardById(id);
                if (shard != null) {
                      closingShards.put(id, shard);
                    shard.shutdownNow();
                    // Lease fencing must never wait for a plugin's persistence/network callback.
                    var service = serviceManager.getService(ShardService.class);
                    java.util.concurrent.CompletableFuture.runAsync(() -> service.notifyStopping(shard));
                }
                shardManager.shutdown(id);
                liveShards.remove(id);
            }
        }
        for (int id : new TreeSet<>(desired)) {
              if (liveShards.add(id)) { closingShards.remove(id); shardManager.start(id); }
        }
        if (desired.contains(0) && commandAutoSync != null) {
            // This node just took over shard 0: re-check (debounced; a no-op when the fingerprint matches).
            commandAutoSync.commandSetChanged();
        }
    }

    /** Package-visible so the exact production builder path has a network-free test. */
    static DefaultShardManagerBuilder configurePrivacyCaches(DefaultShardManagerBuilder builder) {
        return configurePrivacyCaches(builder, PrivacyCacheConfiguration.Profile.FULL);
    }

    static DefaultShardManagerBuilder configurePrivacyCaches(DefaultShardManagerBuilder builder,
                                                               PrivacyCacheConfiguration.Profile profile) {
        return configurePrivacyCaches(builder, profile, false);
    }

    static DefaultShardManagerBuilder configurePrivacyCaches(DefaultShardManagerBuilder builder,
                                                               PrivacyCacheConfiguration.Profile profile,
                                                               boolean presenceEnabled) {
        PrivacyCacheConfiguration.apply(builder, profile, presenceEnabled);
        return builder;
    }

    /**
     * Non-privileged gateway intents every Bot runtime requests. Privileged intents
     * (MESSAGE_CONTENT, GUILD_MEMBERS, GUILD_PRESENCES) are explicit opt-ins since 1.9.4.
     */
    static final List<GatewayIntent> BASE_INTENTS = List.of(
            GatewayIntent.GUILD_MESSAGES,
            GatewayIntent.GUILD_VOICE_STATES
    );

    /** The exact, ordered set of intents for the given opt-ins (pure; used for logging and tests). */
    static List<GatewayIntent> requestedIntents(boolean presenceEnabled, boolean messageContentEnabled,
                                                boolean guildMembersEnabled) {
        java.util.ArrayList<GatewayIntent> intents = new java.util.ArrayList<>(BASE_INTENTS);
        if (messageContentEnabled) intents.add(GatewayIntent.MESSAGE_CONTENT);
        if (guildMembersEnabled) intents.add(GatewayIntent.GUILD_MEMBERS);
        if (presenceEnabled) intents.add(GatewayIntent.GUILD_PRESENCES);
        return List.copyOf(intents);
    }

    /**
     * Applies the intent and cache configuration used by {@link #connectDiscord()}.
     * Package-visible so the production builder path has a network-free test.
     *
     * <p>Presence, member and message-content intents are privileged and are enabled
     * only when the host explicitly opts in (and has enabled them in the Discord
     * Developer Portal). {@code GUILD_PRESENCES} also needs JDA's {@code ONLINE_STATUS}
     * cache, which {@link PrivacyCacheConfiguration#apply} enables.
     *
     * @throws IllegalArgumentException for FULL without GUILD_MEMBERS, or presence with LEAN
     */
    static DefaultShardManagerBuilder configureGateway(DefaultShardManagerBuilder builder,
                                                         PrivacyCacheConfiguration.Profile profile,
                                                         boolean presenceEnabled,
                                                         boolean messageContentEnabled,
                                                         boolean guildMembersEnabled) {
        PrivacyCacheConfiguration.validate(profile, presenceEnabled, guildMembersEnabled);
        configurePrivacyCaches(builder, profile, presenceEnabled);
        builder.enableIntents(requestedIntents(presenceEnabled, messageContentEnabled, guildMembersEnabled));
        return builder;
    }

    private static final class ShardLifecycleAdapter extends ListenerAdapter {
        private final CountDownLatch readyLatch;
        private final ShardService shardService;

        private ShardLifecycleAdapter(CountDownLatch readyLatch, ShardService shardService) {
            this.readyLatch = readyLatch;
            this.shardService = shardService;
        }

        @Override
        public void onReady(ReadyEvent event) {
            if (shardService != null) {
                shardService.notifyReady(event.getJDA());
            }
            readyLatch.countDown();
        }

        @Override
        public void onSessionDisconnect(SessionDisconnectEvent event) {
            if (shardService != null) {
                shardService.notifyDisconnected(event.getJDA());
            }
        }

        @Override
        public void onSessionResume(SessionResumeEvent event) {
            if (shardService != null) {
                shardService.notifyResumed(event.getJDA());
            }
        }

        @Override
        public void onSessionRecreate(SessionRecreateEvent event) {
            if (shardService != null) {
                shardService.notifyRecreated(event.getJDA());
            }
        }

        @Override
        public void onShutdown(ShutdownEvent event) {
            if (shardService != null) {
                shardService.notifyShutdown(event.getJDA());
            }
        }
    }
}
