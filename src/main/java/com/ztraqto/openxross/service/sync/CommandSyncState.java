package com.ztraqto.openxross.service.sync;

/** Persisted result of the last successful global command sync (command-sync-state.json). */
public record CommandSyncState(String applicationId, String scope, String fingerprint, int commandCount, String syncedAt) {
    public static final String GLOBAL = "global";
}
