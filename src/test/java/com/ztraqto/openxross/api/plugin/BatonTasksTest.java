package com.ztraqto.openxross.api.plugin;

import net.dv8tion.jda.api.requests.RestAction;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

class BatonTasksTest {
    static final class Pending {
        Consumer<Object> success;
        Consumer<Throwable> failure;
        @SuppressWarnings("unchecked") RestAction<Object> action() {
            return (RestAction<Object>) Proxy.newProxyInstance(RestAction.class.getClassLoader(),
                    new Class<?>[]{RestAction.class}, (proxy, method, args) -> {
                        if (!method.getName().equals("queue")) throw new UnsupportedOperationException(method.getName());
                        success = (Consumer<Object>) args[0]; failure = (Consumer<Throwable>) args[1]; return null;
                    });
        }
    }

    @Test void nestedCallbackCanContinueAcceptedOperationAfterQuiesce() throws Exception {
        var tracker = new BatonWorkTracker(); var first = new Pending(); var next = new Pending();
        try (var scope = BatonTasks.enter(tracker)) {
            assertNotNull(scope);
            BatonTasks.queue(first.action(), value -> BatonTasks.queue(next.action()), failure -> fail(failure));
        }
        assertEquals(1, tracker.activeCount()); tracker.quiesce();
        assertNull(BatonTasks.enter(tracker));
        first.success.accept(new Object());
        assertEquals(1, tracker.activeCount());
        assertFalse(tracker.awaitIdle(Duration.ZERO));
        next.success.accept(new Object());
        assertTrue(tracker.awaitIdle(Duration.ZERO));
    }

    @Test void executorAndCallbackFailuresReleaseTicketsAndRestoreContext() throws Exception {
        var tracker = new BatonWorkTracker(); var pending = new Pending();
        var queued = new AtomicReference<Runnable>();
        try (var scope = BatonTasks.enter(tracker)) {
            BatonTasks.execute(queued::set, () -> BatonTasks.queue(pending.action(),
                    value -> { throw new IllegalArgumentException("callback"); }, failure -> {}));
        }
        tracker.quiesce(); queued.get().run();
        assertThrows(IllegalArgumentException.class, () -> pending.success.accept(new Object()));
        assertTrue(tracker.awaitIdle(Duration.ZERO));
        assertNull(BatonTasks.enter(tracker));
    }

    @Test void nestedDifferentPluginDoesNotAdmitNewWorkWhileQuiesced() {
        var first = new BatonWorkTracker(); var other = new BatonWorkTracker(); other.quiesce();
        try (var scope = BatonTasks.enter(first)) {
            assertNotNull(scope); assertNull(BatonTasks.enter(other));
            assertEquals(1, first.activeCount());
        }
        assertEquals(0, first.activeCount());
    }
}
