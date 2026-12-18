package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.plugin.BatonWorkTracker;
import com.ztraqto.openxross.api.plugin.SupervisorPluginState;
import com.ztraqto.openxross.api.plugin.SupervisorStateParticipant;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorPluginDrainTest {
    @Test void rejectsDuplicateOrStillAcceptingParticipants() {
        var tracker = new BatonWorkTracker();
        var plugin = participant(() -> { }, () -> { });
        var item = new SupervisorPluginDrain.Participant("a", tracker, plugin);
        assertThrows(IllegalArgumentException.class, () -> new SupervisorPluginDrain(List.of(item), ignored -> { }, ignored -> { }));
        tracker.quiesce();
        assertThrows(IllegalArgumentException.class, () -> new SupervisorPluginDrain(List.of(item, item), ignored -> { }, ignored -> { }));
    }
    @Test void waitsForAdmittedWorkAndResumesAfterAbort() throws Exception {
        var tracker = new BatonWorkTracker();
        var ticket = tracker.tryBegin();
        var quiesced = new CountDownLatch(1);
        var resumed = new AtomicInteger();
        var released = new AtomicInteger();
        SupervisorStateParticipant plugin = new SupervisorStateParticipant() {
            @Override public void onBatonQuiesce() { quiesced.countDown(); }
            @Override public SupervisorPluginState snapshotSupervisorState() { return new SupervisorPluginState(2, new byte[]{7}); }
            @Override public void restoreSupervisorState(SupervisorPluginState state) { }
            @Override public void resumeSupervisorAfterAbort() { resumed.incrementAndGet(); }
        };
        tracker.quiesce();
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("fixture", tracker, plugin)), ignored -> released.incrementAndGet(), ignored -> fail("not committing"));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var waiting = executor.submit(() -> { drain.drain(Duration.ofSeconds(3)); return null; });
            assertTrue(quiesced.await(1, TimeUnit.SECONDS));
            assertNull(tracker.tryBegin());
            assertFalse(waiting.isDone());
            ticket.close();
            waiting.get(2, TimeUnit.SECONDS);
            var state = SupervisorHandoff.decode(drain.snapshot(Duration.ofSeconds(1)));
            assertArrayEquals(new byte[]{7}, state.get("fixture").bytes());
            drain.resume(Duration.ofSeconds(1));
            assertTrue(tracker.isAccepting());
            assertEquals(1, resumed.get());
            assertEquals(1, released.get());
        } finally { ticket.close(); executor.shutdownNow(); }
    }

    @Test void timedOutWorkCanResumeButTimedOutCallbackCannot() throws Exception {
        var tracker = new BatonWorkTracker();
        var ticket = tracker.tryBegin();
        tracker.quiesce();
        SupervisorStateParticipant quick = participant(() -> { }, () -> { });
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("a", tracker, quick)), ignored -> { }, ignored -> { });
        assertThrows(TimeoutException.class, () -> drain.drain(Duration.ofMillis(100)));
        drain.resume(Duration.ofSeconds(1));
        assertTrue(tracker.isAccepting());
        ticket.close();

        var blockedTracker = new BatonWorkTracker();
        blockedTracker.quiesce();
        var unblock = new CountDownLatch(1);
        SupervisorStateParticipant blocked = participant(() -> {
            while (true) {
                try { unblock.await(); return; } catch (InterruptedException ignored) { }
            }
        }, () -> { });
        var unsafe = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("b", blockedTracker, blocked)), ignored -> fail("must stay frozen"), ignored -> fail("must stay frozen"));
        try {
            assertThrows(TimeoutException.class, () -> unsafe.drain(Duration.ofMillis(100)));
            assertThrows(IllegalStateException.class, () -> unsafe.resume(Duration.ofSeconds(1)));
            assertFalse(blockedTracker.isAccepting());
        } finally { unblock.countDown(); }
    }

    @Test void failedResumeClosesAdmissionsAgain() throws Exception {
        var tracker = new BatonWorkTracker();
        tracker.quiesce();
        SupervisorStateParticipant plugin = participant(() -> { }, () -> { throw new IllegalStateException("cannot resume"); });
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("a", tracker, plugin)), ignored -> fail("must stay frozen"), ignored -> fail("must stay frozen"));
        drain.drain(Duration.ofSeconds(1));
        assertThrows(IllegalStateException.class, () -> drain.resume(Duration.ofSeconds(1)));
        assertFalse(tracker.isAccepting());
        assertThrows(IllegalStateException.class, () -> drain.commitAndUnload());
    }

    @Test void failedQuiesceCanResumeOnlyAfterTheHookHasReturned() throws Exception {
        var tracker = new BatonWorkTracker();
        tracker.quiesce();
        var resumed = new AtomicInteger();
        SupervisorStateParticipant plugin = participant(() -> { throw new IllegalStateException("quiesce failed"); }, resumed::incrementAndGet);
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("a", tracker, plugin)), ignored -> { }, ignored -> fail("cannot commit"));
        assertThrows(IllegalStateException.class, () -> drain.drain(Duration.ofSeconds(1)));
        drain.resume(Duration.ofSeconds(1));
        assertEquals(1, resumed.get());
        assertTrue(tracker.isAccepting());
    }

    @Test void refusesSnapshotIfAdmissionWasReopenedAfterDraining() throws Exception {
        var tracker = new BatonWorkTracker();
        tracker.quiesce();
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("a", tracker, participant(() -> { }, () -> { }))), ignored -> { }, ignored -> fail("must not commit"));
        drain.drain(Duration.ofSeconds(1));
        tracker.resume();
        assertThrows(IllegalStateException.class, () -> drain.snapshot(Duration.ofSeconds(1)));
        assertThrows(IllegalStateException.class, drain::commitAndUnload);
        tracker.quiesce();
        drain.resume(Duration.ofSeconds(1));
    }

    @Test void timedOutSnapshotKeepsAdmissionsClosed() throws Exception {
        var tracker = new BatonWorkTracker();
        tracker.quiesce();
        var unblock = new CountDownLatch(1);
        SupervisorStateParticipant plugin = new SupervisorStateParticipant() {
            @Override public SupervisorPluginState snapshotSupervisorState() {
                while (true) {
                    try { unblock.await(); return new SupervisorPluginState(1, new byte[0]); }
                    catch (InterruptedException ignored) { }
                }
            }
            @Override public void restoreSupervisorState(SupervisorPluginState state) { }
            @Override public void resumeSupervisorAfterAbort() { }
        };
        var drain = new SupervisorPluginDrain(List.of(new SupervisorPluginDrain.Participant("a", tracker, plugin)), ignored -> fail("must stay frozen"), ignored -> fail("must stay frozen"));
        try {
            drain.drain(Duration.ofSeconds(1));
            assertThrows(TimeoutException.class, () -> drain.snapshot(Duration.ofMillis(100)));
            assertThrows(IllegalStateException.class, () -> drain.resume(Duration.ofSeconds(1)));
            assertFalse(tracker.isAccepting());
        } finally { unblock.countDown(); }
    }

    private static SupervisorStateParticipant participant(Runnable quiesce, Runnable resume) {
        return new SupervisorStateParticipant() {
            @Override public void onBatonQuiesce() { quiesce.run(); }
            @Override public SupervisorPluginState snapshotSupervisorState() { return new SupervisorPluginState(1, new byte[0]); }
            @Override public void restoreSupervisorState(SupervisorPluginState state) { }
            @Override public void resumeSupervisorAfterAbort() { resume.run(); }
        };
    }
}
