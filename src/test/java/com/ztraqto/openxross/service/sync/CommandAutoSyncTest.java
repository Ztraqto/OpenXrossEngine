package com.ztraqto.openxross.service.sync;

import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CommandAutoSyncTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-09T00:00:00Z"), ZoneOffset.UTC);

    private static List<CommandData> commands(String helloDescription) {
        return List.of(
                Commands.slash("hello", helloDescription)
                        .addOptions(new OptionData(OptionType.STRING, "name", "who").setRequired(true)),
                Commands.slash("zeta", "last"),
                Commands.slash("alpha", "first"));
    }

    // ---- fingerprint ----

    @Test
    void fingerprintIsOrderIndependentAndStable() {
        List<CommandData> forward = commands("Say hello");
        List<CommandData> reversed = new ArrayList<>(forward);
        java.util.Collections.reverse(reversed);

        assertEquals(CommandFingerprint.of(forward), CommandFingerprint.of(reversed));
        assertEquals(CommandFingerprint.of(forward), CommandFingerprint.of(commands("Say hello")));
        assertEquals(64, CommandFingerprint.of(forward).length());
    }

    @Test
    void fingerprintChangesWhenADescriptionChanges() {
        assertNotEquals(CommandFingerprint.of(commands("Say hello")), CommandFingerprint.of(commands("Say hi")));
    }

    @Test
    void fingerprintChangesWhenACommandIsAddedOrRemoved() {
        List<CommandData> base = commands("Say hello");
        List<CommandData> fewer = base.subList(0, 2);
        assertNotEquals(CommandFingerprint.of(base), CommandFingerprint.of(fewer));
    }

    // ---- planner ----

    @Test
    void plannerDecisions() {
        CommandSyncState state = new CommandSyncState("100", "global", "abc", 3, "t");
        assertEquals(CommandSyncPlanner.Decision.SYNC_NO_STATE, CommandSyncPlanner.decide(null, "100", "abc", false));
        assertEquals(CommandSyncPlanner.Decision.SKIP_UNCHANGED, CommandSyncPlanner.decide(state, "100", "abc", false));
        assertEquals(CommandSyncPlanner.Decision.SYNC_FINGERPRINT_CHANGED, CommandSyncPlanner.decide(state, "100", "def", false));
        assertEquals(CommandSyncPlanner.Decision.SYNC_APPLICATION_CHANGED, CommandSyncPlanner.decide(state, "200", "abc", false));
        assertEquals(CommandSyncPlanner.Decision.SYNC_FORCED, CommandSyncPlanner.decide(state, "100", "abc", true));
        assertTrue(CommandSyncPlanner.Decision.SYNC_FORCED.shouldSync());
        assertFalse(CommandSyncPlanner.Decision.SKIP_UNCHANGED.shouldSync());
    }

    // ---- orchestration with fakes ----

    private static final class FakeGateway implements CommandAutoSync.Gateway {
        final String applicationId;
        final List<List<CommandData>> pushes = new ArrayList<>();
        boolean fail;

        FakeGateway(String applicationId) { this.applicationId = applicationId; }

        @Override public String applicationId() { return applicationId; }

        @Override public CompletableFuture<?> overwriteGlobal(List<CommandData> commands) {
            pushes.add(commands);
            return fail ? CompletableFuture.failedFuture(new IllegalStateException("discord down"))
                    : CompletableFuture.completedFuture(null);
        }
    }

    private static CommandAutoSync sync(List<CommandData> commands, FakeGateway gateway, boolean owner,
                                        CommandSyncStateStore store, boolean enabled, ScheduledExecutorService scheduler) {
        return new CommandAutoSync(() -> commands, () -> gateway, () -> owner, store, enabled, scheduler, CLOCK);
    }

    @Test
    void missingStateSyncsOnceAndWritesStateThenSecondRunSkips(@TempDir Path directory) throws Exception {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("nested/command-sync-state.json"));
        FakeGateway gateway = new FakeGateway("100");
        CommandAutoSync autoSync = sync(commands("Say hello"), gateway, true, store, true, null);

        assertEquals(CommandAutoSync.Result.SYNCED, autoSync.runCheck(false));
        assertEquals(1, gateway.pushes.size());
        assertEquals(3, gateway.pushes.get(0).size());
        CommandSyncState state = store.read().orElseThrow();
        assertEquals("100", state.applicationId());
        assertEquals("global", state.scope());
        assertEquals(3, state.commandCount());
        assertEquals("2026-10-09T00:00:00Z", state.syncedAt());
        assertEquals(CommandFingerprint.of(commands("Say hello")), state.fingerprint());
        String json = Files.readString(store.file());
        assertTrue(json.contains("\"applicationId\"") && json.contains("\"fingerprint\"") && json.contains("\"commandCount\""));

        assertEquals(CommandAutoSync.Result.SKIPPED_UNCHANGED, autoSync.runCheck(false));
        assertEquals(1, gateway.pushes.size());
    }

    @Test
    void changedFingerprintAndOtherApplicationResync(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway gateway = new FakeGateway("100");
        sync(commands("Say hello"), gateway, true, store, true, null).runCheck(false);

        assertEquals(CommandAutoSync.Result.SYNCED,
                sync(commands("Say hi"), gateway, true, store, true, null).runCheck(false));
        assertEquals(2, gateway.pushes.size());

        FakeGateway otherApplication = new FakeGateway("200");
        assertEquals(CommandAutoSync.Result.SYNCED,
                sync(commands("Say hi"), otherApplication, true, store, true, null).runCheck(false));
        assertEquals("200", store.read().orElseThrow().applicationId());
    }

    @Test
    void forceSyncsEvenWhenUnchangedAndEvenWhenAutoSyncIsDisabled(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway gateway = new FakeGateway("100");
        CommandAutoSync autoSync = sync(commands("Say hello"), gateway, true, store, true, null);
        autoSync.runCheck(false);

        assertEquals(CommandAutoSync.Result.SYNCED, autoSync.runCheck(true));
        assertEquals(2, gateway.pushes.size());

        FakeGateway disabledGateway = new FakeGateway("100");
        CommandAutoSync disabled = sync(commands("Say hello"), disabledGateway, true, store, false, null);
        assertEquals(CommandAutoSync.Result.DISABLED, disabled.runCheck(false));
        assertEquals(0, disabledGateway.pushes.size());
        assertEquals(CommandAutoSync.Result.SYNCED, disabled.runCheck(true));
    }

    @Test
    void nodeWithoutShardZeroNeverSyncs(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway gateway = new FakeGateway("100");
        assertEquals(CommandAutoSync.Result.NOT_OWNER,
                sync(commands("Say hello"), gateway, false, store, true, null).runCheck(true));
        assertTrue(gateway.pushes.isEmpty());
        assertTrue(store.read().isEmpty());
    }

    @Test
    void failedPushLeavesStateUnchangedAndDoesNotRetry(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway good = new FakeGateway("100");
        sync(commands("Say hello"), good, true, store, true, null).runCheck(false);
        CommandSyncState before = store.read().orElseThrow();

        FakeGateway failing = new FakeGateway("100");
        failing.fail = true;
        assertEquals(CommandAutoSync.Result.FAILED,
                sync(commands("Say hi"), failing, true, store, true, null).runCheck(false));
        assertEquals(1, failing.pushes.size());
        assertEquals(before, store.read().orElseThrow());
    }

    @Test
    void failedFirstPushWritesNoStateFile(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway failing = new FakeGateway("100");
        failing.fail = true;
        assertEquals(CommandAutoSync.Result.FAILED,
                sync(commands("Say hello"), failing, true, store, true, null).runCheck(false));
        assertFalse(Files.exists(store.file()));
    }

    @Test
    void corruptStateFileIsTreatedAsMissing(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("state.json");
        Files.writeString(file, "{not json");
        CommandSyncStateStore store = new CommandSyncStateStore(file);
        assertTrue(store.read().isEmpty());
        FakeGateway gateway = new FakeGateway("100");
        assertEquals(CommandAutoSync.Result.SYNCED,
                sync(commands("Say hello"), gateway, true, store, true, null).runCheck(false));
        assertTrue(store.read().isPresent());
    }

    @Test
    void manualSyncRecordMakesTheNextCheckSkip(@TempDir Path directory) {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway gateway = new FakeGateway("100");
        CommandAutoSync autoSync = sync(commands("Say hello"), gateway, true, store, true, null);

        autoSync.recordManualSync("100", commands("Say hello"));
        assertEquals(CommandAutoSync.Result.SKIPPED_UNCHANGED, autoSync.runCheck(false));
        assertTrue(gateway.pushes.isEmpty());
    }

    @Test
    void commandSetChangesAreDebouncedIntoOneCheck(@TempDir Path directory) throws Exception {
        CommandSyncStateStore store = new CommandSyncStateStore(directory.resolve("state.json"));
        FakeGateway gateway = new FakeGateway("100");
        List<List<CommandData>> current = new ArrayList<>();
        current.add(commands("Say hello"));
        java.util.concurrent.atomic.AtomicInteger scheduled = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger cancelled = new java.util.concurrent.atomic.AtomicInteger();
        ScheduledExecutorService real = Executors.newSingleThreadScheduledExecutor();
        try {
            ScheduledExecutorService counting = new CountingScheduler(real, scheduled, cancelled);
            CommandAutoSync autoSync = new CommandAutoSync(() -> current.get(0), () -> gateway, () -> true, store, true,
                    counting, CLOCK);
            autoSync.commandSetChanged();
            autoSync.commandSetChanged();
            autoSync.commandSetChanged();
            assertEquals(3, scheduled.get());
            assertEquals(2, cancelled.get());
            autoSync.close();
            assertEquals(3, cancelled.get());
            assertTrue(gateway.pushes.isEmpty());
        } finally {
            real.shutdownNow();
        }
    }

    @Test
    void commandServiceNotifiesTheListenerOnRegisterAndUnregister() {
        com.ztraqto.openxross.service.CommandService service = new com.ztraqto.openxross.service.CommandService(null, null);
        java.util.concurrent.atomic.AtomicInteger changes = new java.util.concurrent.atomic.AtomicInteger();
        service.register(null, Commands.slash("before", "registered before the listener"));
        service.setCommandSetListener(changes::incrementAndGet);

        service.register(null, Commands.slash("after", "registered after READY"));
        assertEquals(1, changes.get());
        service.unregisterAll(null);
        assertEquals(2, changes.get());
        service.unregisterAll(null);
        assertEquals(2, changes.get());
        assertEquals(0, service.globalCommandSnapshot().size());
    }

    /** Delegates to a real scheduler but counts schedule and cancel calls (tasks never get to run in the test). */
    private static final class CountingScheduler extends java.util.concurrent.AbstractExecutorService
            implements ScheduledExecutorService {
        private final ScheduledExecutorService delegate;
        private final java.util.concurrent.atomic.AtomicInteger scheduled;
        private final java.util.concurrent.atomic.AtomicInteger cancelled;

        CountingScheduler(ScheduledExecutorService delegate, java.util.concurrent.atomic.AtomicInteger scheduled,
                          java.util.concurrent.atomic.AtomicInteger cancelled) {
            this.delegate = delegate;
            this.scheduled = scheduled;
            this.cancelled = cancelled;
        }

        @Override public java.util.concurrent.ScheduledFuture<?> schedule(Runnable command, long delay, java.util.concurrent.TimeUnit unit) {
            scheduled.incrementAndGet();
            assertEquals(CommandAutoSync.DEBOUNCE_SECONDS, unit.toSeconds(delay));
            java.util.concurrent.ScheduledFuture<?> real = delegate.schedule(command, 1, java.util.concurrent.TimeUnit.HOURS);
            return new java.util.concurrent.ScheduledFuture<Object>() {
                @Override public long getDelay(java.util.concurrent.TimeUnit u) { return real.getDelay(u); }
                @Override public int compareTo(java.util.concurrent.Delayed o) { return real.compareTo(o); }
                @Override public boolean cancel(boolean interrupt) { cancelled.incrementAndGet(); return real.cancel(interrupt); }
                @Override public boolean isCancelled() { return real.isCancelled(); }
                @Override public boolean isDone() { return real.isDone(); }
                @Override public Object get() throws InterruptedException, java.util.concurrent.ExecutionException { return real.get(); }
                @Override public Object get(long t, java.util.concurrent.TimeUnit u) throws InterruptedException,
                        java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException { return real.get(t, u); }
            };
        }
        @Override public <V> java.util.concurrent.ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> c, long d, java.util.concurrent.TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable c, long i, long p, java.util.concurrent.TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable c, long i, long d, java.util.concurrent.TimeUnit u) { throw new UnsupportedOperationException(); }
        @Override public void shutdown() { delegate.shutdown(); }
        @Override public List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
        @Override public boolean isShutdown() { return delegate.isShutdown(); }
        @Override public boolean isTerminated() { return delegate.isTerminated(); }
        @Override public boolean awaitTermination(long t, java.util.concurrent.TimeUnit u) throws InterruptedException { return delegate.awaitTermination(t, u); }
        @Override public void execute(Runnable command) { delegate.execute(command); }
    }
}
