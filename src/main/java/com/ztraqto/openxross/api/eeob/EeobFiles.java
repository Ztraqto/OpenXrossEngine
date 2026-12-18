package com.ztraqto.openxross.api.eeob;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Optional;

/**
 * Read access to JSON files that may be protected by Easy Encryption On Boot (EEOB).
 *
 * <p>Plugins pass the same relative file name they would otherwise open from the
 * engine directory (for example {@code "config/my-plugin.json"}). When EEOB is
 * active and the file is listed in {@code eeob_list}, the content is decrypted in
 * memory; otherwise the plaintext file is read from disk. Plugin code is therefore
 * identical whether EEOB is enabled or not.</p>
 *
 * <p>File names are resolved relative to the directory that contains
 * {@code xross.config.json}. Absolute paths, {@code ..} segments, backslashes and
 * symbolic links are rejected. {@code xross.config.json} itself is engine-internal
 * and cannot be read through this API.</p>
 *
 * <p>Decrypted content is never written back to disk by this API.</p>
 *
 * @since 1.8.0
 */
public interface EeobFiles {

    /** Whether this process runs with an EEOB encrypted store. */
    boolean isEncryptionActive();

    /** Whether {@code fileName} is currently stored encrypted by EEOB. */
    boolean isManaged(String fileName);

    /**
     * Returns the UTF-8 content of {@code fileName}, or empty when the file exists
     * neither in the EEOB store nor on disk.
     *
     * @throws IllegalArgumentException if the file name is not an allowed relative path
     * @throws IOException if the file exists but cannot be read or decrypted
     */
    Optional<String> readString(String fileName) throws IOException;

    /**
     * Returns the parsed JSON content of {@code fileName}, or empty when the file
     * does not exist.
     *
     * @throws IllegalArgumentException if the file name is not an allowed relative path
     * @throws IOException if the file cannot be read, decrypted or parsed
     */
    Optional<JsonNode> readJson(String fileName) throws IOException;

    /**
     * Returns {@code fileName} bound to {@code type} with Jackson, or empty when the
     * file does not exist.
     *
     * @throws IllegalArgumentException if the file name is not an allowed relative path
     * @throws IOException if the file cannot be read, decrypted or bound
     */
    <T> Optional<T> read(String fileName, Class<T> type) throws IOException;
}
