package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.core.security.SecureJson;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Easy Encryption On Boot store.
 *
 * <p>Layout next to the configuration file:</p>
 * <pre>
 * eeob/
 *   state.json        authenticated metadata (current generation)
 *   state.prev.json   previous generation, used by --eeob-rollback
 *   files/*.eeob      AES-256-GCM blobs, one per file and generation
 *   master.*          sealed master key (depends on the sealer)
 *   audit.log         JSON lines, no secret values
 * </pre>
 *
 * <p>Commit protocol: new blobs are written and read back first, then
 * {@code state.json} is replaced atomically (the commit point), and only after that
 * are the plaintext files erased. A crash at any step leaves either the old
 * generation plus the plaintext, or the new generation.</p>
 */
final class EeobStore {
    static final String STORE_DIRECTORY = "eeob";
    static final String CONFIG_EEOB_FLAG = "eeob";
    static final String CONFIG_EEOB_LIST = "eeob_list";
    static final int MAX_LIST_ENTRIES = 64;
    private static final String STATE_FILE = "state.json";
    private static final String PREVIOUS_STATE_FILE = "state.prev.json";
    private static final String FILES_DIRECTORY = "files";
    private static final String LOCK_FILE = ".lock";
    private static final String AUDIT_FILE = "audit.log";
    private static final int BLOB_OVERHEAD = 4096;
    private static final ObjectMapper MAPPER = SecureJson.newMapper();

    enum Kind { MISSING, PLAIN, ACTIVE }

    record BootResult(Kind kind, JsonNode root, EeobNotice notice, List<String> warnings) {
    }

    record Status(boolean active, String sealer, String protection, long generation, String updatedAt,
                  List<String> files, boolean previousGenerationAvailable, String keyIdPrefix) {
    }

    private final Path configFile;
    private final Path base;
    private final String configName;
    private final Path storeDirectory;
    private final EeobSealers sealers;
    private final Clock clock;
    private final List<String> warnings = new ArrayList<>();

    private EeobState state;
    private EeobCrypto.Keys keys;
    private EeobKeySealer sealer;
    private byte[] storeId;

    EeobStore(Path configFile, EeobSealers sealers, Clock clock) {
        this.configFile = configFile.toAbsolutePath().normalize();
        this.base = this.configFile.getParent();
        this.configName = this.configFile.getFileName().toString();
        this.storeDirectory = base.resolve(STORE_DIRECTORY);
        this.sealers = sealers;
        this.clock = clock;
    }

    Path storeDirectory() {
        return storeDirectory;
    }

    String configName() {
        return configName;
    }

    Path base() {
        return base;
    }

    // ------------------------------------------------------------------ boot

    /**
     * Loads the configuration, encrypting any plaintext files first.
     *
     * @param commit false for a dry run ({@code --check-config}): validate and decrypt, never write
     */
    BootResult boot(boolean commit) throws IOException {
        boolean hasStore = EeobState.exists(stateFile());
        boolean hasPlainConfig = EeobPaths.isRegularFileInside(base, configFile);
        if (!hasStore) {
            if (!hasPlainConfig) return new BootResult(Kind.MISSING, null, null, List.copyOf(warnings));
            byte[] raw = EeobPaths.readLimited(configFile, EeobPaths.MAX_FILE_BYTES);
            JsonNode root = parseConfig(raw);
            if (!eeobEnabled(root)) {
                Arrays.fill(raw, (byte) 0);
                return new BootResult(Kind.PLAIN, root, null, List.copyOf(warnings));
            }
            // Validate everything before any key or directory is created.
            validatePlainInputs(root);
            if (!commit) {
                Arrays.fill(raw, (byte) 0);
                warnings.add("Dry run: " + configName + " would be encrypted on the next start.");
                return new BootResult(Kind.PLAIN, root, null, List.copyOf(warnings));
            }
            try (StoreLock ignored = lock()) {
                provision();
                return ingest(raw, root, true);
            }
        }

        try (StoreLock ignored = commit ? lock() : StoreLock.NONE) {
            try {
                open();
            } catch (EeobException failure) {
                if (!hasPlainConfig || !commit) {
                    throw new EeobException("EEOB store cannot be opened: " + failure.getMessage()
                            + " To re-provision, place a plaintext " + configName
                            + " (and the eeob_list files) next to the engine and start again.", failure);
                }
                byte[] raw = EeobPaths.readLimited(configFile, EeobPaths.MAX_FILE_BYTES);
                JsonNode root = parseConfig(raw);
                validatePlainInputs(root);
                Path quarantine = quarantineStore();
                warnings.add("EEOB store could not be opened (" + failure.getMessage() + "); it was moved to "
                        + base.relativize(quarantine) + " and a new store is created from the plaintext files.");
                provision();
                return ingest(raw, root, true);
            }
            byte[] raw = hasPlainConfig ? EeobPaths.readLimited(configFile, EeobPaths.MAX_FILE_BYTES) : null;
            JsonNode newRoot = raw == null ? null : parseConfig(raw);
            if (newRoot != null && newRoot.has(CONFIG_EEOB_FLAG) && !eeobEnabled(newRoot)) {
                warnings.add("\"eeob\": false is ignored because EEOB is already active. "
                        + "Use --eeob-disable --confirm to return to plaintext files.");
            }
            if (!commit) {
                JsonNode root = newRoot != null ? newRoot : decryptJson(configName);
                validatePlainInputs(root);
                if (raw != null) Arrays.fill(raw, (byte) 0);
                return new BootResult(Kind.ACTIVE, root, null, List.copyOf(warnings));
            }
            return ingest(raw, newRoot, false);
        }
    }

