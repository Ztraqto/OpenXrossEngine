package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.shard.XrossShardWorkTracker;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorCoreInteractionGateTest {
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
    @Test void waitsForExistingCoreDispatchAndRejectsNewOwnedInteractionsOnly() throws Exception {
        var work = new XrossShardWorkTracker();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var replies = new AtomicInteger();
        var gate = new SupervisorCoreInteractionGate(work, List.of(event -> {
            if (calls.incrementAndGet() == 1) { entered.countDown(); try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        }));
        JDA jda = proxy(JDA.class, (self, method, args) -> method.getName().equals("getShardInfo") ? new JDA.ShardInfo(0, 1) : null);
        ReplyCallbackAction reply = proxy(ReplyCallbackAction.class, (self, method, args) -> switch (method.getName()) {
            case "setEphemeral" -> self;
            case "queue" -> { replies.incrementAndGet(); yield null; }
            default -> null;
        });
        SlashCommandInteraction slash = proxy(SlashCommandInteraction.class, (self, method, args) -> method.getName().equals("reply") ? reply : null);
        var event = new SlashCommandInteractionEvent(jda, 0, slash);
        var executor = Executors.newSingleThreadExecutor();
        var running = executor.submit(() -> gate.onEvent(event));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try (var reservation = work.reserveForSupervisor(List.of(0))) {
                assertNotNull(reservation);
                assertFalse(work.quiescent(0));
                gate.onEvent(event);
                assertEquals(1, replies.get());
                assertEquals(1, calls.get());
                ButtonInteraction unrelated = proxy(ButtonInteraction.class, (self, method, args) -> switch (method.getName()) {
                    case "getComponentId" -> "xross-quicluster:request";
                    case "reply" -> reply;
                    default -> null;
                });
                gate.onEvent(new ButtonInteractionEvent(jda, 0, unrelated));
                assertEquals(1, replies.get());
                assertEquals(2, calls.get());
                release.countDown();
                running.get(2, TimeUnit.SECONDS);
                assertTrue(work.quiescent(0));
            }
            gate.onEvent(event);
            assertEquals(3, calls.get());
        } finally { release.countDown(); executor.shutdownNow(); }
    }
}
