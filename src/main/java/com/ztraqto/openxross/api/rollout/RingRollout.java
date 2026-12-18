package com.ztraqto.openxross.api.rollout;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * Ring Rollout handle of one service: resolves rings and feature values per Guild/Shard from a
 * live {@code oxe.ring-rollout/1} policy. Thread-safe; reads never block on I/O.
 *
 * <p>Resolution order for a ring: Guild rule, Shard rule (only when the policy was written for the
 * current total shard count), policy default ring. For a feature: Guild override, Shard override,
 * per-ring value, rollout ring, entry default, registered default rollout, registered safe value.</p>
 *
 * @since 1.9.0
 */
public interface RingRollout {
    String service();

    List<String> rings();

    String defaultRing();

    /** Registers a feature; idempotent for an identical definition. */
    void registerFeature(RolloutFeature feature);

    /** Validates and activates a policy document received from the operator side. */
    RolloutApplyResult apply(JsonNode policy);

    String ring(RolloutContext context);

    default String ringForGuild(long guildId) {
        return ring(RolloutContext.guild(guildId));
    }

    /** Index of the ring in {@link #rings()}, or -1. */
    int ringIndex(String ring);

    String value(String feature, RolloutContext context);

    default boolean enabled(String feature, RolloutContext context) {
        return RolloutFeature.ON.equals(value(feature, context));
    }

    RolloutSnapshot snapshot();

    /** True when no policy is loaded or the last apply/confirm is older than {@code maxAge}. */
    boolean isStale(Duration maxAge);

    /** Called after every APPLIED change (not on CONFIRMED). Listener failures are logged. */
    void addListener(Consumer<RolloutSnapshot> listener);
}
