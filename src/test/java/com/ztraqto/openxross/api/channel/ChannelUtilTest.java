package com.ztraqto.openxross.api.channel;

import com.ztraqto.openxross.XrossEngine;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.sharding.ShardManager;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;

class ChannelUtilTest {
    @Test void doesNotSilentlyBroadcastToOnlySomeShards() {
        var shards = com.ztraqto.openxross.config.XrossShardConfiguration.builder()
                .mode(com.ztraqto.openxross.config.XrossShardMode.FIXED).totalShards(2).shardIds(0).build();
        var configuration = com.ztraqto.openxross.config.XrossConfiguration.combined("token").withShards(shards);
        XrossEngine engine = new XrossEngine() {
            @Override public com.ztraqto.openxross.config.XrossConfiguration getConfiguration() { return configuration; }
        };
        assertThrows(IllegalStateException.class, () -> new ChannelUtil(engine).send(ChannelUtil.Target.systemChannel(), "Hello"));
    }
    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
    @Test void namedTargetIncludesAnnouncementChannels() {
        var action = proxy(MessageCreateAction.class, (self, method, args) -> switch (method.getName()) {
            case "setAllowedMentions" -> self;
            case "submit" -> CompletableFuture.completedFuture(null);
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var news = proxy(net.dv8tion.jda.api.entities.channel.concrete.NewsChannel.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 99L;
            case "sendMessage" -> action;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        Guild guild = proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 1L;
            case "getTextChannelsByName" -> List.of();
            case "getNewsChannelsByName" -> List.of(news);
            default -> throw new UnsupportedOperationException(method.getName());
        });
        ShardManager manager = proxy(ShardManager.class, (self, method, args) -> method.getName().equals("getGuilds") ? List.of(guild) : null);
        XrossEngine engine = new XrossEngine() { @Override public ShardManager getShardManager() { return manager; } };
        var delivery = new ChannelUtil(engine).send(ChannelUtil.Target.named("announcements"), "Hello").join().get(0);
        assertTrue(delivery.succeeded());
        assertEquals(99L, delivery.channelId());
    }
    @Test void deliversAndReportsMissingAndAmbiguousChannels() {
        MessageCreateAction action = proxy(MessageCreateAction.class, (self, method, args) -> switch (method.getName()) {
            case "setAllowedMentions" -> self;
            case "submit" -> CompletableFuture.completedFuture(null);
            default -> throw new UnsupportedOperationException(method.getName());
        });
        TextChannel channel = proxy(TextChannel.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 11L;
            case "sendMessage" -> action;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        Guild first = guild(1L, channel, List.of(channel));
        Guild second = guild(2L, null, List.of(channel, channel));
        ShardManager manager = proxy(ShardManager.class, (self, method, args) -> switch (method.getName()) {
            case "getGuilds" -> List.of(first, second);
            case "getGuildById" -> ((Long) args[0] == 1L) ? first : null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        XrossEngine engine = new XrossEngine() { @Override public ShardManager getShardManager() { return manager; } };
        ChannelUtil util = new ChannelUtil(engine);
        var results = util.send(ChannelUtil.Target.systemChannel(), "Hello").join();
        assertEquals(2, results.size());
        assertTrue(results.get(0).succeeded());
        assertEquals(11L, results.get(0).channelId());
        assertFalse(results.get(1).succeeded());
        var named = util.send(ChannelUtil.Target.named("news"), "Hello").join();
        assertTrue(named.get(0).succeeded());
        assertFalse(named.get(1).succeeded());
        assertTrue(util.send(ChannelUtil.Target.systemChannel().inGuild(1), "Hello").join().get(0).succeeded());
        assertFalse(util.send(ChannelUtil.Target.systemChannel().inGuild(9), "Hello").join().get(0).succeeded());
        assertThrows(IllegalArgumentException.class, () -> util.send(ChannelUtil.Target.systemChannel(), ""));
    }
    private static Guild guild(long id, TextChannel system, List<TextChannel> named) {
        return proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "getSystemChannel" -> system;
            case "getTextChannelsByName" -> named;
            case "getNewsChannelsByName" -> List.of();
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }
}
