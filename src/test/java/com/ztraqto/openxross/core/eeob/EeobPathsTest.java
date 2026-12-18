package com.ztraqto.openxross.core.eeob;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EeobPathsTest {

    @Test
    void acceptsPlainRelativeJsonPaths() {
        assertEquals("config/ads.json", EeobPaths.normalizeListEntry("config/ads.json", "xross.config.json"));
        assertEquals("plugins/example-plugin/secrets.json",
                EeobPaths.normalizeListEntry(" plugins/example-plugin/secrets.json ", "xross.config.json"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "../secrets.json", "config/../../x.json", "/etc/passwd.json", "C:/x.json", "config\\x.json",
            "config//x.json", "./x.json", ".hidden.json", "config/.git/x.json", "x.txt", "",
            "xross.config.json", "eeob/state.json", "has space.json", "日本語.json"
    })
    void rejectsUnsafeListEntries(String entry) {
        assertThrows(IllegalArgumentException.class, () -> EeobPaths.normalizeListEntry(entry, "xross.config.json"));
    }

    @Test
    void resolveInsideRejectsEscapes() {
        Path base = Path.of("base").toAbsolutePath();
        assertEquals(base.resolve("a/b.json"), EeobPaths.resolveInside(base, "a/b.json"));
        assertThrows(IllegalArgumentException.class, () -> EeobPaths.resolveInside(base, "../x.json"));
    }
}
