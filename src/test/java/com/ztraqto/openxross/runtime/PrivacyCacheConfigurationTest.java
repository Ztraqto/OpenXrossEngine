package com.ztraqto.openxross.runtime;

import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Field;
import java.util.Set;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PrivacyCacheConfigurationTest {
    @Test void declaresCompleteMemberOverridePrivacyPolicy() {
        assertEquals(CacheFlag.MEMBER_OVERRIDES, PrivacyCacheConfiguration.REQUIRED_CACHE);
        assertEquals(PrivacyCacheConfiguration.Profile.FULL, PrivacyCacheConfiguration.profile(null));
        assertEquals(PrivacyCacheConfiguration.Profile.LEAN, PrivacyCacheConfiguration.profile("lean"));
        assertThrows(IllegalArgumentException.class, () -> PrivacyCacheConfiguration.profile("unknown"));
        assertThrows(IllegalArgumentException.class,
                () -> PrivacyCacheConfiguration.validate(PrivacyCacheConfiguration.Profile.LEAN, true));
    }

    @Test void leanProfileAvoidsEagerMemberChunkingButKeepsOverrides() throws Exception {
        DefaultShardManagerBuilder builder = DefaultShardManagerBuilder.createDefault("a".repeat(60));
        XrossBotRuntime.configurePrivacyCaches(builder, PrivacyCacheConfiguration.Profile.LEAN);
        Field cacheFlags = DefaultShardManagerBuilder.class.getDeclaredField("cacheFlags");
        cacheFlags.setAccessible(true);
        Field memberPolicy = DefaultShardManagerBuilder.class.getDeclaredField("memberCachePolicy");
        memberPolicy.setAccessible(true);
        Field chunking = DefaultShardManagerBuilder.class.getDeclaredField("chunkingFilter");
        chunking.setAccessible(true);
        assertTrue(((Set<?>) cacheFlags.get(builder)).contains(CacheFlag.MEMBER_OVERRIDES));
        assertEquals(MemberCachePolicy.DEFAULT, memberPolicy.get(builder));
        assertEquals(ChunkingFilter.NONE, chunking.get(builder));
    }
    @Test void productionBuilderPathAppliesPrivacyPolicy() throws Exception {
        DefaultShardManagerBuilder builder = DefaultShardManagerBuilder.createDefault("a".repeat(60));
        XrossBotRuntime.configurePrivacyCaches(builder);
        Field cacheFlags = DefaultShardManagerBuilder.class.getDeclaredField("cacheFlags"); cacheFlags.setAccessible(true);
        Field memberPolicy = DefaultShardManagerBuilder.class.getDeclaredField("memberCachePolicy"); memberPolicy.setAccessible(true);
        Field chunking = DefaultShardManagerBuilder.class.getDeclaredField("chunkingFilter"); chunking.setAccessible(true);
        assertEquals(true, ((Set<?>) cacheFlags.get(builder)).contains(CacheFlag.MEMBER_OVERRIDES));
        assertEquals(MemberCachePolicy.ALL, memberPolicy.get(builder));
        assertEquals(ChunkingFilter.ALL, chunking.get(builder));
    }
}
