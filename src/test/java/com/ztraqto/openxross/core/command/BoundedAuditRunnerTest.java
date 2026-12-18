package com.ztraqto.openxross.core.command;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BoundedAuditRunnerTest {

    private final List<BoundedAuditRunner> runners = new ArrayList<>();

    private BoundedAuditRunner runner(int max, Duration timeout) {
        BoundedAuditRunner runner = BoundedAuditRunner.create("test-audit", max, timeout);
        runners.add(runner);
        return runner;
    }

    @AfterEach
    void shutdown() {
        runners.forEach(BoundedAuditRunner::shutdownNow);
    }

    private static void awaitPermits(BoundedAuditRunner runner, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (runner.availablePermits() != expected && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(expected, runner.availablePermits());
    }

    @Test
    void capIsEnforcedAndPermitsReturnAfterCompletion() throws Exception {
        BoundedAuditRunner runner = runner(2, Duration.ofSeconds(10));
        CountDownLatch gate = new CountDownLatch(1);
        BoundedAuditRunner.Permit first = runner.tryAcquire();
        BoundedAuditRunner.Permit second = runner.tryAcquire();
        assertNotNull(first);
        assertNotNull(second);
        assertNull(runner.tryAcquire(), "third request must be rejected while two run");

        Runnable blocked = () -> { try { gate.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        assertTrue(runner.execute(first, blocked, () -> { }));
        assertTrue(runner.execute(second, blocked, () -> { }));
        assertEquals(0, runner.availablePermits());

        gate.countDown();
        awaitPermits(runner, 2);
    }

    @Test
    void failingAuditReleasesPermitExactlyOnce() throws Exception {
        BoundedAuditRunner runner = runner(1, Duration.ofSeconds(10));
        BoundedAuditRunner.Permit permit = runner.tryAcquire();
        assertTrue(runner.execute(permit, () -> { throw new IllegalStateException("audit failed"); }, () -> { }));
        awaitPermits(runner, 1);
        permit.release();            // idempotent: a stray second release must not inflate the cap
        assertEquals(1, runner.availablePermits());
        assertTrue(permit.isReleased());
    }

    @Test
    void callerMayReturnAnUnusedPermit() {
        BoundedAuditRunner runner = runner(1, Duration.ofSeconds(10));
        BoundedAuditRunner.Permit permit = runner.tryAcquire();
        assertEquals(0, runner.availablePermits());
        permit.release();            // e.g. Discord deferReply failed
        permit.release();
        assertEquals(1, runner.availablePermits());
    }

    @Test
    void timeoutInterruptsAuditNotifiesOnceAndFreesSlot() throws Exception {
        BoundedAuditRunner runner = runner(1, Duration.ofMillis(100));
        AtomicInteger timeouts = new AtomicInteger();
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch exited = new CountDownLatch(1);
        BoundedAuditRunner.Permit permit = runner.tryAcquire();
        runner.execute(permit, () -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException expected) {
                interrupted.set(true);
            } finally {
                exited.countDown();
            }
        }, timeouts::incrementAndGet);

        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertTrue(interrupted.get());
        awaitPermits(runner, 1);
        Thread.sleep(150);
        assertEquals(1, timeouts.get());
    }

    @Test
    void completedAuditDoesNotTimeOut() throws Exception {
        BoundedAuditRunner runner = runner(1, Duration.ofMillis(100));
        AtomicInteger timeouts = new AtomicInteger();
        runner.execute(runner.tryAcquire(), () -> { }, timeouts::incrementAndGet);
        awaitPermits(runner, 1);
        Thread.sleep(250);
        assertEquals(0, timeouts.get());
    }

    @Test
    void rejectedExecutionReleasesPermit() {
        BoundedAuditRunner runner = runner(1, Duration.ofSeconds(1));
        runner.shutdownNow();
        BoundedAuditRunner.Permit permit = runner.tryAcquire();
        assertFalse(runner.execute(permit, () -> { }, () -> { }));
        assertTrue(permit.isReleased());
        assertEquals(1, runner.availablePermits());
    }

    @Test
    void runsOffTheCommonPool() throws Exception {
        BoundedAuditRunner runner = runner(1, Duration.ofSeconds(5));
        CountDownLatch done = new CountDownLatch(1);
        StringBuilder threadName = new StringBuilder();
        runner.execute(runner.tryAcquire(), () -> {
            threadName.append(Thread.currentThread().getName());
            done.countDown();
        }, () -> { });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(threadName.toString().startsWith("test-audit-worker-"), threadName.toString());
    }
}
