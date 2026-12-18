package com.ztraqto.openxross.core.eeob;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Protects the 32-byte EEOB master key at rest.
 *
 * <p>The sealer id is stored (unauthenticated) in the state envelope so the store
 * can find the key again; the state MAC then proves that the unsealed key is the
 * right one.</p>
 */
interface EeobKeySealer {

    /** Stable identifier written to the state file. */
    String id();

    /** Human-readable description of what protects the key. */
    String protection();

    /** Whether this sealer can be used on the current host. */
    boolean available();

    /**
     * An externally supplied key. When present the store uses it instead of
     * generating a key, and {@link #seal} only records nothing.
     */
    default Optional<byte[]> suppliedKey() throws IOException {
        return Optional.empty();
    }

    /** Persist {@code masterKey} for {@code context}. */
    void seal(byte[] masterKey, Context context) throws IOException;

    /** Recover the master key sealed for {@code context}. */
    byte[] unseal(Context context) throws IOException;

    /** Remove persisted key material for {@code context} (used by disable). */
    void destroy(Context context) throws IOException;

    /** Store location and identity available before the key is unsealed. */
    record Context(Path storeDirectory, String storeIdHex) {
    }
}
