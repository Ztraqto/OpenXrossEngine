package com.ztraqto.openxross.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class QuiclusterConsoleTest {
    @Test
    void acceptsCurrentAndPreviouslyDeliveredApprovalComponents() {
        String id = "84446e04-b390-4022-8b60-d67821a67b6e";
        assertEquals(id, QuiclusterConsole.requestId("xross-quicluster:" + id));
        assertEquals(id, QuiclusterConsole.requestId("xross-quick-join:" + id));
        assertNull(QuiclusterConsole.requestId("unrelated:" + id));
    }
}
