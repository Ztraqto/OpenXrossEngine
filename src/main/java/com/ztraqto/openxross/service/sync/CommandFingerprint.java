package com.ztraqto.openxross.service.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Stable SHA-256 fingerprint of a global command set (1.9.4).
 *
 * <p>Each command is serialized with JDA's {@code toData()}, rendered as canonical JSON
 * (object keys sorted recursively; array order preserved because option order is
 * significant to Discord), and the commands are sorted by name then type so the
 * registration order never affects the result.
 */
public final class CommandFingerprint {
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private CommandFingerprint() { }

    public static String of(List<? extends CommandData> commands) {
        List<String[]> rendered = new ArrayList<>();
        for (CommandData command : commands) {
            rendered.add(new String[]{command.getName(), String.valueOf(command.getType().getId()), canonicalJson(command)});
        }
        rendered.sort(Comparator.<String[], String>comparing(entry -> entry[0])
                .thenComparing(entry -> entry[1]).thenComparing(entry -> entry[2]));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String[] entry : rendered) {
                digest.update(entry[2].getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable.", impossible);
        }
    }

    static String canonicalJson(CommandData command) {
        try {
            Map<String, Object> map = command.toData().toMap();
            return CANONICAL.writeValueAsString(map);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize command /" + command.getName(), failure);
        }
    }
}
