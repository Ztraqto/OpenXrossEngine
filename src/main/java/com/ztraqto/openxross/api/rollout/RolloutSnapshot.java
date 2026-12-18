package com.ztraqto.openxross.api.rollout;

/**
 * Read-only state of a Ring Rollout handle.
 *
 * @param loaded            whether any policy has been applied
 * @param revision          active policy revision, -1 when none
 * @param confirmedAtMillis last successful apply/confirm, 0 when none
 * @param policyJson        canonical JSON of the active policy, empty when none
 * @since 1.9.0
 */
public record RolloutSnapshot(String service, boolean loaded, long revision, long confirmedAtMillis, String policyJson) {
}
