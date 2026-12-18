package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EeobStoreTest {
    private static final String SECRET = "super-secret-token-value";

    @TempDir
    Path directory;

    private Path config;
    private MemorySealer sealer;
    private EeobSealers sealers;

    @BeforeEach
    void setUp() {
        config = directory.resolve("xross.config.json");
        sealer = new MemorySealer();
        sealers = EeobSealers.of(List.of(sealer), Map.of());
        EeobRuntime.resetForTests();
    }

    @AfterEach
    void tearDown() {
        EeobRuntime.resetForTests();
    }

    @Test
    void plainConfigurationWithoutFlagIsLeftAlone() throws Exception {
        write(config, "{\"discord\":{\"token\":\"" + SECRET + "\"}}");

        EeobStore.BootResult result = store().boot(true);

        assertEquals(EeobStore.Kind.PLAIN, result.kind());
        assertTrue(Files.exists(config));
        assertFalse(Files.exists(directory.resolve("eeob")));
    }

    @Test
    void firstBootEncryptsConfigAndListedFilesThenDeletesPlaintext() throws Exception {
        Files.createDirectories(directory.resolve("config"));
        write(config, configJson(SECRET, "config/ads.json"));
        write(directory.resolve("config/ads.json"), "{\"cloudflare\":{\"apiToken\":\"" + SECRET + "-2\"}}");

        EeobStore.BootResult result = store().boot(true);

        assertEquals(EeobStore.Kind.ACTIVE, result.kind());
        assertEquals(SECRET, result.root().path("discord").path("token").asText());
        assertFalse(Files.exists(config));
        assertFalse(Files.exists(directory.resolve("config/ads.json")));
        assertTrue(Files.exists(directory.resolve("eeob/state.json")));
        assertNoPlaintextOnDisk(SECRET);
        assertNotNull(result.notice());
        assertTrue(result.notice().initial());
        assertFalse(result.notice().message().contains(SECRET));
        assertEquals(List.of("123456789012345678"), List.copyOf(result.notice().recipientIds()));
    }

    @Test
    void laterBootsDecryptInMemoryWithoutNotice() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);

        EeobStore.BootResult second = store().boot(true);

        assertEquals(EeobStore.Kind.ACTIVE, second.kind());
        assertEquals(SECRET, second.root().path("discord").path("token").asText());
        assertNull(second.notice());
        assertFalse(Files.exists(config));
    }

    @Test
    void replacedConfigurationCreatesNewGenerationAndNamesChangedKeysOnly() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        write(config, configJson("rotated-" + SECRET));

        EeobStore.BootResult result = store().boot(true);

        assertEquals("rotated-" + SECRET, result.root().path("discord").path("token").asText());
        assertEquals(2, result.notice().generation());
        assertEquals(List.of("~ discord.token"), result.notice().changes().get(0).keys());
        assertFalse(result.notice().message().contains(SECRET));
        assertTrue(result.notice().message().contains("--eeob-rollback"));
        assertTrue(result.notice().logMessage().chars().allMatch(character -> character < 128),
                "log notice must stay ASCII so it survives non-UTF-8 consoles");
        assertFalse(Files.exists(config));
    }

    @Test
    void identicalReplacementIsErasedWithoutNewGeneration() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        write(config, configJson(SECRET));

        EeobStore.BootResult result = store().boot(true);

        assertNull(result.notice());
        assertFalse(Files.exists(config));
        assertEquals(1, store().status().generation());
    }

    @Test
    void eeobCannotBeTurnedOffByDroppingAPlaintextConfig() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        write(config, "{\"eeob\":false,\"discord\":{\"token\":\"" + SECRET + "\"}}");

        EeobStore.BootResult result = store().boot(true);

        assertEquals(EeobStore.Kind.ACTIVE, result.kind());
        assertFalse(Files.exists(config));
        assertTrue(result.warnings().stream().anyMatch(warning -> warning.contains("\"eeob\": false is ignored")));
    }

    @Test
    void traversalInListIsRejectedBeforeAnythingIsWritten() throws Exception {
        write(config, configJson(SECRET, "../outside.json"));

        assertThrows(IllegalArgumentException.class, () -> store().boot(true));

        assertTrue(Files.exists(config));
        assertFalse(Files.exists(directory.resolve("eeob")));
        assertEquals(0, sealer.keys.size());
    }

    @Test
    void invalidListedJsonIsRejectedBeforeKeyCreation() throws Exception {
        write(config, configJson(SECRET, "broken.json"));
        write(directory.resolve("broken.json"), "{not json");

        assertThrows(EeobException.class, () -> store().boot(true));

        assertTrue(Files.exists(config));
        assertTrue(Files.exists(directory.resolve("broken.json")));
        assertEquals(0, sealer.keys.size());
    }

    @Test
    void tamperedBlobFailsClosedWithoutPlaintext() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        Path blob = blobs().findFirst().orElseThrow();
        byte[] bytes = Files.readAllBytes(blob);
        bytes[bytes.length - 1] ^= 1;
        Files.write(blob, bytes);

        EeobException failure = assertThrows(EeobException.class, () -> store().boot(true));
        assertTrue(failure.getMessage().contains("re-provision"));
    }

    @Test
    void unusableStoreIsQuarantinedWhenPlaintextIsProvided() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        sealer.keys.clear(); // e.g. OS reinstall: the sealed key is gone
        write(config, configJson("new-" + SECRET));

        EeobStore.BootResult result = store().boot(true);

        assertEquals("new-" + SECRET, result.root().path("discord").path("token").asText());
        assertTrue(result.notice().initial());
        try (Stream<Path> entries = Files.list(directory)) {
            assertTrue(entries.anyMatch(path -> path.getFileName().toString().startsWith("eeob.quarantine-")));
        }
    }

    @Test
    void rollbackSwapsGenerationsAndCanRollForward() throws Exception {
        write(config, configJson("v1"));
        store().boot(true);
        write(config, configJson("v2"));
        store().boot(true);

        assertEquals(1, store().rollback());
        assertEquals("v1", store().boot(true).root().path("discord").path("token").asText());
        assertEquals(2, store().rollback());
        assertEquals("v2", store().boot(true).root().path("discord").path("token").asText());
    }

    @Test
    void removedListEntryIsDroppedFromStore() throws Exception {
        write(config, configJson(SECRET, "a.json"));
        write(directory.resolve("a.json"), "{\"k\":1}");
        store().boot(true);
        write(config, configJson(SECRET));

        EeobStore.BootResult result = store().boot(true);

        assertTrue(result.notice().changes().stream().anyMatch(change -> change.name().equals("a.json")
                && change.kind().equals("removed")));
        assertFalse(store().status().files().contains("a.json"));
    }

    @Test
    void disableRestoresPlaintextAndRemovesStore() throws Exception {
        write(config, configJson(SECRET, "a.json"));
        write(directory.resolve("a.json"), "{\"k\":1}");
        store().boot(true);

        List<Path> restored = store().disable();

        assertEquals(2, restored.size());
        assertTrue(Files.readString(config).contains(SECRET));
        assertEquals("{\"k\":1}", Files.readString(directory.resolve("a.json")));
        assertFalse(Files.exists(directory.resolve("eeob/state.json")));
        assertEquals(0, sealer.keys.size());
    }

    @Test
    void disableRefusesToOverwritePlaintext() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        write(config, "{}");

        assertThrows(EeobException.class, () -> store().disable());
        assertTrue(Files.exists(directory.resolve("eeob/state.json")));
    }

    @Test
    void dryRunNeverWrites() throws Exception {
        write(config, configJson(SECRET));

        EeobStore.BootResult result = store().boot(false);

        assertEquals(EeobStore.Kind.PLAIN, result.kind());
        assertTrue(Files.exists(config));
        assertFalse(Files.exists(directory.resolve("eeob")));
    }

    @Test
    void pluginApiReadsManagedAndPlainFilesAndBlocksEngineConfig() throws Exception {
        write(config, configJson(SECRET, "config/ads.json"));
        Files.createDirectories(directory.resolve("config"));
        write(directory.resolve("config/ads.json"), "{\"apiToken\":\"" + SECRET + "\"}");
        write(directory.resolve("config/public.json"), "{\"feature\":true}");
        EeobRuntime.bootConfiguration(config, sealers, Clock.systemUTC());

        var files = EeobRuntime.files();

        assertTrue(files.isEncryptionActive());
        assertTrue(files.isManaged("config/ads.json"));
        assertEquals(SECRET, files.readJson("config/ads.json").orElseThrow().path("apiToken").asText());
        assertTrue(files.readJson("config/public.json").orElseThrow().path("feature").asBoolean());
        assertEquals(Optional.empty(), files.readJson("config/missing.json"));
        assertThrows(IllegalArgumentException.class, () -> files.readJson("xross.config.json"));
        assertThrows(IllegalArgumentException.class, () -> files.readJson("../x.json"));
        assertThrows(IllegalArgumentException.class, () -> files.readJson("eeob/state.json"));
    }

    @Test
    void statePayloadIsAuthenticated() throws Exception {
        write(config, configJson(SECRET));
        store().boot(true);
        Path state = directory.resolve("eeob/state.json");
        JsonNode envelope = new com.fasterxml.jackson.databind.ObjectMapper().readTree(state.toFile());
        String body = new String(java.util.Base64.getDecoder().decode(envelope.get("body").asText()), StandardCharsets.UTF_8);
        String forged = body.replace("\"generation\":1", "\"generation\":9");
        ((com.fasterxml.jackson.databind.node.ObjectNode) envelope).put("body",
                java.util.Base64.getEncoder().encodeToString(forged.getBytes(StandardCharsets.UTF_8)));
        Files.writeString(state, envelope.toString());

        assertThrows(EeobException.class, () -> store().boot(true));
    }

    // ---------------------------------------------------------------- helpers

    private EeobStore store() {
        return new EeobStore(config, sealers, Clock.systemUTC());
    }

    private static String configJson(String token, String... list) {
        StringBuilder entries = new StringBuilder();
        for (String entry : list) {
            if (!entries.isEmpty()) entries.append(',');
            entries.append('"').append(entry).append('"');
        }
        return "{\"eeob\":true,\"eeob_list\":[" + entries + "],"
                + "\"discord\":{\"token\":\"" + token + "\",\"administratorIds\":[\"123456789012345678\"]}}";
    }

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private Stream<Path> blobs() throws IOException {
        return Files.list(directory.resolve("eeob/files")).filter(path -> path.toString().endsWith(".eeob")).sorted();
    }

    private void assertNoPlaintextOnDisk(String secret) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                assertFalse(content.contains(secret), "plaintext secret found in " + directory.relativize(file));
            }
        }
    }

    /** Keeps sealed keys in memory; clearing the map simulates a lost machine key. */
    static final class MemorySealer implements EeobKeySealer {
        final Map<String, byte[]> keys = new HashMap<>();

        @Override
        public String id() {
            return "test-memory";
        }

        @Override
        public String protection() {
            return "test memory";
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public void seal(byte[] masterKey, Context context) {
            keys.put(context.storeIdHex(), masterKey.clone());
        }

        @Override
        public byte[] unseal(Context context) throws IOException {
            byte[] key = keys.get(context.storeIdHex());
            if (key == null) throw new EeobException("test key missing");
            return key.clone();
        }

        @Override
        public void destroy(Context context) {
            keys.remove(context.storeIdHex());
        }
    }
}
