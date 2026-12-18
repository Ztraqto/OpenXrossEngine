package com.ztraqto.openxross.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class QuiclusterLauncherTest {
    @TempDir
    Path directory;

    @Test
    void usesNewReceiptAndReusesExistingLegacyReceipt() throws Exception {
        Path configuration = directory.resolve("xross.config.json");
        Path current = directory.resolve("xross.config.json.quicluster.json");
        Path legacy = directory.resolve("xross.config.json.quick-join.json");
        assertEquals(current, QuiclusterLauncher.receiptPath(configuration));
        Files.writeString(legacy, "{}");
        assertEquals(legacy, QuiclusterLauncher.receiptPath(configuration));
        Files.writeString(current, "{}");
        assertEquals(current, QuiclusterLauncher.receiptPath(configuration));
    }

    @Test
    void acceptsCurrentAndLegacyCliAndRemovesBothAliases() {
        for (var options : List.of(List.of("--quicluster"), List.of("--quick-join"), List.of("--quicluster", "--quick-join"))) {
            var arguments = new ArrayList<>(options);
            arguments.add("--mode=bot");
            assertTrue(OpenXrossLauncher.removeQuiclusterOption(arguments));
            assertEquals(List.of("--mode=bot"), arguments);
        }
        assertFalse(OpenXrossLauncher.removeQuiclusterOption(new ArrayList<>(List.of("--mode=bot"))));
    }
}
