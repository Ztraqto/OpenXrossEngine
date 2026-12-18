package com.ztraqto.openxross.service.sync;

/** Pure decision logic: should the global command set be pushed to Discord? */
public final class CommandSyncPlanner {
    public enum Decision {
        SYNC_FORCED(true, "forced by --sync-commands"),
        SYNC_NO_STATE(true, "no previous sync state"),
        SYNC_APPLICATION_CHANGED(true, "application id differs from the last sync"),
        SYNC_FINGERPRINT_CHANGED(true, "command definitions changed"),
        SKIP_UNCHANGED(false, "command definitions unchanged");

        private final boolean sync;
        private final String reason;

        Decision(boolean sync, String reason) {
            this.sync = sync;
            this.reason = reason;
        }

        public boolean shouldSync() { return sync; }
        public String reason() { return reason; }
    }

    private CommandSyncPlanner() { }

    public static Decision decide(CommandSyncState previous, String applicationId, String fingerprint, boolean force) {
        if (force) return Decision.SYNC_FORCED;
        if (previous == null) return Decision.SYNC_NO_STATE;
        if (!CommandSyncState.GLOBAL.equals(previous.scope())
                || !previous.applicationId().equals(applicationId)) return Decision.SYNC_APPLICATION_CHANGED;
        if (!previous.fingerprint().equals(fingerprint)) return Decision.SYNC_FINGERPRINT_CHANGED;
        return Decision.SKIP_UNCHANGED;
    }
}
