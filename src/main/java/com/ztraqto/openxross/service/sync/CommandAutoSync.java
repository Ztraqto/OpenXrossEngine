package com.ztraqto.openxross.service.sync;

import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Fingerprint-based automatic global slash-command sync (1.9.4).
 *
 * <p>Discord access is behind {@link Gateway}, so the logic is testable with fakes.
 * Checks triggered by this class run serially on the supplied single-thread scheduler. A failed
 * push is logged and never retried here; the stored state stays untouched so the next trigger
 * (restart, command-set change, {@code --sync-commands}) tries again.
 */
public final class CommandAutoSync {
    private static final Logger logger = LoggerFactory.getLogger(CommandAutoSync.class);

    /** JVM system property set by the {@code --sync-commands} launcher flag. */
    public static final String FORCE_PROPERTY = "xross.commands.forceSync";
    /** Environment/config switch; anything other than a case-insensitive "false" leaves auto-sync on. */
    public static final String AUTOSYNC_ENV = "XROSS_COMMAND_AUTOSYNC";
    public static final String STATE_FILE_ENV = "XROSS_COMMAND_SYNC_STATE_FILE";

    /** Debounce window for command-set changes after READY (plugin enable/disable/reload). */
    public static final long DEBOUNCE_SECONDS = 10;
    /** One bulk-overwrite request must finish within this time. */
    static final long PUSH_TIMEOUT_SECONDS = 60;

    /** Discord side of a sync. */
    public interface Gateway {
        String applicationId();

        /** Bulk-overwrites the global command set. */
        CompletableFuture<?> overwriteGlobal(List<CommandData> commands);
    }

    public enum Result { DISABLED, NOT_OWNER, NO_GATEWAY, SKIPPED_UNCHANGED, SYNCED, FAILED }

    private final Supplier<List<CommandData>> commands;
    private final Supplier<Gateway> gateway;
    private final BooleanSupplier ownsShardZero;
    private final CommandSyncStateStore store;
    private final boolean enabled;
    private final ScheduledExecutorService scheduler;
    private final Clock clock;
    private final Object runLock = new Object();
    private ScheduledFuture<?> pending;
    private volatile boolean closed;

    public CommandAutoSync(Supplier<List<CommandData>> commands, Supplier<Gateway> gateway,
                           BooleanSupplier ownsShardZero, CommandSyncStateStore store, boolean enabled,
                           ScheduledExecutorService scheduler, Clock clock) {
        this.commands = commands;
        this.gateway = gateway;
        this.ownsShardZero = ownsShardZero;
        this.store = store;
        this.enabled = enabled;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    /** Runs one check synchronously. {@code force} skips the fingerprint comparison (and overrides disabled). */
    public Result runCheck(boolean force) {
        synchronized (runLock) {
            return runCheckLocked(force);
        }
    }

    private Result runCheckLocked(boolean force) {
        if (!enabled && !force) {
            logger.info("Command auto-sync is disabled (XROSS_COMMAND_AUTOSYNC=false).");
            return Result.DISABLED;
        }
        if (!ownsShardZero.getAsBoolean()) {
            logger.info("Command auto-sync skipped: this node does not own shard 0.");
            return Result.NOT_OWNER;
        }
        Gateway discord = gateway.get();
        if (discord == null) {
            logger.warn("Command auto-sync skipped: no Discord connection is available.");
            return Result.NO_GATEWAY;
        }
        List<CommandData> snapshot = List.copyOf(commands.get());
        String applicationId = discord.applicationId();
        String fingerprint = CommandFingerprint.of(snapshot);
        CommandSyncPlanner.Decision decision = CommandSyncPlanner.decide(
                store.read().orElse(null), applicationId, fingerprint, force);
        if (!decision.shouldSync()) {
            logger.info("Command auto-sync: {} commands unchanged (fingerprint {}); skipping.",
                    snapshot.size(), shortPrint(fingerprint));
            return Result.SKIPPED_UNCHANGED;
        }
        logger.info("Command auto-sync: syncing {} global commands ({}).", snapshot.size(), decision.reason());
        try {
            discord.overwriteGlobal(snapshot).get(PUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.error("Command auto-sync was interrupted; state unchanged.");
            return Result.FAILED;
        } catch (Exception failure) {
            logger.error("Command auto-sync failed; state unchanged. Use /xross sync-global or --sync-commands to retry.", failure);
            return Result.FAILED;
        }
        writeState(applicationId, fingerprint, snapshot.size());
        logger.info("Command auto-sync complete: {} global commands (fingerprint {}). Discord may take up to an hour to show them everywhere.",
                snapshot.size(), shortPrint(fingerprint));
        return Result.SYNCED;
    }

    /** Schedules the startup check without blocking the caller. */
    public void scheduleStartupCheck(boolean force) {
        if (closed) return;
        scheduler.execute(() -> runSafely(force));
    }

    /** Called when the registered command set may have changed after READY; debounced. */
    public synchronized void commandSetChanged() {
        if (closed || !enabled) return;
        if (pending != null) pending.cancel(false);
        pending = scheduler.schedule(() -> runSafely(false), DEBOUNCE_SECONDS, TimeUnit.SECONDS);
    }

    /** Records a successful manual {@code /xross sync-global} so the next start does not redo it. */
    public void recordManualSync(String applicationId, List<CommandData> synced) {
        try {
            writeState(applicationId, CommandFingerprint.of(synced), synced.size());
        } catch (RuntimeException failure) {
            logger.warn("Could not record the manual command sync state.", failure);
        }
    }

    public synchronized void close() {
        closed = true;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private void runSafely(boolean force) {
        if (closed) return;
        try {
            runCheck(force);
        } catch (RuntimeException failure) {
            logger.error("Command auto-sync check failed unexpectedly.", failure);
        }
    }

    private void writeState(String applicationId, String fingerprint, int count) {
        try {
            store.write(new CommandSyncState(applicationId, CommandSyncState.GLOBAL, fingerprint, count,
                    Instant.now(clock).toString()));
        } catch (java.io.IOException failure) {
            logger.warn("Commands were synced but the state file {} could not be written; the next start will sync again.",
                    store.file(), failure);
        }
    }

    private static String shortPrint(String fingerprint) {
        return fingerprint.length() > 12 ? fingerprint.substring(0, 12) : fingerprint;
    }
}
