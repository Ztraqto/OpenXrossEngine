package com.ztraqto.openxross.core.eeob;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Fallback: the master key is stored as an owner-only file.
 *
 * <ul>
 *   <li>{@code local-file-home}: under the engine user's profile
 *       ({@code $XDG_CONFIG_HOME/openxross/eeob-keys} or {@code %LOCALAPPDATA%\OpenXross\eeob-keys}),
 *       i.e. outside the engine directory, so copying or backing up the engine
 *       directory alone does not reveal the secrets.</li>
 *   <li>{@code local-file-store}: inside the store directory. Used only in containers
 *       where the user profile is not persistent. This is obfuscation-grade
 *       protection and is logged as such; supply {@code XROSS_EEOB_KEY_FILE} instead.</li>
 * </ul>
 */
final class LocalFileKeySealer implements EeobKeySealer {
    static final String HOME_ID = "local-file-home";
    static final String STORE_ID = "local-file-store";

    private final boolean insideStore;
    private final Map<String, String> environment;

    private LocalFileKeySealer(boolean insideStore, Map<String, String> environment) {
        this.insideStore = insideStore;
        this.environment = environment;
    }

    static LocalFileKeySealer home() {
        return new LocalFileKeySealer(false, System.getenv());
    }

    static LocalFileKeySealer home(Map<String, String> environment) {
        return new LocalFileKeySealer(false, environment);
    }

    static LocalFileKeySealer store() {
        return new LocalFileKeySealer(true, System.getenv());
    }

    @Override
    public String id() {
        return insideStore ? STORE_ID : HOME_ID;
    }

    @Override
    public String protection() {
        return insideStore
                ? "key file inside the store directory (WEAK: key and ciphertext are stored together)"
                : "owner-only key file in the user profile (" + keyDirectory() + ")";
    }

    @Override
    public boolean available() {
        return insideStore || keyDirectory() != null;
    }

    @Override
    public void seal(byte[] masterKey, Context context) throws IOException {
        Path file = keyFile(context);
        EeobPaths.createPrivateDirectory(file.getParent());
        EeobPaths.writeAtomically(file, masterKey);
    }

    @Override
    public byte[] unseal(Context context) throws IOException {
        Path file = keyFile(context);
        if (!Files.isRegularFile(file)) throw new EeobException("EEOB key file is missing: " + file);
        byte[] key = EeobPaths.readLimited(file, 4096);
        if (key.length != EeobCrypto.KEY_BYTES) throw new EeobException("EEOB key file is corrupt: " + file);
        return key;
    }

    @Override
    public void destroy(Context context) throws IOException {
        EeobPaths.secureDelete(keyFile(context));
    }

    private Path keyFile(Context context) throws EeobException {
        if (insideStore) return context.storeDirectory().resolve("master.key");
        Path directory = keyDirectory();
        if (directory == null) throw new EeobException("No user profile directory is available for the EEOB key.");
        return directory.resolve(context.storeIdHex() + ".key");
    }

    private Path keyDirectory() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        String base = windows ? environment.get("LOCALAPPDATA") : environment.get("XDG_CONFIG_HOME");
        if (base != null && !base.isBlank()) {
            return Path.of(base.trim()).resolve(windows ? "OpenXross" : "openxross").resolve("eeob-keys");
        }
        String home = System.getProperty("user.home", "");
        if (home.isBlank() || "?".equals(home)) return null;
        return windows
                ? Path.of(home, "AppData", "Local", "OpenXross", "eeob-keys")
                : Path.of(home, ".config", "openxross", "eeob-keys");
    }
}
