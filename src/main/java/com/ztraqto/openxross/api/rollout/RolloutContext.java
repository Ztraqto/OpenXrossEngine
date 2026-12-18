package com.ztraqto.openxross.api.rollout;

/**
 * Where a ring or feature is resolved. A {@code null} shard id is derived from the Guild with
 * Discord's shard formula when the Guild is known.
 *
 * @since 1.9.0
 */
public record RolloutContext(Long guildId, Integer shardId) {
    private static final RolloutContext GLOBAL = new RolloutContext(null, null);

    public RolloutContext {
        if (guildId != null && guildId <= 0L) throw new IllegalArgumentException("guildId must be positive.");
        if (shardId != null && shardId < 0) throw new IllegalArgumentException("shardId must not be negative.");
    }

    public static RolloutContext global() {
        return GLOBAL;
    }

    public static RolloutContext guild(long guildId) {
        return new RolloutContext(guildId, null);
    }

    public static RolloutContext shard(int shardId) {
        return new RolloutContext(null, shardId);
    }

    public static RolloutContext of(Long guildId, Integer shardId) {
        return new RolloutContext(guildId, shardId);
    }
}
