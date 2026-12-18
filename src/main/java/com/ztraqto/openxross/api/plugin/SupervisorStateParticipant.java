package com.ztraqto.openxross.api.plugin;

/** Opt-in state handoff for a Supervisor Engine generation switch. */
public interface SupervisorStateParticipant extends BatonPlugin {
    /** Capture a consistent state without stopping the active plugin. Called again after quiescence for the final handoff. */
    SupervisorPluginState snapshotSupervisorState() throws Exception;

    /** Restore into a loaded, not-yet-enabled candidate. Throw if the schema or state is incompatible. */
    void restoreSupervisorState(SupervisorPluginState state) throws Exception;

    /** Restart any producers stopped by onBatonQuiesce when a generation switch is aborted. */
    void resumeSupervisorAfterAbort() throws Exception;
}
