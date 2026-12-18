package com.ztraqto.openxross.core.command;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HelpHomeListenerTest {
    @Test
    void twoPageNavigationUsesFourDistinctComponentIds() {
        List<String> ids = HelpHomeListener.paginationComponentIds(0, 2);

        assertEquals(4, new HashSet<>(ids).size());
        assertTrue(ids.get(1).contains("previous:"));
        assertTrue(ids.get(2).contains("next:"));
    }

    @Test
    void targetsAreClampedButSemanticIdsRemainDistinct() {
        List<String> ids = HelpHomeListener.paginationComponentIds(99, 2);

        assertEquals(4, new HashSet<>(ids).size());
        assertTrue(ids.get(0).endsWith("first:0"));
        assertTrue(ids.get(3).endsWith("last:1"));
    }

    @Test
    void refreshMarkerIsRemovedWhenSubmitThrows() {
        HelpHomeListener listener = new HelpHomeListener(null);
        assertDoesNotThrow(() -> listener.refreshMentions(7L, () -> {
            throw new RejectedExecutionException("requester shut down");
        }));
        assertFalse(listener.isMentionRefreshPending(7L));

        // The guild can refresh again afterwards.
        listener.refreshMentions(7L, () -> CompletableFuture.completedFuture(Map.of("help", "</help:1>")));
        assertFalse(listener.isMentionRefreshPending(7L));
        assertEquals("</help:1>", listener.cachedMentions(7L).get("help"));
    }

    @Test
    void refreshMarkerIsRemovedWhenLoaderReturnsNull() {
        HelpHomeListener listener = new HelpHomeListener(null);
        assertDoesNotThrow(() -> listener.refreshMentions(8L, () -> null));
        assertFalse(listener.isMentionRefreshPending(8L));
    }

    @Test
    void onlyOneRefreshPerGuildAndMarkerClearedOnFailure() {
        HelpHomeListener listener = new HelpHomeListener(null);
        CompletableFuture<Map<String, String>> pending = new CompletableFuture<>();
        AtomicInteger loads = new AtomicInteger();
        listener.refreshMentions(9L, () -> { loads.incrementAndGet(); return pending; });
        listener.refreshMentions(9L, () -> { loads.incrementAndGet(); return pending; });
        assertEquals(1, loads.get());
        assertTrue(listener.isMentionRefreshPending(9L));

        pending.completeExceptionally(new IllegalStateException("REST failed"));
        assertFalse(listener.isMentionRefreshPending(9L));
        assertTrue(listener.cachedMentions(9L).isEmpty());
    }
}