    private BootResult ingest(byte[] rawConfig, JsonNode newRoot, boolean initial) throws IOException {
        JsonNode root = newRoot != null ? newRoot : decryptJson(configName);
        List<String> list = parseList(root);
        LinkedHashMap<String, byte[]> incoming = new LinkedHashMap<>();
        if (rawConfig != null) incoming.put(configName, rawConfig);
        incoming.putAll(collectPlainListFiles(list));

        LinkedHashSet<String> desired = new LinkedHashSet<>();
        desired.add(configName);
        desired.addAll(list);
        try {
            EeobNotice notice = commitGeneration(incoming, desired, root, initial);
            for (String name : list) {
                if (!state.files().containsKey(name)) {
                    warnings.add("eeob_list file was not found and is not stored: " + name);
                }
            }
            return new BootResult(Kind.ACTIVE, root, notice, List.copyOf(warnings));
        } finally {
            incoming.values().forEach(bytes -> Arrays.fill(bytes, (byte) 0));
        }
    }

    private EeobNotice commitGeneration(Map<String, byte[]> incoming, Set<String> desired,
                                        JsonNode root, boolean initial) throws IOException {
        long generation = state.generation() + 1;
        LinkedHashMap<String, EeobState.Entry> next = new LinkedHashMap<>();
        List<EeobNotice.FileChange> changes = new ArrayList<>();
        List<Path> writtenBlobs = new ArrayList<>();
        Files.createDirectories(storeDirectory.resolve(FILES_DIRECTORY));

        try {
            for (String name : desired) {
                byte[] plain = incoming.get(name);
                EeobState.Entry previous = state.files().get(name);
                if (plain == null) {
                    if (previous != null) next.put(name, previous);
                    continue;
                }
                EeobNotice.FileChange change = describeChange(name, previous, plain);
                if (change == null) {
                    next.put(name, previous);
                    continue;
                }
                String blobName = blobName(name, generation);
                Path blobPath = storeDirectory.resolve(blobName);
                byte[] blob = EeobCrypto.encrypt(keys.fileKey(), storeId, generation, name, plain);
                EeobPaths.writeAtomically(blobPath, blob);
                writtenBlobs.add(blobPath);
                byte[] check = EeobCrypto.decrypt(keys.fileKey(), storeId, generation, name,
                        EeobPaths.readLimited(blobPath, EeobPaths.MAX_FILE_BYTES + BLOB_OVERHEAD));
                boolean identical = MessageDigest.isEqual(check, plain);
                Arrays.fill(check, (byte) 0);
                if (!identical) throw new EeobException("EEOB read-back verification failed for " + name + ".");
                next.put(name, new EeobState.Entry(name, blobName, generation, EeobCrypto.sha256Hex(blob)));
                changes.add(change);
            }
            for (String name : state.files().keySet()) {
                if (!desired.contains(name)) changes.add(new EeobNotice.FileChange(name, "removed", List.of()));
            }

            if (changes.isEmpty()) {
                eraseIncoming(incoming);
                return null;
            }

            List<String> administrators = administratorIds(root);
            EeobState nextState = new EeobState(state.storeIdHex(), sealer.id(), keys.keyId(), generation,
                    now(), next, administrators);
            if (EeobState.exists(stateFile())) {
                EeobPaths.writeAtomically(previousStateFile(), Files.readAllBytes(stateFile()));
            }
            nextState.write(stateFile(), keys.stateKey());
            Set<String> recipients = new LinkedHashSet<>(state.administratorIds());
            recipients.addAll(administrators);
            state = nextState;

            EeobNotice notice = new EeobNotice(generation, initial, hostName(), sealer.protection(), changes, recipients);
            eraseIncoming(incoming);
            removeUnreferencedBlobs();
            audit(initial ? "PROVISION" : "UPDATE", changes);
            return notice;
        } catch (IOException | RuntimeException failure) {
            for (Path blob : writtenBlobs) {
                if (!isReferenced(blob)) {
                    try {
                        Files.deleteIfExists(blob);
                    } catch (IOException suppressed) {
                        failure.addSuppressed(suppressed);
                    }
                }
            }
            throw failure;
        }
    }

