package com.ztraqto.openxross.api.plugin;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class BatonWorkTrackerTest {
    @Test void queuedExecutorWorkAndRejectedSubmissionAreAccountedFor() throws Exception {
        var tracker = new BatonWorkTracker();
        var queue = new java.util.ArrayList<Runnable>();
        assertTrue(tracker.execute(queue::add, () -> {}));
        tracker.quiesce();
        assertFalse(tracker.awaitIdle(Duration.ZERO));
        assertFalse(tracker.execute(queue::add, () -> fail("quiesced task ran")));
        queue.remove(0).run();
        assertTrue(tracker.awaitIdle(Duration.ZERO));
        tracker.resume();
        assertThrows(RejectedExecutionException.class,
                () -> tracker.execute(task -> { throw new RejectedExecutionException(); }, () -> {}));
        assertEquals(0, tracker.activeCount());
    }

    @Test void asynchronousStageRemainsTrackedUntilTerminalCompletion() throws Exception {
        var tracker = new BatonWorkTracker();
        var operation = new CompletableFuture<String>();
        var result = tracker.track(() -> operation);
        tracker.quiesce();
        assertFalse(tracker.awaitIdle(Duration.ZERO));
        assertNull(tracker.track(() -> { fail("supplier ran during drain"); return operation; }));
        operation.completeExceptionally(new IllegalStateException("failed"));
        assertThrows(CompletionException.class, () -> result.toCompletableFuture().join());
        assertTrue(tracker.awaitIdle(Duration.ZERO));
        tracker.resume();
        assertThrows(IllegalArgumentException.class, () -> tracker.track(() -> { throw new IllegalArgumentException(); }));
        assertEquals(0, tracker.activeCount());
    }

    @Test void retainsAsyncWorkDuringDrainAndClosesIdempotently() throws Exception {
        var tracker = new BatonWorkTracker();
        var parent = tracker.tryBegin();
        tracker.quiesce();
        assertNull(tracker.tryBegin());
        var child = parent.retain();
        parent.close(); parent.close();
        assertEquals(1, tracker.activeCount());
        assertFalse(tracker.awaitIdle(Duration.ZERO));
        child.close();
        assertTrue(tracker.awaitIdle(Duration.ZERO));
        assertThrows(IllegalStateException.class, child::retain);
    }

    @Test void waiterWakesAfterAsyncCompletion() throws Exception {
        var tracker = new BatonWorkTracker();
        var ticket = tracker.tryBegin();
        tracker.quiesce();
        var executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> result = executor.submit(() -> tracker.awaitIdle(Duration.ofSeconds(2)));
            assertThrows(TimeoutException.class, () -> result.get(30, TimeUnit.MILLISECONDS));
            ticket.close();
            assertTrue(result.get(2, TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); }
    }

    @Test void admissionRacingQuiesceCannotEscapeDrain() throws Exception {
        for (int round = 0; round < 100; round++) {
            var tracker = new BatonWorkTracker();
            var start = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var thread = new Thread(() -> {
                try {
                    start.await();
                    try (var ticket = tracker.tryBegin()) { /* all admitted work closes */ }
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally { finished.countDown(); }
            });
            thread.start(); start.countDown(); tracker.quiesce();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertTrue(tracker.awaitIdle(Duration.ZERO));
            assertNull(tracker.tryBegin());
        }
    }

    @Test void retiredInstanceCannotResumeOrRetain() {
        var tracker = new BatonWorkTracker();
        var ticket = tracker.tryBegin();
        tracker.retire();
        assertNull(tracker.tryBegin());
        assertThrows(IllegalStateException.class, tracker::resume);
        assertThrows(IllegalStateException.class, ticket::retain);
        ticket.close();
        assertEquals(0, tracker.activeCount());
    }

    @Test void invalidWaitAndInterruptFailSafely() throws Exception {
        var tracker = new BatonWorkTracker();
        assertThrows(IllegalStateException.class, () -> tracker.awaitIdle(Duration.ZERO));
        var ticket = tracker.tryBegin(); tracker.quiesce();
        assertThrows(IllegalArgumentException.class, () -> tracker.awaitIdle(Duration.ofMinutes(6)));
        Thread.currentThread().interrupt();
        try { assertThrows(InterruptedException.class, () -> tracker.awaitIdle(Duration.ofSeconds(1))); }
        finally { Thread.interrupted(); ticket.close(); }
    }
}
