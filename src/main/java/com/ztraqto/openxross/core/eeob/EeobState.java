package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.core.security.SecureJson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Store metadata. On disk it is an envelope {@code {"format":1,"body":"<base64>","mac":"<base64>"}};
 * the MAC (HMAC-SHA256 with a key derived from the master key) covers the exact body
 * bytes. The body holds no secrets: sealer id, generation, file names and blob names.
 */
record EeobState(
        String storeIdHex,
        String sealer,
        String keyId,
        long generation,
        String updatedAt,
        Map<String, Entry> files,
        List<String> administratorIds
) {
    static final int FORMAT = 1;
    private static final ObjectMapper MAPPER = SecureJson.newMapper();

    /** One encrypted file. {@code generation} is the generation the blob was written in. */
    record Entry(String name, String blob, long generation, String sha256) {
    }

    EeobState {
        files = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(files));
        administratorIds = List.copyOf(administratorIds);
    }

    byte[] storeId() throws EeobException {
        return EeobCrypto.unhex(storeIdHex, EeobCrypto.STORE_ID_BYTES, "storeId");
    }

    /** Envelope read from disk; the body is untrusted until {@link #verify} succeeds. */
    record Envelope(byte[] body, byte[] mac, EeobState unverified) {
        EeobState verify(byte[] stateKey, String expectedKeyId) throws EeobException {
            if (!MessageDigest.isEqual(EeobCrypto.hmac(stateKey, body), mac)) {
                throw new EeobException("EEOB state failed authentication (tampered or wrong key).");
            }
            if (!unverified.keyId().equals(expectedKeyId)) {
                throw new EeobException("EEOB state was written with a different master key.");
            }
            return unverified;
        }
    }

    static Envelope read(Path file) throws IOException {
        JsonNode envelope;
        try {
            envelope = MAPPER.readTree(EeobPaths.readLimited(file, EeobPaths.MAX_FILE_BYTES));
        } catch (IOException exception) {
            throw new EeobException("EEOB state file " + file.getFileName() + " is not valid JSON.", exception);
        }
        if (envelope == null || envelope.path("format").asInt(-1) != FORMAT
                || !envelope.path("body").isTextual() || !envelope.path("mac").isTextual()) {
            throw new EeobException("EEOB state file " + file.getFileName() + " has an unsupported format.");
        }
        byte[] body;
        byte[] mac;
        try {
            body = Base64.getDecoder().decode(envelope.get("body").asText());
            mac = Base64.getDecoder().decode(envelope.get("mac").asText());
        } catch (IllegalArgumentException exception) {
            throw new EeobException("EEOB state file " + file.getFileName() + " is corrupt.");
        }
        return new Envelope(body, mac, parseBody(body));
    }

    void write(Path file, byte[] stateKey) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(toBody());
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("format", FORMAT);
        envelope.put("body", Base64.getEncoder().encodeToString(body));
        envelope.put("mac", Base64.getEncoder().encodeToString(EeobCrypto.hmac(stateKey, body)));
        EeobPaths.writeAtomically(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(envelope));
    }

    private ObjectNode toBody() {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("storeId", storeIdHex);
        body.put("sealer", sealer);
        body.put("keyId", keyId);
        body.put("generation", generation);
        body.put("updatedAt", updatedAt);
        ArrayNode fileArray = body.putArray("files");
        for (Entry entry : files.values()) {
            fileArray.addObject()
                    .put("name", entry.name())
                    .put("blob", entry.blob())
                    .put("generation", entry.generation())
                    .put("sha256", entry.sha256());
        }
        ArrayNode admins = body.putArray("administratorIds");
        administratorIds.forEach(admins::add);
        return body;
    }

    private static EeobState parseBody(byte[] body) throws EeobException {
        try {
            JsonNode node = MAPPER.readTree(body);
            Map<String, Entry> files = new LinkedHashMap<>();
            for (JsonNode file : node.path("files")) {
                Entry entry = new Entry(text(file, "name"), text(file, "blob"),
                        file.path("generation").asLong(-1), text(file, "sha256"));
                if (entry.generation() < 1 || !entry.blob().matches("files/[0-9a-f]{32}\\.g[0-9]+\\.eeob")) {
                    throw new EeobException("EEOB state contains an invalid file entry.");
                }
                files.put(entry.name(), entry);
            }
            List<String> admins = new ArrayList<>();
            for (JsonNode admin : node.path("administratorIds")) {
                if (admin.isTextual() && admin.asText().matches("[0-9]{2,32}")) admins.add(admin.asText());
            }
            long generation = node.path("generation").asLong(-1);
            if (generation < 0) throw new EeobException("EEOB state generation is invalid.");
            return new EeobState(text(node, "storeId"), text(node, "sealer"), text(node, "keyId"),
                    generation, text(node, "updatedAt"), files, admins);
        } catch (EeobException exception) {
            throw exception;
        } catch (IOException | RuntimeException exception) {
            throw new EeobException("EEOB state body is corrupt.", exception);
        }
    }

    private static String text(JsonNode node, String field) throws EeobException {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw new EeobException("EEOB state field " + field + " is missing.");
        return value.asText();
    }

    static boolean exists(Path file) {
        return Files.isRegularFile(file);
    }
}
