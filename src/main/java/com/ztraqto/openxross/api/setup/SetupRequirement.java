package com.ztraqto.openxross.api.setup;

import net.dv8tion.jda.api.Permission;

import java.util.Objects;

/** A permission a plugin needs in a guild or in one specific channel. */
public record SetupRequirement(long channelId, Permission permission, String purpose) {
    public SetupRequirement {
        if (channelId < 0) throw new IllegalArgumentException("channelId must be nonnegative");
        Objects.requireNonNull(permission, "permission");
        if (channelId > 0 && !permission.isChannel())
            throw new IllegalArgumentException("Channel requirements need a channel permission");
        Objects.requireNonNull(purpose, "purpose");
        if (purpose.isBlank()) throw new IllegalArgumentException("purpose must not be blank");
    }

    public static SetupRequirement guild(Permission permission, String purpose) {
        return new SetupRequirement(0, permission, purpose);
    }

    public static SetupRequirement channel(long channelId, Permission permission, String purpose) {
        if (channelId <= 0) throw new IllegalArgumentException("channelId must be positive");
        return new SetupRequirement(channelId, permission, purpose);
    }
}
