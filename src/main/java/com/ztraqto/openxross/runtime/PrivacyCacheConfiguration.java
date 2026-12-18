package com.ztraqto.openxross.runtime;

import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;

import java.util.Locale;

/** Privacy-critical cache policy for administrator-only channel proofing. */
final class PrivacyCacheConfiguration {
    static final CacheFlag REQUIRED_CACHE = CacheFlag.MEMBER_OVERRIDES;
    /**
     * Cache flag that must accompany {@code GUILD_PRESENCES}. JDA's
     * {@code createDefault} disables it; without it {@code Member#getOnlineStatus()}
     * always reports OFFLINE even when presence events are received.
     */
    static final CacheFlag PRESENCE_CACHE = CacheFlag.ONLINE_STATUS;

    /** Environment opt-in for the privileged presence intent (1.7.0+). */
    static final String PRESENCE_ENV = "XROSS_ENABLE_GUILD_PRESENCES";
    /**
     * JVM system property opt-in. It was honoured by the 1.6.1 production hotpatch
     * and takes precedence over {@link #PRESENCE_ENV} when set.
     */
    static final String PRESENCE_PROPERTY = "xross.presence.enabled";
    static final String PROFILE_ENV = "XROSS_MEMBER_CACHE_PROFILE";

    /** Environment opt-in for the privileged MESSAGE_CONTENT intent (1.9.4+). */
    static final String MESSAGE_CONTENT_ENV = "XROSS_ENABLE_MESSAGE_CONTENT";
    static final String MESSAGE_CONTENT_PROPERTY = "xross.messageContent.enabled";
    /** Environment opt-in for the privileged GUILD_MEMBERS intent (1.9.4+). */
    static final String GUILD_MEMBERS_ENV = "XROSS_ENABLE_GUILD_MEMBERS";
    static final String GUILD_MEMBERS_PROPERTY = "xross.guildMembers.enabled";

    enum Profile { FULL, LEAN }

    private PrivacyCacheConfiguration() { }

    static Profile profile(String value) {
        if (value == null || value.isBlank()) return Profile.FULL;
        try {
            return Profile.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("XROSS_MEMBER_CACHE_PROFILE must be FULL or LEAN", invalid);
        }
    }

    /**
     * Resolves the presence opt-in exactly like the 1.6.1 hotpatch:
     * {@code Boolean.parseBoolean(System.getProperty(PRESENCE_PROPERTY, getenv(PRESENCE_ENV)))}.
     * Anything other than a case-insensitive {@code true} keeps presence disabled.
     */
    static boolean presenceEnabled(String systemPropertyValue, String environmentValue) {
        return Boolean.parseBoolean(systemPropertyValue != null ? systemPropertyValue : environmentValue);
    }

    static boolean presenceEnabledFromRuntime() {
        return presenceEnabled(System.getProperty(PRESENCE_PROPERTY), System.getenv(PRESENCE_ENV));
    }

    /** Same resolution rule as {@link #presenceEnabled}: property wins over environment; only "true" enables. */
    static boolean flag(String systemPropertyValue, String environmentValue) {
        return presenceEnabled(systemPropertyValue, environmentValue);
    }

    static boolean messageContentEnabledFromRuntime() {
        return flag(System.getProperty(MESSAGE_CONTENT_PROPERTY), System.getenv(MESSAGE_CONTENT_ENV));
    }

    static boolean guildMembersEnabledFromRuntime() {
        return flag(System.getProperty(GUILD_MEMBERS_PROPERTY), System.getenv(GUILD_MEMBERS_ENV));
    }

    /**
     * Resolves the member cache profile. An unset value means FULL when the privileged
     * GUILD_MEMBERS intent is enabled and LEAN otherwise (FULL cannot work without it);
     * an explicit value is always honoured and validated separately.
     */
    static Profile profile(String value, boolean guildMembersEnabled) {
        if (value == null || value.isBlank()) return guildMembersEnabled ? Profile.FULL : Profile.LEAN;
        return profile(value);
    }

    /** Validates the full intent/profile combination (1.9.4). */
    static void validate(Profile profile, boolean presenceEnabled, boolean guildMembersEnabled) {
        validate(profile, presenceEnabled);
        if (profile == Profile.FULL && !guildMembersEnabled) {
            throw new IllegalArgumentException(
                    "Member cache profile FULL needs the privileged GUILD_MEMBERS intent; set "
                            + GUILD_MEMBERS_ENV + "=true (and enable Server Members Intent in the Discord Developer Portal) "
                            + "or use XROSS_MEMBER_CACHE_PROFILE=LEAN");
        }
        if (presenceEnabled && !guildMembersEnabled) {
            throw new IllegalArgumentException(
                    "Presence snapshots need the GUILD_MEMBERS intent; set " + GUILD_MEMBERS_ENV + "=true");
        }
    }

    static void validate(Profile profile, boolean presenceEnabled) {
        if (presenceEnabled && profile == Profile.LEAN) {
            throw new IllegalArgumentException(
                    "Presence snapshots need FULL member caching; set XROSS_MEMBER_CACHE_PROFILE=FULL");
        }
    }

    static void apply(DefaultShardManagerBuilder builder, Profile profile) {
        apply(builder, profile, false);
    }

    static void apply(DefaultShardManagerBuilder builder, Profile profile, boolean presenceEnabled) {
        validate(profile, presenceEnabled);
        builder.enableCache(REQUIRED_CACHE);
        if (presenceEnabled) {
            builder.enableCache(PRESENCE_CACHE);
        }
        builder.setMemberCachePolicy(profile == Profile.FULL ? MemberCachePolicy.ALL : MemberCachePolicy.DEFAULT);
        builder.setChunkingFilter(profile == Profile.FULL ? ChunkingFilter.ALL : ChunkingFilter.NONE);
    }
}
