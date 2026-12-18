package com.ztraqto.openxross.api.plugin;

import com.ztraqto.openxross.core.security.SecureJson;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PluginMeta160Test {
    @Test
    void readsRuntimeOverwriteAndIgnoresLegacyPermissions() throws Exception {
        PluginMeta meta = SecureJson.newMapper().readValue("""
                {
                  "id":"demo", "name":"Demo", "version":"1.0.0",
                  "main":"example.DemoPlugin", "runtimeOverwrite":true,
                  "permissions":["JDA_FULL_ACCESS"]
                }
                """, PluginMeta.class);
        assertTrue(meta.isRuntimeOverwrite());
        assertEquals("demo", meta.getId());
    }

    @Test
    void runtimeOverwriteDefaultsToFalse() throws Exception {
        PluginMeta meta = SecureJson.newMapper().readValue("""
                {"id":"demo","name":"Demo","version":"1","main":"example.DemoPlugin"}
                """, PluginMeta.class);
        assertFalse(meta.isRuntimeOverwrite());
    }
}
