package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.plugin.SupervisorPluginState;
import com.ztraqto.openxross.api.plugin.SupervisorStateParticipant;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Bounded in-memory state envelope for a Supervisor generation handoff. */
public final class SupervisorHandoff {
    public static final int MAX_TOTAL_BYTES = 64 * 1024 * 1024;
    private static final int MAGIC = 0x58534831;
    private static final int MAX_PLUGINS = 4096;
    private SupervisorHandoff() { }

    public static byte[] capture(Map<String, ? extends SupervisorStateParticipant> participants) throws Exception {
        Objects.requireNonNull(participants, "participants");
        if (participants.size() > MAX_PLUGINS) throw new IOException("Too many Supervisor state participants");
        Map<String, SupervisorStateParticipant> ordered = new TreeMap<>();
        for (var item : participants.entrySet()) ordered.put(validId(item.getKey()), Objects.requireNonNull(item.getValue(), "participant"));
        Map<String, SupervisorPluginState> states = new TreeMap<>();
        long total = 8;
        for (var item : ordered.entrySet()) {
            String id = item.getKey();
            SupervisorPluginState state = item.getValue().snapshotSupervisorState();
            if (state == null) throw new IOException("Supervisor state participant returned null: " + id);
            total += 1L + id.length() + 4L + 4L + 32L + state.size();
            if (total > MAX_TOTAL_BYTES) throw new IOException("Supervisor handoff exceeds 64 MiB");
            states.put(id, state);
        }
        var buffer = new ByteArrayOutputStream((int) total);
        try (var output = new DataOutputStream(buffer)) {
            output.writeInt(MAGIC);
            output.writeInt(states.size());
            for (var item : states.entrySet()) {
                byte[] id = item.getKey().getBytes(StandardCharsets.US_ASCII);
                byte[] bytes = item.getValue().bytes();
                output.writeByte(id.length);
                output.write(id);
                output.writeInt(item.getValue().schemaVersion());
                output.writeInt(bytes.length);
                output.write(digest(bytes));
                output.write(bytes);
            }
        }
        return buffer.toByteArray();
    }

    /** Restore only into disposable, inactive candidate instances after all IDs have been validated. */
    public static void restore(byte[] encoded, Map<String, ? extends SupervisorStateParticipant> candidates) throws Exception {
        Objects.requireNonNull(candidates, "candidates");
        Map<String, SupervisorPluginState> states = decode(encoded);
        restoreStates(states, candidates);
    }

    public static void restoreStates(Map<String, SupervisorPluginState> states, Map<String, ? extends SupervisorStateParticipant> candidates) throws Exception {
        Objects.requireNonNull(states, "states");
        Objects.requireNonNull(candidates, "candidates");
        Map<String, SupervisorPluginState> ordered = new TreeMap<>();
        for (var item : states.entrySet()) {
            String id = validId(item.getKey());
            if (item.getValue() == null) throw new IOException("Missing Supervisor participant state: " + id);
            if (candidates.get(id) == null) throw new IOException("Missing Supervisor state participant: " + id);
            ordered.put(id, item.getValue());
        }
        for (var item : ordered.entrySet()) candidates.get(item.getKey()).restoreSupervisorState(item.getValue());
    }

    public static Map<String, SupervisorPluginState> decode(byte[] encoded) throws IOException {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > MAX_TOTAL_BYTES) throw new IOException("Supervisor handoff exceeds 64 MiB");
        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC) throw new IOException("Invalid Supervisor handoff format");
            int count = input.readInt();
            if (count < 0 || count > MAX_PLUGINS) throw new IOException("Invalid Supervisor handoff participant count");
            Map<String, SupervisorPluginState> states = new LinkedHashMap<>();
            for (int index = 0; index < count; index++) {
                int idLength = input.readUnsignedByte();
                if (idLength < 1 || idLength > 64) throw new IOException("Invalid Supervisor participant ID length");
                byte[] idBytes = input.readNBytes(idLength);
                if (idBytes.length != idLength) throw new IOException("Truncated Supervisor participant ID");
                String id = validId(new String(idBytes, StandardCharsets.US_ASCII));
                int schema = input.readInt();
                int length = input.readInt();
                if (schema < 0 || length < 0 || length > SupervisorPluginState.MAX_BYTES || length > input.available() - 32) throw new IOException("Invalid Supervisor participant state length");
                byte[] expected = input.readNBytes(32);
                byte[] bytes = input.readNBytes(length);
                if (expected.length != 32 || bytes.length != length || !MessageDigest.isEqual(expected, digest(bytes))) throw new IOException("Supervisor participant state is corrupt or truncated");
                if (states.putIfAbsent(id, new SupervisorPluginState(schema, bytes)) != null) throw new IOException("Duplicate Supervisor participant ID");
            }
            if (input.available() != 0) throw new IOException("Unexpected trailing Supervisor handoff data");
            return java.util.Collections.unmodifiableMap(states);
        }
    }

    private static String validId(String id) throws IOException {
        if (id == null || !id.matches("[a-z0-9][a-z0-9._-]{0,63}")) throw new IOException("Invalid Supervisor participant ID");
        return id;
    }
    private static byte[] digest(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
