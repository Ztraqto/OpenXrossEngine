package com.ztraqto.openxross.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.entities.ApplicationInfo;
import net.dv8tion.jda.api.entities.ApplicationTeam;
import net.dv8tion.jda.api.entities.TeamMember;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.sharding.ShardManager;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import com.ztraqto.openxross.api.console.XrossConsoleScope;
import com.ztraqto.openxross.api.database.XrossDbClient;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.core.PluginManager;
import com.ztraqto.openxross.core.console.DiscordConsoleAppender;
import com.ztraqto.openxross.core.security.SecureJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class XrossConsoleService implements IService {

    private static final Logger logger = LoggerFactory.getLogger(XrossConsoleService.class);
    private static final XrossDbKey SETTINGS_KEY = new XrossDbKey("xross-console", "settings", "primary");
    private static final int MAX_QUEUED_LINES = 1000;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);

    private final XrossDbClient databaseClient;
    private final ObjectMapper mapper = SecureJson.newMapper();
    private final ArrayBlockingQueue<String> logQueue = new ArrayBlockingQueue<>(MAX_QUEUED_LINES);

    private XrossEngine engine;
    private ShardManager shardManager;
    private PluginManager pluginManager;
    private volatile long channelId;
    private volatile XrossConsoleScope scope = XrossConsoleScope.LIFECYCLE_ONLY;
    private final Set<Long> applicationAdministratorIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService flushExecutor;
    private DiscordConsoleAppender appender;
    private QuiclusterConsole quiclusterConsole;
    private final java.util.function.LongSupplier clock;
    private long attachmentGeneration;
    private boolean applicationLookupInFlight;
    private boolean applicationAdministratorsLoaded;
    private long nextApplicationLookupAt;
    private boolean connectionNoticePending;
    private boolean connectionNoticeInFlight;
    private long nextConnectionNoticeAt;
    private static final long CONNECTION_RETRY_MILLIS = 30_000L;

    public XrossConsoleService(XrossDbClient databaseClient) {
        this(databaseClient, System::currentTimeMillis);
    }

    XrossConsoleService(XrossDbClient databaseClient, java.util.function.LongSupplier clock) {
        this.databaseClient = databaseClient;
        this.clock = clock;
    }

    @Override
    public void init(XrossEngine engine) {
        this.engine = engine;
        databaseClient.read(SETTINGS_KEY).ifPresent(record -> {
            ConsoleSettings settings = mapper.convertValue(record.payload(), ConsoleSettings.class);
            channelId = settings.channelId();
            scope = settings.scope() == null ? XrossConsoleScope.LIFECYCLE_ONLY : settings.scope().normalized();
        });
    }

    public synchronized void attach(ShardManager shardManager, PluginManager pluginManager) {
        detach();
        this.shardManager = shardManager;
        this.pluginManager = pluginManager;
        applicationAdministratorIds.clear();
        applicationAdministratorsLoaded = false;
        applicationLookupInFlight = false;
        nextApplicationLookupAt = 0L;
        connectionNoticePending = channelId != 0L;
        connectionNoticeInFlight = false;
        nextConnectionNoticeAt = 0L;

        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        appender = new DiscordConsoleAppender(this::acceptLog);
        appender.setContext(context);
        appender.setName("XrossDiscordConsole");
        appender.start();
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender);

        flushExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Xross-Console-Flush");
            thread.setDaemon(true);
            return thread;
        });
        flushExecutor.scheduleAtFixedRate(() -> {
            try {
                maintainConnection();
                flushLogs();
            } catch (RuntimeException failure) {
                logger.warn("Xross Console maintenance failed; retrying on the next tick.", failure);
            }
        }, 2, 2, TimeUnit.SECONDS);
        if (channelId == 0L) {
            logger.info("Xross Console has no bound channel; connection notifications are disabled.");
        }
    }

    /** Managed shards may be created after attach; keep setup pending until they exist. */
    synchronized void maintainConnection() {
        ShardManager manager = shardManager;
        if (manager == null || manager.getShards().isEmpty()) return;
        long generation = attachmentGeneration;
        long now = clock.getAsLong();
        if (!applicationAdministratorsLoaded && !applicationLookupInFlight && now >= nextApplicationLookupAt) {
            applicationLookupInFlight = true;
            try {
                manager.retrieveApplicationInfo().queue(info -> {
                    synchronized (this) {
                        if (generation != attachmentGeneration) return;
                        loadApplicationAdministrators(info);
                        applicationAdministratorsLoaded = true;
                        applicationLookupInFlight = false;
                    }
                }, failure -> applicationLookupFailed(generation, failure));
            } catch (RuntimeException failure) {
                applicationLookupFailed(generation, failure);
            }
        }
        if (!connectionNoticePending || connectionNoticeInFlight || now < nextConnectionNoticeAt) return;
        TextChannel channel = getChannel();
        if (channel == null) return;
        long destination = channelId;
        connectionNoticeInFlight = true;
        try {
            channel.sendMessage("Xross Engineコンソールに接続しました。ログ範囲: `" + scope + "`").queue(ignored -> {
                synchronized (this) {
                    if (generation != attachmentGeneration || destination != channelId) return;
                    connectionNoticePending = false;
                    connectionNoticeInFlight = false;
                }
                logger.info("Xross Console connection notification delivered.");
            }, failure -> connectionNoticeFailed(generation, destination, failure));
        } catch (RuntimeException failure) {
            connectionNoticeFailed(generation, destination, failure);
        }
    }

    private synchronized void applicationLookupFailed(long generation, Throwable failure) {
        if (generation != attachmentGeneration) return;
        applicationLookupInFlight = false;
        nextApplicationLookupAt = clock.getAsLong() + CONNECTION_RETRY_MILLIS;
        logger.warn("Could not resolve Discord application owner; retrying in 30 seconds.", failure);
    }

    private synchronized void connectionNoticeFailed(long generation, long destination, Throwable failure) {
        if (generation != attachmentGeneration || destination != channelId) return;
        connectionNoticeInFlight = false;
        nextConnectionNoticeAt = clock.getAsLong() + CONNECTION_RETRY_MILLIS;
        logger.warn("Could not deliver Xross Console connection notification; retrying in 30 seconds.", failure);
    }

    @Override
    public void shutdown() {
        detach();
        shardManager = null;
        pluginManager = null;
        applicationAdministratorIds.clear();
    }

    public synchronized void detach() {
        if (quiclusterConsole != null) {
            quiclusterConsole.close();
            quiclusterConsole = null;
        }
        attachmentGeneration++;
        shardManager = null;
        connectionNoticePending = false;
        connectionNoticeInFlight = false;
        applicationLookupInFlight = false;
        if (appender != null) {
            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).detachAppender(appender);
            appender.stop();
            appender = null;
        }
        if (flushExecutor != null) {
            flushExecutor.shutdownNow();
            flushExecutor = null;
        }
        logQueue.clear();
    }

    @Override
    public String getName() {
        return "XrossConsoleService";
    }

    public boolean isAdministrator(long userId) {
        return applicationAdministratorIds.contains(userId)
                || engine.getConfiguration().botAdministratorIds().contains(userId);
    }

    private void loadApplicationAdministrators(ApplicationInfo applicationInfo) {
        applicationAdministratorIds.clear();
        if (applicationInfo.getOwner() != null) {
            applicationAdministratorIds.add(applicationInfo.getOwner().getIdLong());
        }
        ApplicationTeam team = applicationInfo.getTeam();
        if (team != null) {
            team.getMembers().stream()
                    .filter(member -> member.getMembershipState() == TeamMember.MembershipState.ACCEPTED)
                    .filter(member -> member.getRoleType() == TeamMember.RoleType.OWNER
                            || member.getRoleType() == TeamMember.RoleType.ADMIN)
                    .map(TeamMember::getUser)
                    .forEach(user -> applicationAdministratorIds.add(user.getIdLong()));
        }
        logger.info("Resolved {} Discord application administrator(s).", applicationAdministratorIds.size());
        if (quiclusterConsole == null && engine != null && engine.getConfiguration().cluster().autoManaged()) {
            quiclusterConsole = new QuiclusterConsole(this, engine, databaseClient, shardManager, applicationInfo.getId());
        }
    }

    public synchronized void bind(long channelId, XrossConsoleScope scope) {
        if (channelId <= 0L) {
            throw new IllegalArgumentException("A valid Discord text channel is required.");
        }
        this.channelId = channelId;
        connectionNoticePending = false;
        connectionNoticeInFlight = false;
        this.scope = scope == null ? XrossConsoleScope.LIFECYCLE_ONLY : scope.normalized();
        persistSettings();
        sendNotice("このチャンネルをXross Engineコンソールに設定しました。ログ範囲: `" + this.scope + "`");
    }

    public synchronized void unbind() {
        connectionNoticePending = false;
        connectionNoticeInFlight = false;
        if (channelId != 0L) {
            sendNotice("Xross Engineコンソールの接続を解除しました。");
        }
        channelId = 0L;
        persistSettings();
    }

    public synchronized void setScope(XrossConsoleScope scope) {
        this.scope = (scope == null ? XrossConsoleScope.LIFECYCLE_ONLY : scope.normalized());
        persistSettings();
        sendNotice("Xross Engineコンソールのログ範囲を `" + scope + "` に変更しました。");
    }

    public long getChannelId() {
        return channelId;
    }

    public XrossConsoleScope getScope() {
        return scope;
    }

    public PluginManager getPluginManager() {
        return pluginManager;
    }

    public void sendNotice(String message) {
        TextChannel channel = getChannel();
        if (channel != null) {
            channel.sendMessage(message).queue();
        }
    }

    private void acceptLog(ILoggingEvent event) {
        if (channelId == 0L || shardManager == null || scope == XrossConsoleScope.LIFECYCLE_ONLY) {
            return;
        }
        if (scope == XrossConsoleScope.WARNINGS_AND_LIFECYCLE && !event.getLevel().isGreaterOrEqual(Level.WARN)) {
            return;
        }

        String loggerName = event.getLoggerName();
        int separator = loggerName.lastIndexOf('.');
        if (separator >= 0) {
            loggerName = loggerName.substring(separator + 1);
        }
        String line = TIME_FORMAT.format(Instant.ofEpochMilli(event.getTimeStamp()))
                + " " + event.getLevel() + " " + loggerName + " - " + event.getFormattedMessage();
        if (event.getThrowableProxy() != null) {
            line += " (" + event.getThrowableProxy().getClassName() + ": " + event.getThrowableProxy().getMessage() + ")";
        }
        line = line.replace("```", "''' ");
        if (line.length() > 900) {
            line = line.substring(0, 897) + "...";
        }
        if (!logQueue.offer(line)) {
            logQueue.poll();
            logQueue.offer(line);
        }
    }

    private void flushLogs() {
        TextChannel channel = getChannel();
        if (channel == null || logQueue.isEmpty()) {
            return;
        }

        StringBuilder batch = new StringBuilder();
        while (true) {
            String line = logQueue.peek();
            if (line == null || batch.length() + line.length() + 1 > 1850) {
                break;
            }
            logQueue.poll();
            batch.append(line).append('\n');
        }
        if (!batch.isEmpty()) {
            channel.sendMessage("```text\n" + batch + "```").queue();
        }
    }

    private TextChannel getChannel() {
        if (channelId == 0L || shardManager == null) {
            return null;
        }
        return shardManager.getTextChannelById(channelId);
    }

    private void persistSettings() {
        databaseClient.write(SETTINGS_KEY, mapper.valueToTree(new ConsoleSettings(channelId, scope)));
    }

    public record ConsoleSettings(long channelId, XrossConsoleScope scope) {
    }

}
