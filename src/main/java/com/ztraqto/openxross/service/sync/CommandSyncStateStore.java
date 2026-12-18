package com.ztraqto.openxross.service.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/** Reads and atomically writes the small command-sync state file. */
public class CommandSyncStateStore {
    public static final String FILE_NAME = "command-sync-state.json";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;

    public CommandSyncStateStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** A missing, unreadable or malformed file is reported as "no state" so the engine re-syncs once. */
    public Optional<CommandSyncState> read() {
        try {
            if (!Files.isRegularFile(file)) return Optional.empty();
            JsonNode node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            if (node == null || !node.isObject()) return Optional.empty();
            String applicationId = node.path("applicationId").asText("");
            String fingerprint = node.path("fingerprint").asText("");
            if (applicationId.isEmpty() || fingerprint.isEmpty()) return Optional.empty();
            return Optional.of(new CommandSyncState(applicationId, node.path("scope").asText(CommandSyncState.GLOBAL),
                    fingerprint, node.path("commandCount").asInt(0), node.path("syncedAt").asText("")));
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    public void write(CommandSyncState state) throws IOException {
        ObjectNode node = JSON.createObjectNode();
        node.put("applicationId", state.applicationId());
        node.put("scope", state.scope());
        node.put("fingerprint", state.fingerprint());
        node.put("commandCount", state.commandCount());
        node.put("syncedAt", state.syncedAt());
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node), StandardCharsets.UTF_8);
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