    /** Returns null when the file content is unchanged. */
    private EeobNotice.FileChange describeChange(String name, EeobState.Entry previous, byte[] plain) throws IOException {
        JsonNode after = MAPPER.readTree(plain);
        if (previous == null) return new EeobNotice.FileChange(name, "added", EeobJsonDiff.topLevelKeys(after));
        byte[] old = readManaged(name);
        try {
            if (MessageDigest.isEqual(old, plain)) return null;
            List<String> keys = EeobJsonDiff.changedKeys(MAPPER.readTree(old), after);
            return new EeobNotice.FileChange(name, "updated", keys);
        } finally {
            Arrays.fill(old, (byte) 0);
        }
    }

    /**
     * Runs after the commit point. A file that cannot be erased (for example held open
     * by an editor on Windows) does not fail the start: the encrypted copy is already
     * authoritative, and the next start erases an identical plaintext again.
     */
    private void eraseIncoming(Map<String, byte[]> incoming) {
        for (String name : incoming.keySet()) {
            Path plainFile = name.equals(configName) ? configFile : EeobPaths.resolveInside(base, name);
            try {
                EeobPaths.secureDelete(plainFile);
            } catch (IOException exception) {
                warnings.add("PLAINTEXT WAS NOT DELETED: " + name + " (" + exception.getClass().getSimpleName()
                        + "). Delete it manually; the encrypted copy is already in use.");
            }
        }
    }

    /** Parses eeob_list and every present plaintext list file; throws before anything is written. */
    private void validatePlainInputs(JsonNode root) throws IOException {
        collectPlainListFiles(parseList(root)).values().forEach(bytes -> Arrays.fill(bytes, (byte) 0));
    }

    private Map<String, byte[]> collectPlainListFiles(List<String> list) throws IOException {
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        for (String name : list) {
            Path file = EeobPaths.resolveInside(base, name);
            if (!EeobPaths.isRegularFileInside(base, file)) continue;
            byte[] data = EeobPaths.readLimited(file, EeobPaths.MAX_FILE_BYTES);
            try {
                if (MAPPER.readTree(data) == null) throw new EeobException("empty");
            } catch (IOException exception) {
                Arrays.fill(data, (byte) 0);
                throw new EeobException("eeob_list file is not valid JSON: " + name
                        + " (it was left unchanged; fix it and start again).");
            }
            files.put(name, data);
        }
        return files;
    }

    // ------------------------------------------------------------ key setup

