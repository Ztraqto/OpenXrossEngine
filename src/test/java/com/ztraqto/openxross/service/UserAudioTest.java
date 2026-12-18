package com.ztraqto.openxross.service;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Function;
import net.dv8tion.jda.api.audio.*;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UserAudioTest {
    private AudioReceiveHandler handler;
    private long connected = 42L;
    private boolean deaf;
    private final VoiceService voice = new VoiceService(null);

    private static <T> T stub(Class<T> type, Function<String, Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (obj, method, args) -> answer.apply(method.getName())));
    }

    private final AudioManager manager = (AudioManager) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{AudioManager.class}, (obj, method, args) -> switch (method.getName()) {
                case "setReceivingHandler" -> { handler = (AudioReceiveHandler) args[0]; yield null; }
                case "getReceivingHandler" -> handler;
                case "getConnectedChannel" -> connected == 0 ? null : stub(AudioChannelUnion.class, m -> connected);
                case "isSelfDeafened" -> deaf;
                default -> throw new AssertionError(method);
            });
    private final Guild guild = stub(Guild.class, m -> m.equals("getIdLong") ? 1L : manager);
    private final AudioChannelUnion channel = stub(AudioChannelUnion.class, m -> m.equals("getIdLong") ? 42L : guild);

    private UserAudio samples(long id, int value) {
        return new UserAudio(stub(User.class, m -> id), new short[]{(short) value, -2});
    }

    @Test void separatesSpeakersAndLimitsDeliveryToSelectedChannelAndUsers() {
        var frames = new HashMap<Long, byte[]>();
        var ids = new HashSet<>(Set.of(7L, 8L));
        var subscription = voice.receiveUserAudio(channel, ids, frames::put);
        var current = handler;
        ids.add(9L);
        assertFalse(current.canReceiveCombined());
        assertTrue(current.canReceiveUser());
        current.handleUserAudio(samples(7, 258));
        current.handleUserAudio(samples(8, 11));
        current.handleUserAudio(samples(9, 20));
        assertEquals(Set.of(7L, 8L), frames.keySet());
        assertArrayEquals(new byte[]{1, 2, -1, -2}, frames.get(7L));
        assertArrayEquals(new byte[]{0, 11, -1, -2}, frames.get(8L));
        frames.clear();
        connected = 43;
        current.handleUserAudio(samples(7, 1));
        connected = 0;
        assertFalse(current.canReceiveUser());
        connected = 42;
        deaf = true;
        current.handleUserAudio(samples(7, 1));
        deaf = false;
        subscription.close();
        subscription.close();
        assertNull(handler);
        current.handleUserAudio(samples(7, 1));
        assertTrue(frames.isEmpty());
    }

    @Test void failsClosedAndRespectsOtherReceivers() {
        VoiceService.UserAudioListener sink = (id, bytes) -> { throw new IllegalStateException(); };
        assertThrows(IllegalArgumentException.class, () -> voice.receiveUserAudio(channel, Set.of(), sink));
        var subscription = voice.receiveUserAudio(channel, Set.of(7L), sink);
        assertThrows(IllegalStateException.class, () -> voice.receiveUserAudio(channel, Set.of(8L), sink));
        handler.handleUserAudio(samples(7, 12));
        assertFalse(handler.canReceiveUser());
        var external = new AudioReceiveHandler() {};
        handler = external;
        subscription.close();
        assertSame(external, handler);
        assertThrows(IllegalStateException.class, () -> voice.receiveUserAudio(channel, Set.of(7L), sink));
        handler = null;
        voice.receiveUserAudio(channel, Set.of(7L), sink);
        voice.stopReceiving();
        assertNull(handler);
        assertThrows(IllegalStateException.class, () -> voice.receiveUserAudio(channel, Set.of(7L), sink));
    }

    @Test void nativeVoiceEncryptionIsAvailableOnWindowsX64() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows")
                && System.getProperty("os.arch").equals("amd64"));
        assertTrue(new moe.kyokobot.libdave.NativeDaveFactory().maxSupportedProtocolVersion() > 0);
    }
}
