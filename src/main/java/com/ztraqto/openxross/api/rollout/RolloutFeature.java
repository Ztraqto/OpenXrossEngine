package com.ztraqto.openxross.api.rollout;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A feature resolved by Ring Rollout.
 *
 * @param id             feature id, e.g. {@code ads.delivery}
 * @param safeValue      value used while no policy is loaded (fail-safe)
 * @param defaultRollout ring through which the feature is {@code on} when a loaded policy does not
 *                       mention it; {@code null} means the safe value applies instead
 * @since 1.9.0
 */
public record RolloutFeature(String id, String safeValue, String defaultRollout) {
    public static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    public static final String ON = "on";
    public static final String OFF = "off";

    public RolloutFeature {
        Objects.requireNonNull(id, "id");
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid feature id: " + id);
        if (!ON.equals(safeValue) && !OFF.equals(safeValue)) {
            throw new IllegalArgumentException("Feature safe value must be on or off.");
        }
    }

    public static RolloutFeature off(String id) {
        return new RolloutFeature(id, OFF, null);
    }

    public static RolloutFeature rolledOutThrough(String id, String ring) {
        return new RolloutFeature(id, OFF, Objects.requireNonNull(ring, "ring"));
    }
}
