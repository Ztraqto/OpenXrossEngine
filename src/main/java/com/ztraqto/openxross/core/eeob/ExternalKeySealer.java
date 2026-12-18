package com.ztraqto.openxross.core.eeob;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A master key supplied from outside the engine directory: {@code XROSS_EEOB_KEY_FILE}
 * (Docker/Compose secrets, Kubernetes secrets) or the systemd credential
 * {@code $CREDENTIALS_DIRECTORY/xross-eeob-key} ({@code LoadCredentialEncrypted=}).
 * Nothing is written to the store; the key must be supplied on every start.
 *
 * <p>The file contains the 32-byte key as Base64 (for example
 * {@code head -c 32 /dev/urandom | base64}) or as 32 raw bytes.</p>
 */
final class ExternalKeySealer implements EeobKeySealer {
    static final String ID = "external";
    static final String KEY_FILE_ENVIRONMENT = "XROSS_EEOB_KEY_FILE";
    static final String SYSTEMD_CREDENTIAL = "xross-eeob-key";

    private final Map<String, String> environment;

    ExternalKeySealer() {
        this(System.getenv());
    }

    ExternalKeySealer(Map<String, String> environment) {
        this.environment = environment;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String protection() {
        return "external key file (" + source().map(Path::toString).orElse("not configured") + ")";
    }

    @Override
    public boolean available() {
        return source().isPresent();
    }

    @Override
    public Optional<byte[]> suppliedKey() throws IOException {
        return source().isPresent() ? Optional.of(readKey()) : Optional.empty();
    }

    @Override
    public void seal(byte[] masterKey, Context context) {
        // The operator owns the key; nothing is persisted in the store.
    }

    @Override
    public byte[] unseal(Context context) throws IOException {
        if (source().isEmpty()) {
            throw new EeobException("This EEOB store uses an external key, but neither " + KEY_FILE_ENVIRONMENT
                    + " nor the systemd credential " + SYSTEMD_CREDENTIAL + " is set.");
        }
        return readKey();
    }

    @Override
    public void destroy(Context context) {
        // The operator removes the external key.
    }

    private Optional<Path> source() {
        String explicit = environment.get(KEY_FILE_ENVIRONMENT);
        if (explicit != null && !explicit.isBlank()) return Optional.of(Path.of(explicit.trim()).toAbsolutePath().normalize());
        String credentials = environment.get("CREDENTIALS_DIRECTORY");
        if (credentials != null && !credentials.isBlank()) {
            Path credential = Path.of(credentials.trim()).resolve(SYSTEMD_CREDENTIAL);
            if (Files.isRegularFile(credential)) return Optional.of(credential);
        }
        return Optional.empty();
    }

    private byte[] readKey() throws IOException {
        Path file = source().orElseThrow();
        if (!Files.isRegularFile(file)) throw new EeobException("EEOB external key file does not exist: " + file);
        warnIfShared(file);
        byte[] raw = EeobPaths.readLimited(file, 4096);
        try {
            if (raw.length == EeobCrypto.KEY_BYTES) return raw;
            String text = new String(raw, StandardCharsets.US_ASCII).trim();
            byte[] decoded = Base64.getDecoder().decode(text);
            if (decoded.length != EeobCrypto.KEY_BYTES) {
                Arrays.fill(decoded, (byte) 0);
                throw new EeobException("EEOB external key must be 32 bytes (Base64 or raw).");
            }
            return decoded;
        } catch (IllegalArgumentException exception) {
            throw new EeobException("EEOB external key is neither 32 raw bytes nor valid Base64.");
        } finally {
            if (raw.length != EeobCrypto.KEY_BYTES) Arrays.fill(raw, (byte) 0);
        }
    }

    private static void warnIfShared(Path file) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            if (permissions.contains(PosixFilePermission.OTHERS_READ) || permissions.contains(PosixFilePermission.GROUP_READ)) {
                System.err.println("[OpenXross EEOB] External key file is readable by group/others; restrict it to the engine user (chmod 400).");
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // Not a POSIX file system.
        }
    }
}
