package com.ztraqto.openxross.core.plugin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.ztraqto.openxross.core.security.SecureJson;
import java.io.IOException;
import java.nio.file.*;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Integrity journal for artifacts successfully activated by Baton; not an authorization/signature store. */
public final class BatonAcceptanceStore {
    private static final int MAX_BYTES = 1024 * 1024;
    private final Path directory;
    public BatonAcceptanceStore(Path runtime) { directory = runtime.toAbsolutePath().resolve(".baton"); }

    public synchronized void accept(String filename, String id, String sha256, String baselineSha256) throws IOException {
        if (!validFilename(filename) || !validId(id) || !validHash(sha256) || !validHash(baselineSha256))
            throw new IllegalArgumentException("Invalid Baton acceptance record");
        BatonPaths.requireNoLinks(directory);
        Files.createDirectories(directory);
        BatonPaths.requireNoLinks(directory);
        Path destination = directory.resolve("accepted-plugins.json");
        BatonPaths.requireNoLinks(destination);
        var mapper = SecureJson.newMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        ObjectNode root;
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS) || Files.size(destination) > MAX_BYTES)
                throw new IOException("Invalid Baton journal size or file type");
            BatonPaths.requireNoLinks(destination);
            try (var input = Files.newInputStream(destination, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("Baton journal exceeds limit");
                var parsed = mapper.readTree(bytes);
                validateSchema(parsed);
                root = (ObjectNode) parsed;
                if (!baselineSha256.equals(root.get("baselineSha256").textValue())) root = mapper.createObjectNode();
            }
        } else {
            root = mapper.createObjectNode();
        }
        root.put("schema", 1); root.put("baselineSha256", baselineSha256);
        if (!root.has("plugins")) root.putObject("plugins");
        ObjectNode plugins = (ObjectNode) root.get("plugins");
        ObjectNode record = mapper.createObjectNode(); record.put("id", id); record.put("sha256", sha256);
        plugins.set(filename, record);
        validateSchema(root);
        byte[] bytes = mapper.writeValueAsBytes(root);
        if (bytes.length > MAX_BYTES) throw new IOException("Baton journal exceeds limit");
        BatonPaths.requireNoLinks(destination);
        Path temporary = Files.createTempFile(directory, "accepted-", ".tmp");
        try {
            BatonPaths.requireNoLinks(temporary);
            try (var channel = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            // No non-atomic fallback: an interrupted journal write must never replace the previous record.
            BatonPaths.requireNoLinks(temporary);
            BatonPaths.requireNoLinks(destination);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            BatonPaths.requireNoLinks(temporary);
            Files.deleteIfExists(temporary);
        }
    }

    private static void validateSchema(JsonNode root) throws IOException {
        if (root == null || !root.isObject() || !keys(root).equals(Set.of("schema", "baselineSha256", "plugins"))
                || !root.get("schema").isInt() || root.get("schema").intValue() != 1
                || !root.get("baselineSha256").isTextual() || !validHash(root.get("baselineSha256").textValue())
                || !root.get("plugins").isObject() || root.get("plugins").size() > 1024) {
            throw new IOException("Invalid Baton journal schema");
        }
        Set<String> names = new HashSet<>();
        Set<String> ids = new HashSet<>();
        var entries = root.get("plugins").fields();
        while (entries.hasNext()) {
            var entry = entries.next();
            JsonNode record = entry.getValue();
            if (!validFilename(entry.getKey()) || !names.add(entry.getKey().toLowerCase(Locale.ROOT))
                    || !record.isObject() || !keys(record).equals(Set.of("id", "sha256"))
                    || !record.get("id").isTextual() || !validId(record.get("id").textValue())
                    || !ids.add(record.get("id").textValue())
                    || !record.get("sha256").isTextual() || !validHash(record.get("sha256").textValue())) {
                throw new IOException("Invalid Baton journal plugin record");
            }
        }
    }

    private static Set<String> keys(JsonNode object) {
        Set<String> names = new HashSet<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static boolean validFilename(String value) {
        return value != null && value.length() <= 255 && value.matches("[A-Za-z0-9._-]+\\.jar");
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[a-z0-9][a-z0-9._-]{0,63}");
    }

    private static boolean validHash(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }
}
