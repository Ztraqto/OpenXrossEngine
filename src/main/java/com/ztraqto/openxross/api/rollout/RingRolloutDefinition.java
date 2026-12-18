package com.ztraqto.openxross.api.rollout;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Ordered rings of one service. Index 0 is the most advanced ring (receives changes first).
 *
 * @since 1.9.0
 */
public record RingRolloutDefinition(String service, List<String> rings, String defaultRing) {
    public static final Pattern SERVICE = Pattern.compile("[a-z0-9][a-z0-9.-]{0,63}");
    public static final Pattern RING = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,31}");

    public RingRolloutDefinition {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(rings, "rings");
        if (!SERVICE.matcher(service).matches()) throw new IllegalArgumentException("Invalid Ring Rollout service id: " + service);
        rings = List.copyOf(rings);
        if (!validRings(rings)) throw new IllegalArgumentException("Rings must be 2..16 unique names matching " + RING.pattern() + ".");
        if (!rings.contains(defaultRing)) throw new IllegalArgumentException("defaultRing must be one of the rings.");
    }

    /** Index of the ring, or -1 when unknown. */
    public int indexOf(String ring) {
        return ring == null ? -1 : rings.indexOf(ring);
    }

    public static boolean validRings(List<String> rings) {
        if (rings.size() < 2 || rings.size() > 16) return false;
        Set<String> seen = new HashSet<>();
        for (String ring : rings) {
            if (ring == null || !RING.matcher(ring).matches() || !seen.add(ring.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }
}
