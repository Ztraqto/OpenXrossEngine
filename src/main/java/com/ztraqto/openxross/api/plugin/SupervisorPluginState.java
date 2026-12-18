package com.ztraqto.openxross.api.plugin;

import java.util.Objects;

/** Versioned opaque plugin state; bytes are defensively copied. */
public final class SupervisorPluginState {
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private final int schemaVersion;
    private final byte[] bytes;

    public SupervisorPluginState(int schemaVersion, byte[] bytes) {
        if (schemaVersion < 0) throw new IllegalArgumentException("State schema version must be nonnegative");
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Plugin state exceeds 16 MiB");
        this.schemaVersion = schemaVersion;
        this.bytes = bytes.clone();
    }

    public int schemaVersion() { return schemaVersion; }
    public byte[] bytes() { return bytes.clone(); }
    public int size() { return bytes.length; }
}