    private void provision() throws IOException {
        EeobPaths.createPrivateDirectory(storeDirectory);
        byte[] newStoreId = EeobCrypto.randomBytes(EeobCrypto.STORE_ID_BYTES);
        String storeIdHex = EeobCrypto.hex(newStoreId);
        EeobKeySealer.Context context = new EeobKeySealer.Context(storeDirectory, storeIdHex);
        List<String> failures = new ArrayList<>();
        for (EeobKeySealer candidate : sealers.provisioningOrder()) {
            byte[] masterKey = null;
            byte[] check = null;
            try {
                masterKey = candidate.suppliedKey().orElseGet(() -> EeobCrypto.randomBytes(EeobCrypto.KEY_BYTES));
                candidate.seal(masterKey, context);
                check = candidate.unseal(context);
                if (!MessageDigest.isEqual(check, masterKey)) throw new EeobException("unseal returned a different key");
                keys = EeobCrypto.deriveKeys(masterKey, newStoreId);
                sealer = candidate;
                storeId = newStoreId;
                state = new EeobState(storeIdHex, candidate.id(), keys.keyId(), 0, now(), Map.of(), List.of());
                if (LocalFileKeySealer.STORE_ID.equals(candidate.id())) {
                    warnings.add("EEOB key is stored inside " + STORE_DIRECTORY + "/ (weak). Supply "
                            + ExternalKeySealer.KEY_FILE_ENVIRONMENT + " from a secret mount for real protection.");
                }
                return;
            } catch (IOException | RuntimeException failure) {
                failures.add(candidate.id() + ": " + failure.getMessage());
                try {
                    candidate.destroy(context);
                } catch (IOException | RuntimeException ignored) {
                    // Nothing usable was left behind.
                }
            } finally {
                if (masterKey != null) Arrays.fill(masterKey, (byte) 0);
                if (check != null) Arrays.fill(check, (byte) 0);
            }
        }
        throw new EeobException("No EEOB key protection could be initialized: " + String.join("; ", failures));
    }

    private void open() throws IOException {
        EeobState.Envelope envelope = EeobState.read(stateFile());
        EeobState unverified = envelope.unverified();
        EeobKeySealer candidate = sealers.byId(unverified.sealer())
                .orElseThrow(() -> new EeobException("Unknown EEOB sealer in state: " + EeobPaths.safeEcho(unverified.sealer())));
        byte[] unverifiedStoreId = unverified.storeId();
        byte[] masterKey = candidate.unseal(new EeobKeySealer.Context(storeDirectory, unverified.storeIdHex()));
        EeobCrypto.Keys derived;
        try {
            if (masterKey.length != EeobCrypto.KEY_BYTES) throw new EeobException("Unsealed EEOB key has the wrong length.");
            derived = EeobCrypto.deriveKeys(masterKey, unverifiedStoreId);
        } finally {
            Arrays.fill(masterKey, (byte) 0);
        }
        state = envelope.verify(derived.stateKey(), derived.keyId());
        keys = derived;
        sealer = candidate;
        storeId = unverifiedStoreId;
        // The authenticated state pins each blob's SHA-256, so a matching blob is known-good
        // ciphertext; checking here routes damage to the re-provision path in boot().
        for (EeobState.Entry entry : state.files().values()) {
            Path blob = storeDirectory.resolve(entry.blob());
            if (!Files.isRegularFile(blob)) throw new EeobException("EEOB blob for " + entry.name() + " is missing.");
            if (!EeobCrypto.sha256Hex(EeobPaths.readLimited(blob, EeobPaths.MAX_FILE_BYTES + BLOB_OVERHEAD)).equals(entry.sha256())) {
                throw new EeobException("EEOB blob for " + entry.name() + " was modified.");
            }
        }
    }

    // ----------------------------------------------------------------- reads

    boolean isManaged(String name) {
        return state != null && state.files().containsKey(name);
    }

    List<String> managedNames() {
        return state == null ? List.of() : List.copyOf(state.files().keySet());
    }

    byte[] readManaged(String name) throws IOException {
        EeobState.Entry entry = state == null ? null : state.files().get(name);
        if (entry == null) throw new EeobException("File is not stored by EEOB: " + name);
        byte[] blob = EeobPaths.readLimited(storeDirectory.resolve(entry.blob()), EeobPaths.MAX_FILE_BYTES + BLOB_OVERHEAD);
        if (!EeobCrypto.sha256Hex(blob).equals(entry.sha256())) {
            throw new EeobException("EEOB blob for " + name + " does not match its recorded checksum.");
        }
        return EeobCrypto.decrypt(keys.fileKey(), storeId, entry.generation(), name, blob);
    }

