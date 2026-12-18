package com.ztraqto.openxross.service;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.concurrent.*;

/** Reconciles shared Editor settings on every node, independently of leadership. */
public final class SharedSettingsSyncService implements IService {
    public static final int POLL_SECONDS = 30;
    private static final Logger logger = LoggerFactory.getLogger(SharedSettingsSyncService.class);
    private final BotStatusService status;
    private final GuildSettingsService guild;
    private final UserSettingsService user;
    private ScheduledExecutorService scheduler;

    public SharedSettingsSyncService(BotStatusService status, GuildSettingsService guild, UserSettingsService user) {
        this.status = status;
        this.guild = guild;
        this.user = user;
    }

    @Override public synchronized void init(XrossEngine engine) {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "xross-shared-settings");
            thread.setDaemon(true);
            return thread;
        });
        // Plugin setting definitions/listeners are installed after service initialization.
        scheduler.scheduleWithFixedDelay(this::syncOnce, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    /** One bounded pass; an unavailable collection never prevents the others from syncing. */
    public void syncOnce() {
        attempt("Bot status", status::refreshSharedTemplate);
        attempt("Guild settings", guild::refreshSharedSettings);
        attempt("User settings", user::refreshSharedSettings);
    }

    private void attempt(String scope, Runnable operation) {
        try { operation.run(); }
        catch (RuntimeException unavailable) {
            // Provider exceptions may contain URLs or stored values; don't log their contents.
            logger.warn("{} synchronization unavailable; retaining state and retrying next pass.", scope);
        }
    }

    @Override public synchronized void shutdown() {
        if (scheduler != null) scheduler.shutdownNow();
        scheduler = null;
    }

    @Override public String getName() { return "SharedSettingsSyncService"; }
}
