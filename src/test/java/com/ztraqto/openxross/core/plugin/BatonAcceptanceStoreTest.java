package com.ztraqto.openxross.core.plugin;

import com.ztraqto.openxross.core.security.SecureJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class BatonAcceptanceStoreTest {
    @TempDir Path root;
    final String baseline = "a".repeat(64);
    final String first = "b".repeat(64);
    final String second = "c".repeat(64);
    Path journal() { return root.resolve(".baton/accepted-plugins.json"); }

    @Test void commitsLatestHashAndBindsStateToBaseline() throws Exception {
        var store = new BatonAcceptanceStore(root);
        store.accept("plugin.jar", "fixture", first, baseline);
        store.accept("plugin.jar", "fixture", second, baseline);
        var state = SecureJson.newMapper().readTree(journal().toFile());
        assertEquals(second, state.path("plugins").path("plugin.jar").path("sha256").asText());
        assertEquals(baseline, state.path("baselineSha256").asText());
        store.accept("other.jar", "other", first, "d".repeat(64));
        state = SecureJson.newMapper().readTree(journal().toFile());
        assertFalse(state.path("plugins").has("plugin.jar"));
        assertTrue(state.path("plugins").has("other.jar"));
    }

    @Test void invalidOrTruncatedStateIsNotSilentlyReplaced() throws Exception {
        var store = new BatonAcceptanceStore(root);
        store.accept("plugin.jar", "fixture", first, baseline);
        String broken = "{\"schema\":1,\"schema\":1,\"plugins\":{}}";
        Files.writeString(journal(), broken);
        assertThrows(IOException.class, () -> store.accept("plugin.jar", "fixture", second, baseline));
        assertEquals(broken, Files.readString(journal()));
    }

    @Test void refusesLinkAndInvalidFilenameWithoutTouchingTarget() throws Exception {
        var store = new BatonAcceptanceStore(root);
        assertThrows(IllegalArgumentException.class, () -> store.accept("../plugin.jar", "fixture", first, baseline));
        Files.createDirectories(journal().getParent());
        Path target = root.resolve("outside.json"); Files.writeString(target, "unchanged");
        Files.createSymbolicLink(journal(), target);
        assertThrows(IOException.class, () -> store.accept("plugin.jar", "fixture", first, baseline));
        assertEquals("unchanged", Files.readString(target));
    }

    @Test void invalidWholeLedgerNeverGetsRepairedEvenForAnotherBaseline() throws Exception {
        var mapper = SecureJson.newMapper();
        var store = new BatonAcceptanceStore(root);
        store.accept("plugin.jar", "fixture", first, baseline);
        String valid = Files.readString(journal());
        java.util.List<String> invalid = new java.util.ArrayList<>();
        for (String schema : new String[]{"\"1\"", "1.0", "true", "null"}) {
            invalid.add(valid.replace("\"schema\":1", "\"schema\":" + schema));
        }
        var state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.put("unknown", "value"); invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.put("baselineSha256", "bad"); invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.withObject("plugins").putObject("../unused.jar").put("id", "invalid").put("sha256", first);
        invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.withObject("plugins").putObject("unused.jar").put("id", "other").put("sha256", "bad");
        invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.withObject("plugins").putObject("PLUGIN.jar").put("id", "other").put("sha256", first);
        invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.withObject("plugins").putObject("other.jar").put("id", "fixture").put("sha256", first);
        invalid.add(mapper.writeValueAsString(state));
        state = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(valid);
        state.withObject("plugins").withObject("plugin.jar").put("unknown", 1);
        invalid.add(mapper.writeValueAsString(state));
        invalid.add(valid + " {}");
        for (String broken : invalid) {
            Files.writeString(journal(), broken);
            assertThrows(IOException.class, () -> store.accept("plugin.jar", "fixture", second, "d".repeat(64)), broken);
            assertEquals(broken, Files.readString(journal()));
        }
    }

    @Test void refusesTooManyRecordsAndOutputIdentityCollisions() throws Exception {
        var store = new BatonAcceptanceStore(root);
        store.accept("plugin.jar", "fixture", first, baseline);
        String before = Files.readString(journal());
        assertThrows(IOException.class, () -> store.accept("PLUGIN.jar", "other", second, baseline));
        assertThrows(IOException.class, () -> store.accept("other.jar", "fixture", second, baseline));
        assertEquals(before, Files.readString(journal()));
        var state = (com.fasterxml.jackson.databind.node.ObjectNode) SecureJson.newMapper().readTree(before);
        var plugins = state.withObject("plugins");
        for (int index = 0; index < 1024; index++) {
            plugins.putObject("p" + index + ".jar").put("id", "p" + index).put("sha256", first);
        }
        String tooMany = state.toString(); Files.writeString(journal(), tooMany);
        assertThrows(IOException.class, () -> store.accept("plugin.jar", "fixture", second, baseline));
        assertEquals(tooMany, Files.readString(journal()));
    }

    @Test void refusesRuntimeAncestorAndStateDirectoryLinks() throws Exception {
        Path realRuntime = Files.createDirectories(root.resolve("real/runtime"));
        Path alias = root.resolve("alias");
        Files.createSymbolicLink(alias, realRuntime.getParent());
        assertThrows(IOException.class, () -> new BatonAcceptanceStore(alias.resolve("runtime"))
                .accept("plugin.jar", "fixture", first, baseline));
        assertFalse(Files.exists(realRuntime.resolve(".baton")));
        Path actualState = Files.createDirectories(root.resolve("state-target"));
        Files.createSymbolicLink(realRuntime.resolve(".baton"), actualState);
        assertThrows(IOException.class, () -> new BatonAcceptanceStore(realRuntime)
                .accept("plugin.jar", "fixture", first, baseline));
        assertFalse(Files.exists(actualState.resolve("accepted-plugins.json")));
    }

    @Test void refusesWindowsJunctionAncestor() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path target = Files.createDirectories(root.resolve("target/runtime"));
        Path junction = root.resolve("junction");
        Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.getParent().toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        try {
            assertThrows(IOException.class, () -> BatonPaths.requireNoLinks(junction.resolve("runtime/missing.jar")));
            assertThrows(IOException.class, () -> new BatonAcceptanceStore(junction.resolve("runtime"))
                    .accept("plugin.jar", "fixture", first, baseline));
            assertFalse(Files.exists(target.resolve(".baton")));
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    @Test void allowsMissingLeafAndRejectsNonDirectoryParent() throws Exception {
        assertDoesNotThrow(() -> BatonPaths.requireNoLinks(root.resolve("new/leaf")));
        Path file = root.resolve("file"); Files.writeString(file, "data");
        assertThrows(IOException.class, () -> BatonPaths.requireNoLinks(file.resolve("leaf")));
    }
}