    private JsonNode decryptJson(String name) throws IOException {
        byte[] plain = readManaged(name);
        try {
            return parseConfig(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    // ------------------------------------------------------------ operations

    Status status() throws IOException {
        if (!EeobState.exists(stateFile())) return new Status(false, null, null, 0, null, List.of(), false, null);
        open();
        return new Status(true, sealer.id(), sealer.protection(), state.generation(), state.updatedAt(),
                managedNames(), EeobState.exists(previousStateFile()), keys.keyId().substring(0, 8));
    }

    /** Swaps the current and previous generation. Running it again rolls forward. */
    long rollback() throws IOException {
        requireStore();
        try (StoreLock ignored = lock()) {
            open();
            if (!EeobState.exists(previousStateFile())) throw new EeobException("No previous EEOB generation is available.");
            EeobState previous = EeobState.read(previousStateFile()).verify(keys.stateKey(), keys.keyId());
            for (EeobState.Entry entry : previous.files().values()) {
                if (!Files.isRegularFile(storeDirectory.resolve(entry.blob()))) {
                    throw new EeobException("Previous EEOB generation is incomplete (" + entry.name() + " is missing).");
                }
            }
            byte[] current = Files.readAllBytes(stateFile());
            byte[] older = Files.readAllBytes(previousStateFile());
            EeobPaths.writeAtomically(stateFile(), older);
            EeobPaths.writeAtomically(previousStateFile(), current);
            state = previous;
            audit("ROLLBACK", List.of());
            return previous.generation();
        }
    }

    /**
     * Writes every stored file back as plaintext and removes the store (key, blobs,
     * state). Refuses to overwrite an existing plaintext file. Returns the restored paths.
     */
    List<Path> disable() throws IOException {
        requireStore();
        try (StoreLock ignored = lock()) {
            open();
            LinkedHashMap<Path, byte[]> restored = new LinkedHashMap<>();
            try {
                for (String name : state.files().keySet()) {
                    Path target = name.equals(configName) ? configFile : EeobPaths.resolveInside(base, name);
                    if (Files.exists(target)) {
                        throw new EeobException("Refusing to overwrite existing plaintext file: " + base.relativize(target));
                    }
                    restored.put(target, readManaged(name));
                }
                for (Map.Entry<Path, byte[]> entry : restored.entrySet()) {
                    Files.createDirectories(entry.getKey().getParent());
                    EeobPaths.writeAtomically(entry.getKey(), entry.getValue());
                }
            } finally {
                restored.values().forEach(bytes -> Arrays.fill(bytes, (byte) 0));
            }
            audit("DISABLE", List.of());
            sealer.destroy(new EeobKeySealer.Context(storeDirectory, state.storeIdHex()));
            deleteStoreContents();
            return List.copyOf(restored.keySet());
        }
    }

    // --------------------------------------------------------------- helpers

    private void requireStore() throws EeobException {
        if (!EeobState.exists(stateFile())) throw new EeobException("No EEOB store exists next to " + configName + ".");
    }

    private JsonNode parseConfig(byte[] raw) throws IOException {
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(raw);
        } catch (IOException exception) {
            throw new IOException("Xross configuration is not valid JSON: " + configName
                    + " (" + exception.getClass().getSimpleName() + ").", exception);
        }
        if (parsed == null || !parsed.isObject()) {
            throw new IOException("Xross configuration root must be a JSON object: " + configName);
        }
        return parsed;
    }

    static boolean eeobEnabled(JsonNode root) {
        JsonNode flag = root.path(CONFIG_EEOB_FLAG);
        if (flag.isMissingNode() || flag.isNull()) return false;
        if (!flag.isBoolean()) throw new IllegalArgumentException("\"eeob\" must be true or false.");
        return flag.booleanValue();
    }

    List<String> parseList(JsonNode root) {
        JsonNode node = root.path(CONFIG_EEOB_LIST);
        if (node.isMissingNode() || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("\"eeob_list\" must be an array of relative .json paths.");
        if (node.size() > MAX_LIST_ENTRIES) {
            throw new IllegalArgumentException("\"eeob_list\" supports at most " + MAX_LIST_ENTRIES + " files.");
        }
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) throw new IllegalArgumentException("\"eeob_list\" entries must be strings.");
            names.add(EeobPaths.normalizeListEntry(item.asText(), configName));
        }
        return List.copyOf(names);
    }

    private static List<String> administratorIds(JsonNode root) {
        List<String> ids = new ArrayList<>();
        for (JsonNode id : root.path("discord").path("administratorIds")) {
            String value = id.asText("").trim();
            if (value.matches("[0-9]{2,32}") && !ids.contains(value)) ids.add(value);
        }
        return ids;
    }

    private String blobName(String name, long generation) {
        String id = EeobCrypto.sha256Hex((state.storeIdHex() + "/" + name).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
        return FILES_DIRECTORY + "/" + id + ".g" + generation + ".eeob";
    }

    private boolean isReferenced(Path blob) {
        String relative = storeDirectory.relativize(blob).toString().replace('\\', '/');
        return referencedBlobs().contains(relative);
    }

    private Set<String> referencedBlobs() {
        Set<String> referenced = new HashSet<>();
        if (state != null) state.files().values().forEach(entry -> referenced.add(entry.blob()));
        if (EeobState.exists(previousStateFile())) {
            try {
                EeobState.read(previousStateFile()).unverified().files().values()
                        .forEach(entry -> referenced.add(entry.blob()));
            } catch (IOException ignored) {
                // An unreadable previous state keeps nothing alive.
            }
        }
        return referenced;
    }

    private void removeUnreferencedBlobs() {
        Path directory = storeDirectory.resolve(FILES_DIRECTORY);
        if (!Files.isDirectory(directory)) return;
        Set<String> referenced = referencedBlobs();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                String relative = FILES_DIRECTORY + "/" + file.getFileName();
                if (!referenced.contains(relative)) Files.deleteIfExists(file);
            }
        } catch (IOException exception) {
            warnings.add("Could not remove superseded EEOB blobs: " + exception.getMessage());
        }
    }

