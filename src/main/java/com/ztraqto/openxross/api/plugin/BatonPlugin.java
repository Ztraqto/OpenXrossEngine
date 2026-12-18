package com.ztraqto.openxross.api.plugin;

/**
 * Baton protocol 1 opt-in. Independent scheduled/async work must own a ticket from
 * XrossPlugin.getBatonWorkTracker(). Engine-managed synchronous dispatch is tracked automatically.
 * Trusted in-process lifecycle coordination; not a sandbox. @since 1.10.0
 */
public interface BatonPlugin {
    /** Stop independent producers without destroying resources needed by live work. */
    default void onBatonQuiesce() {}
}
