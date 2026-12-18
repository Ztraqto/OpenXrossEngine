package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.eeob.EeobFiles;
import com.ztraqto.openxross.core.security.SecureJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Process-wide EEOB entry point used by the configuration loader, the launcher
 * and the plugin API.
 */
public final class EeobRuntime {
    private static final Logger logger = LoggerFactory.getLogger("OpenXross.EEOB");
    private static final Object LOCK = new Object();

    private static volatile EeobRuntime current = new EeobRuntime(null, null, null);
    private static volatile boolean dryRun;

    private final Path base;
    private final String configName;
    private final EeobStore store;
    private final FilesView files = new FilesView();
    private volatile EeobNotice pendingNotice;

    private EeobRuntime(Path base, String configName, EeobStore store) {
        this.base = base;
        this.configName = configName;
        this.store = store;
    }

    /** {@code --check-config}: validate and decrypt, but never write or delete. */
    public static void setDryRun(boolean enabled) {
        dryRun = enabled;
    }

    /**
     * Loads {@code configFile}, running EEOB first. Returns null when neither a
     * plaintext file nor an EEOB store exists.
     */
    public static JsonNode bootConfiguration(Path configFile) throws IOException {
        return bootConfiguration(configFile, EeobSealers.system(), Clock.systemUTC());
    }

    static JsonNode bootConfiguration(Path configFile, EeobSealers sealers, Clock clock) throws IOException {
        synchronized (LOCK) {
            EeobStore store = new EeobStore(configFile, sealers, clock);
            EeobStore.BootResult result = store.boot(!dryRun);
            result.warnings().forEach(warning -> logger.warn("{}", warning));
            EeobRuntime runtime = new EeobRuntime(store.base(), store.configName(),
                    result.kind() == EeobStore.Kind.ACTIVE ? store : null);
            if (result.kind() == EeobStore.Kind.ACTIVE) {
                logger.info("EEOB active: {} file(s) decrypted in memory from {}/.", store.managedNames().size(),
                        EeobStore.STORE_DIRECTORY);
            }
            if (result.notice() != null) {
                logger.warn("{}", result.notice().logMessage().replace("\n", System.lineSeparator()));
                runtime.pendingNotice = result.notice();
            }
            current = runtime;
            return result.root();
        }
    }

    public static boolean isActive() {
        return current.store != null;
    }

    /** Plugin-facing read API (works with and without EEOB). */
    public static EeobFiles files() {
        return current.files;
    }

    /** Sends the change notice of this boot to the bot administrators, once. */
    public static void deliverPendingNotice(XrossEngine engine) {
        EeobRuntime runtime = current;
        EeobNotice notice = runtime.pendingNotice;
        if (notice == null) return;
        runtime.pendingNotice = null;
        EeobNotifier.deliver(engine, notice);
    }

    // ----------------------------------------------------------- CLI helpers

    public static String status(Path configFile) throws IOException {
        EeobStore.Status status = new EeobStore(configFile, EeobSealers.system(), Clock.systemUTC()).status();
        if (!status.active()) return "EEOB: inactive (no store next to " + configFile.getFileName() + ").";
        return String.join(System.lineSeparator(),
                "EEOB: active",
                "  key protection : " + status.protection() + " [" + status.sealer() + "]",
                "  key id         : " + status.keyIdPrefix() + "...",
                "  generation     : " + status.generation() + " (updated " + status.updatedAt() + ")",
                "  rollback ready : " + status.previousGenerationAvailable(),
                "  files          : " + String.join(", ", status.files()));
    }

    public static long rollback(Path configFile) throws IOException {
        return new EeobStore(configFile, EeobSealers.system(), Clock.systemUTC()).rollback();
    }

    public static List<Path> disable(Path configFile) throws IOException {
        return new EeobStore(configFile, EeobSealers.system(), Clock.systemUTC()).disable();
    }

    /** Tests only: forget the process-wide state. */
    public static void resetForTests() {
        synchronized (LOCK) {
            current = new EeobRuntime(null, null, null);
            dryRun = false;
        }
    }

    /** {@link EeobFiles} backed by this runtime. */
    private final class FilesView implements EeobFiles {
        private final ObjectMapper mapper = SecureJson.newMapper();

        @Override
        public boolean isEncryptionActive() {
            return store != null;
        }

        @Override
        public boolean isManaged(String fileName) {
            return store != null && store.isManaged(validate(fileName));
        }

        @Override
        public Optional<String> readString(String fileName) throws IOException {
            Optional<byte[]> bytes = readBytes(validate(fileName));
            if (bytes.isEmpty()) return Optional.empty();
            byte[] data = bytes.get();
            try {
                return Optional.of(new String(data, StandardCharsets.UTF_8));
            } finally {
                Arrays.fill(data, (byte) 0);
            }
        }

        @Override
        public Optional<JsonNode> readJson(String fileName) throws IOException {
            Optional<byte[]> bytes = readBytes(validate(fileName));
            if (bytes.isEmpty()) return Optional.empty();
            byte[] data = bytes.get();
            try {
                return Optional.of(mapper.readTree(data));
            } catch (IOException exception) {
                throw new IOException("EEOB file is not valid JSON: " + fileName, exception);
            } finally {
                Arrays.fill(data, (byte) 0);
            }
        }

        @Override
        public <T> Optional<T> read(String fileName, Class<T> type) throws IOException {
            Optional<JsonNode> node = readJson(fileName);
            if (node.isEmpty()) return Optional.empty();
            return Optional.of(mapper.treeToValue(node.get(), type));
        }

        private Optional<byte[]> readBytes(String name) throws IOException {
            if (store != null && store.isManaged(name)) return Optional.of(store.readManaged(name));
            Path root = base != null ? base : Path.of("").toAbsolutePath().normalize();
            Path file = EeobPaths.resolveInside(root, name);
            if (!EeobPaths.isRegularFileInside(root, file)) return Optional.empty();
            return Optional.of(EeobPaths.readLimited(file, EeobPaths.MAX_FILE_BYTES));
        }

        private String validate(String fileName) {
            String name = EeobPaths.normalizeRelative(fileName, "fileName");
            String engineConfig = configName != null ? configName : "xross.config.json";
            if (name.equals(engineConfig)) {
                throw new IllegalArgumentException(engineConfig + " is engine-internal and cannot be read through EeobFiles.");
            }
            if (name.equals(EeobStore.STORE_DIRECTORY) || name.startsWith(EeobStore.STORE_DIRECTORY + "/")) {
                throw new IllegalArgumentException("The EEOB store directory cannot be read through EeobFiles.");
            }
            return name;
        }
    }
}
