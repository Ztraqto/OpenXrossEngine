package com.ztraqto.openxross.runtime;

import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1.7.1: the presence opt-in must enable both the intent and the ONLINE_STATUS cache. */
final class GatewayConfigurationTest {

    private static DefaultShardManagerBuilder builder() {
        return DefaultShardManagerBuilder.createDefault("a".repeat(60));
    }

    private static Object field(DefaultShardManagerBuilder builder, String name) throws Exception {
        Field field = DefaultShardManagerBuilder.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(builder);
    }

    private static EnumSet<GatewayIntent> intents(DefaultShardManagerBuilder builder) throws Exception {
        return GatewayIntent.getIntents((Integer) field(builder, "intents"));
    }

    private static Set<?> cacheFlags(DefaultShardManagerBuilder builder) throws Exception {
        return (Set<?>) field(builder, "cacheFlags");
    }

    @Test
    void presenceDisabledKeepsDefaultBehaviour() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.FULL, false, true, true);

        EnumSet<GatewayIntent> intents = intents(builder);
        assertTrue(intents.containsAll(XrossBotRuntime.BASE_INTENTS));
        assertFalse(intents.contains(GatewayIntent.GUILD_PRESENCES));
        assertFalse(cacheFlags(builder).contains(CacheFlag.ONLINE_STATUS));
        assertTrue(cacheFlags(builder).contains(CacheFlag.MEMBER_OVERRIDES));
        assertEquals(MemberCachePolicy.ALL, field(builder, "memberCachePolicy"));
        assertEquals(ChunkingFilter.ALL, field(builder, "chunkingFilter"));
    }

    @Test
    void presenceEnabledAddsIntentAndOnlineStatusCache() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.FULL, true, true, true);

        EnumSet<GatewayIntent> intents = intents(builder);
        assertTrue(intents.containsAll(XrossBotRuntime.BASE_INTENTS));
        assertTrue(intents.contains(GatewayIntent.GUILD_PRESENCES));
        assertTrue(cacheFlags(builder).contains(CacheFlag.ONLINE_STATUS));
        assertTrue(cacheFlags(builder).contains(CacheFlag.MEMBER_OVERRIDES));
        assertEquals(MemberCachePolicy.ALL, field(builder, "memberCachePolicy"));
        assertEquals(ChunkingFilter.ALL, field(builder, "chunkingFilter"));
    }

    @Test
    void leanProfileWithoutPresenceIsSelective() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.LEAN, false, false, false);

        assertFalse(intents(builder).contains(GatewayIntent.GUILD_PRESENCES));
        assertTrue(intents(builder).containsAll(XrossBotRuntime.BASE_INTENTS));
        assertFalse(cacheFlags(builder).contains(CacheFlag.ONLINE_STATUS));
        assertTrue(cacheFlags(builder).contains(CacheFlag.MEMBER_OVERRIDES));
        assertEquals(MemberCachePolicy.DEFAULT, field(builder, "memberCachePolicy"));
        assertEquals(ChunkingFilter.NONE, field(builder, "chunkingFilter"));
    }

    @Test
    void leanProfileWithPresenceFailsFastWithoutTouchingBuilder() throws Exception {
        DefaultShardManagerBuilder builder = builder();
        int intentsBefore = (Integer) field(builder, "intents");

        assertThrows(IllegalArgumentException.class, () -> XrossBotRuntime.configureGateway(
                builder, PrivacyCacheConfiguration.Profile.LEAN, true, false, true));
        assertThrows(IllegalArgumentException.class, () -> PrivacyCacheConfiguration.apply(
                builder, PrivacyCacheConfiguration.Profile.LEAN, true));
        assertEquals(intentsBefore, field(builder, "intents"));
        assertFalse(cacheFlags(builder).contains(CacheFlag.ONLINE_STATUS));
    }

    @Test
    void presenceOptInHonoursSystemPropertyThenEnvironment() {
        assertFalse(PrivacyCacheConfiguration.presenceEnabled(null, null));
        assertFalse(PrivacyCacheConfiguration.presenceEnabled(null, "false"));
        assertFalse(PrivacyCacheConfiguration.presenceEnabled(null, "yes"));
        assertTrue(PrivacyCacheConfiguration.presenceEnabled(null, "true"));
        assertTrue(PrivacyCacheConfiguration.presenceEnabled(null, "TRUE"));
        assertTrue(PrivacyCacheConfiguration.presenceEnabled("true", null));
        // The system property wins when present, as in the 1.6.1 hotpatch.
        assertTrue(PrivacyCacheConfiguration.presenceEnabled("true", "false"));
        assertFalse(PrivacyCacheConfiguration.presenceEnabled("false", "true"));
        assertEquals("xross.presence.enabled", PrivacyCacheConfiguration.PRESENCE_PROPERTY);
        assertEquals("XROSS_ENABLE_GUILD_PRESENCES", PrivacyCacheConfiguration.PRESENCE_ENV);
    }

    @Test
    void runtimeResolutionReadsSystemProperty() {
        String previous = System.getProperty(PrivacyCacheConfiguration.PRESENCE_PROPERTY);
        try {
            System.setProperty(PrivacyCacheConfiguration.PRESENCE_PROPERTY, "true");
            assertTrue(PrivacyCacheConfiguration.presenceEnabledFromRuntime());
            System.setProperty(PrivacyCacheConfiguration.PRESENCE_PROPERTY, "false");
            assertFalse(PrivacyCacheConfiguration.presenceEnabledFromRuntime());
        } finally {
            if (previous == null) System.clearProperty(PrivacyCacheConfiguration.PRESENCE_PROPERTY);
            else System.setProperty(PrivacyCacheConfiguration.PRESENCE_PROPERTY, previous);
        }
    }

    @Test
    void defaultIntentsAreNonPrivilegedOnly() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.LEAN, false, false, false);

        // createDefault() carries only JDA's non-privileged defaults; none of the privileged intents may appear.
        assertTrue(intents(builder).containsAll(XrossBotRuntime.BASE_INTENTS));
        assertFalse(intents(builder).contains(GatewayIntent.MESSAGE_CONTENT));
        assertFalse(intents(builder).contains(GatewayIntent.GUILD_MEMBERS));
        assertFalse(intents(builder).contains(GatewayIntent.GUILD_PRESENCES));
        assertEquals(java.util.List.of(GatewayIntent.GUILD_MESSAGES, GatewayIntent.GUILD_VOICE_STATES),
                XrossBotRuntime.BASE_INTENTS);
        assertEquals(XrossBotRuntime.BASE_INTENTS, XrossBotRuntime.requestedIntents(false, false, false));
    }

    @Test
    void messageContentIsAnExplicitOptIn() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.LEAN, false, true, false);

        assertTrue(intents(builder).contains(GatewayIntent.MESSAGE_CONTENT));
        assertFalse(intents(builder).contains(GatewayIntent.GUILD_MEMBERS));
        assertFalse(intents(builder).contains(GatewayIntent.GUILD_PRESENCES));
    }

    @Test
    void guildMembersIsAnExplicitOptIn() throws Exception {
        DefaultShardManagerBuilder builder = XrossBotRuntime.configureGateway(
                builder(), PrivacyCacheConfiguration.Profile.FULL, false, false, true);

        assertTrue(intents(builder).contains(GatewayIntent.GUILD_MEMBERS));
        assertFalse(intents(builder).contains(GatewayIntent.MESSAGE_CONTENT));
        assertEquals(MemberCachePolicy.ALL, field(builder, "memberCachePolicy"));
    }

    @Test
    void fullProfileWithoutGuildMembersFailsFast() throws Exception {
        DefaultShardManagerBuilder builder = builder();
        int intentsBefore = (Integer) field(builder, "intents");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> XrossBotRuntime.configureGateway(builder, PrivacyCacheConfiguration.Profile.FULL, false, false, false));
        assertTrue(failure.getMessage().contains("XROSS_ENABLE_GUILD_MEMBERS"));
        assertThrows(IllegalArgumentException.class,
                () -> XrossBotRuntime.configureGateway(builder, PrivacyCacheConfiguration.Profile.FULL, false, true, false));
        assertEquals(intentsBefore, field(builder, "intents"));
    }

    @Test
    void presenceWithoutGuildMembersFailsFast() {
        assertThrows(IllegalArgumentException.class, () -> PrivacyCacheConfiguration.validate(
                PrivacyCacheConfiguration.Profile.FULL, true, false));
    }

    @Test
    void unsetProfileFollowsTheMembersOptIn() {
        assertEquals(PrivacyCacheConfiguration.Profile.LEAN, PrivacyCacheConfiguration.profile(null, false));
        assertEquals(PrivacyCacheConfiguration.Profile.LEAN, PrivacyCacheConfiguration.profile(" ", false));
        assertEquals(PrivacyCacheConfiguration.Profile.FULL, PrivacyCacheConfiguration.profile(null, true));
        assertEquals(PrivacyCacheConfiguration.Profile.FULL, PrivacyCacheConfiguration.profile("full", false));
        assertEquals(PrivacyCacheConfiguration.Profile.LEAN, PrivacyCacheConfiguration.profile("lean", true));
    }

    @Test
    void privilegedIntentOptInsHonourPropertyThenEnvironment() {
        assertEquals("XROSS_ENABLE_MESSAGE_CONTENT", PrivacyCacheConfiguration.MESSAGE_CONTENT_ENV);
        assertEquals("XROSS_ENABLE_GUILD_MEMBERS", PrivacyCacheConfiguration.GUILD_MEMBERS_ENV);
        assertFalse(PrivacyCacheConfiguration.flag(null, null));
        assertFalse(PrivacyCacheConfiguration.flag(null, "yes"));
        assertTrue(PrivacyCacheConfiguration.flag(null, "TRUE"));
        assertTrue(PrivacyCacheConfiguration.flag("true", "false"));
        assertFalse(PrivacyCacheConfiguration.flag("false", "true"));
        assertEquals(java.util.List.of(GatewayIntent.GUILD_MESSAGES, GatewayIntent.GUILD_VOICE_STATES,
                        GatewayIntent.MESSAGE_CONTENT, GatewayIntent.GUILD_MEMBERS, GatewayIntent.GUILD_PRESENCES),
                XrossBotRuntime.requestedIntents(true, true, true));
    }
}
