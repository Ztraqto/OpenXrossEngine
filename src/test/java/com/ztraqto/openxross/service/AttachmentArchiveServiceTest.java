package com.ztraqto.openxross.service;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.config.XrossEditorConfiguration;
import com.ztraqto.openxross.service.AttachmentArchiveService.ArchiveReference;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.sharding.ShardManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

class AttachmentArchiveServiceTest {
    @Test
    void sharedArchiveBindsDeletionToTheUploadingGuildChannelAndMessage() {
        var config = XrossEditorConfiguration.builder().editorUrl("https://editor.example/")
                .signingSecret("x".repeat(32)).attachmentChannelId(10).build();
        var sensitive = new EditorSensitiveDataService(config);
        sensitive.init(null);
        var archive = new AttachmentArchiveService(sensitive, config);
        var guild = guild(1);
        var otherGuild = guild(2);
        var message = stub(Message.class, (method, args) -> 20L);
        List<Long> reads = new ArrayList<>();
        List<Long> deletes = new ArrayList<>();
        var channel = stub(TextChannel.class, (method, args) -> switch (method.getName()) {
            case "getGuild" -> otherGuild;
            case "getIdLong" -> 10L;
            case "sendFiles" -> stub(method.getReturnType(), (action, ignored) -> CompletableFuture.completedFuture(message));
            case "retrieveMessageById" -> {
                reads.add((Long) args[0]);
                yield stub(method.getReturnType(), (action, ignored) ->
                        CompletableFuture.failedFuture(new IllegalStateException("File unavailable")));
            }
            case "deleteMessageById" -> {
                deletes.add((Long) args[0]);
                yield stub(method.getReturnType(), (action, ignored) -> CompletableFuture.completedFuture(null));
            }
            default -> throw new AssertionError(method);
        });
        var manager = stub(ShardManager.class, (method, args) -> {
            assertEquals(10L, args[0]);
            return channel;
        });
        archive.init(new XrossEngine() {
            @Override public ShardManager getShardManager() { return manager; }
        });
        try {
            var valid = archive.archive(guild, new byte[]{1}, "file", null, 0).join();
            var wrongChannel = new ArchiveReference(11, 20, "file", null, valid.protectedKey(), 0);
            var wrongMessage = new ArchiveReference(10, 21, "file", null, valid.protectedKey(), 0);
            assertFalse(archive.delete(null, valid).join());
            assertFalse(archive.delete(otherGuild, valid).join());
            assertFalse(archive.delete(guild, wrongChannel).join());
            assertFalse(archive.delete(guild, wrongMessage).join());
            assertThrows(CompletionException.class, () -> archive.retrieve(guild, wrongMessage).join());
            assertThrows(CompletionException.class, () -> archive.retrieve(otherGuild, valid).join());
            assertTrue(reads.isEmpty());
            assertTrue(deletes.isEmpty());
            var legacy = new ArchiveReference(10, 21, "file", null, valid.protectedKey().split(":")[0], 0);
            assertFalse(archive.delete(guild, legacy).join());
            assertEquals(List.of(21L), reads);
            assertTrue(deletes.isEmpty());
            assertTrue(archive.delete(guild, valid).join());
            assertEquals(List.of(20L), deletes);
            assertEquals(List.of(21L), reads);
        } finally {
            archive.shutdown();
            sensitive.shutdown();
        }
    }

    private static Guild guild(long id) {
        return stub(Guild.class, (method, args) -> switch (method.getName()) {
            case "getIdLong" -> id;
            case "getSelfMember" -> stub(method.getReturnType(), (permission, ignored) -> true);
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T stub(Class<T> type, BiFunction<Method, Object[], Object> behavior) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> behavior.apply(method, args)));
    }
}
