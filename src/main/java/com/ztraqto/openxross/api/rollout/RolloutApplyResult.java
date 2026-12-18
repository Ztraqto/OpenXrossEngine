package com.ztraqto.openxross.api.rollout;

/**
 * Outcome of {@link RingRollout#apply(com.fasterxml.jackson.databind.JsonNode)}.
 *
 * @since 1.9.0
 */
public record RolloutApplyResult(Status status, long revision, String message) {
    public enum Status {
        /** A newer revision is now active. */
        APPLIED,
        /** The same revision with identical content; only freshness was refreshed. */
        CONFIRMED,
        /** Invalid, older, or conflicting document; the previous policy stays active. */
        REJECTED
    }

    public boolean accepted() {
        return status != Status.REJECTED;
    }
}