    /**
     * Moves the unusable store contents aside. The lock file (held by this process)
     * and the audit log stay in place; Windows cannot move a directory with an open file.
     */
    private Path quarantineStore() throws IOException {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(Instant.now(clock).atZone(clock.getZone()));
        Path target = base.resolve(STORE_DIRECTORY + ".quarantine-" + stamp);
        EeobPaths.createPrivateDirectory(target);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(storeDirectory)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (LOCK_FILE.equals(name) || AUDIT_FILE.equals(name)) continue;
                Files.move(entry, target.resolve(name));
            }
        }
        state = null;
        keys = null;
        sealer = null;
        storeId = null;
        return target;
    }

    private void deleteStoreContents() throws IOException {
        Path files = storeDirectory.resolve(FILES_DIRECTORY);
        if (Files.isDirectory(files)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(files)) {
                for (Path file : stream) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(files);
        }
        Files.deleteIfExists(previousStateFile());
        Files.deleteIfExists(stateFile());
        Files.deleteIfExists(storeDirectory.resolve(LOCK_FILE));
    }

    private void audit(String event, List<EeobNotice.FileChange> changes) {
        try {
            ObjectNode line = MAPPER.createObjectNode();
            line.put("at", now());
            line.put("event", event);
            line.put("generation", state == null ? 0 : state.generation());
            line.put("sealer", sealer == null ? null : sealer.id());
            line.put("host", hostName());
            ArrayNode changed = line.putArray("changes");
            for (EeobNotice.FileChange change : changes) {
                changed.addObject().put("file", change.name()).put("kind", change.kind()).put("keys", change.keys().size());
            }
            Path audit = storeDirectory.resolve(AUDIT_FILE);
            boolean created = !Files.exists(audit);
            Files.write(audit, (MAPPER.writeValueAsString(line) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (created) EeobPaths.restrictFile(audit);
        } catch (IOException exception) {
            warnings.add("Could not write the EEOB audit log: " + exception.getMessage());
        }
    }

    private StoreLock lock() throws IOException {
        EeobPaths.createPrivateDirectory(storeDirectory);
        FileChannel channel = FileChannel.open(storeDirectory.resolve(LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                throw new EeobException("Another OpenXross process is updating the EEOB store.");
            }
            return () -> {
                try {
                    lock.release();
                } finally {
                    channel.close();
                }
            };
        } catch (OverlappingFileLockException exception) {
            channel.close();
            throw new EeobException("The EEOB store is already locked by this process.");
        }
    }

    private Path stateFile() {
        return storeDirectory.resolve(STATE_FILE);
    }

    private Path previousStateFile() {
        return storeDirectory.resolve(PREVIOUS_STATE_FILE);
    }

    private String now() {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.now(clock));
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException | RuntimeException exception) {
            String fallback = System.getenv("COMPUTERNAME");
            if (fallback == null) fallback = System.getenv("HOSTNAME");
            return fallback == null ? "unknown-host" : fallback;
        }
    }

    List<String> warnings() {
        return List.copyOf(warnings);
    }

    @FunctionalInterface
    private interface StoreLock extends AutoCloseable {
        StoreLock NONE = () -> {
        };

        @Override
        void close() throws IOException;
    }
}
