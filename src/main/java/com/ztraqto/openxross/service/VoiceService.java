package com.ztraqto.openxross.service;

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManagers;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.fasterxml.jackson.databind.node.IntNode;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import com.ztraqto.openxross.api.storage.IDatabaseOwner;
import com.ztraqto.openxross.core.audio.GuildVoiceState;
import com.ztraqto.openxross.core.audio.data.GuildVoiceConfig;
import com.ztraqto.openxross.core.audio.data.SystemVoiceConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.Objects;
import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.OpusPacket;
import net.dv8tion.jda.api.audio.UserAudio;
import net.dv8tion.jda.api.managers.AudioManager;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class VoiceService implements IService, IDatabaseOwner {

    private static final Logger logger = LoggerFactory.getLogger(VoiceService.class);
    private AudioPlayerManager playerManager;
    private final Map<Long, GuildVoiceState> guildStates = new ConcurrentHashMap<>();
    private final Map<Long, Receiver> receivers = new java.util.HashMap<>();
    private boolean stopped;
    private XrossEngine engine;
    private final GuildSettingsService guildSettingsService;


    private volatile int masterVolume = 100;
    private ScheduledExecutorService configurationPoller;

    public VoiceService(GuildSettingsService guildSettingsService) {
        this.guildSettingsService = guildSettingsService;
    }

    @Override
    public String getDatabaseContextId() {
        return "voice_config"; // data/voice_config.db に保存
    }

    private StorageService getStorage() {
        return engine.getServiceManager().getService(StorageService.class);
    }

    @Override
    public void init(XrossEngine engine) {
        this.engine = engine;
        this.playerManager = new DefaultAudioPlayerManager();
        AudioSourceManagers.registerRemoteSources(playerManager); // YouTube等
        AudioSourceManagers.registerLocalSource(playerManager);  // ローカルファイル

        // マスター音量のロード
        loadMasterVolume();
        guildSettingsService.registerListener(
                "xross-voice",
                GuildSettingsService.VOICE_VOLUME_KEY,
                (guildId, value) -> {
                    GuildVoiceState state = guildStates.get(guildId);
                    if (state != null) {
                        state.applyVolume(value.intValue(), masterVolume);
                    }
                }
        );
        configurationPoller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Xross-Voice-Config");
            thread.setDaemon(true);
            return thread;
        });
        configurationPoller.scheduleAtFixedRate(this::pollMasterVolume, 5, 5, TimeUnit.SECONDS);
    }

    /**
     * The master volume only affects live players. Without one, polling the
     * shared store every 5 seconds was pure storage traffic (one remote read per
     * poll on the Cloudflare D1 provider). A player created later loads the
     * current value first (see {@link #getState}), so idle skipping loses nothing.
     */
    void pollMasterVolume() {
        if (!hasActivePlayers()) return;
        loadMasterVolume();
    }

    boolean hasActivePlayers() { return !guildStates.isEmpty(); }

    void loadMasterVolume() {
        try {
            StorageService storage = getStorage();
            if (storage != null) {
                storage.getWrider().initTable(this, SystemVoiceConfig.class);
                SystemVoiceConfig cfg = storage.getWrider().loadQL(this, SystemVoiceConfig.class, "MASTER");
                if (cfg != null && cfg.volume != this.masterVolume) {
                    this.masterVolume = cfg.volume;
                    guildStates.values().forEach(state ->
                            state.applyVolume(state.getCurrentGuildVolume(), this.masterVolume)
                    );
                }
            }
        } catch (Exception e) {
            logger.error("Failed to load master volume", e);
        }
    }

    private int loadGuildVolume(long guildId) {
        try {
            return guildSettingsService.getInteger(guildId, GuildSettingsService.VOICE_VOLUME_KEY);
        } catch (Exception e) {
            logger.warn("Failed to load guild volume for {}", guildId);
        }
        return 100; // デフォルト
    }

    /**
     * マスター音量を設定する (Bot管理者用)
     * 全サーバーに即時適用される
     */
    public void setMasterVolume(int volume) {
        this.masterVolume = Math.max(0, Math.min(100, volume));

        // DB保存
        if (getStorage() != null) {
            getStorage().getWrider().saveQL(this, new SystemVoiceConfig(this.masterVolume));
        }

        // 全アクティブプレイヤーに適用
        guildStates.values().forEach(state ->
                state.applyVolume(state.getCurrentGuildVolume(), this.masterVolume)
        );
        logger.info("Master volume set to: {}", this.masterVolume);
    }

    /**
     * サーバー音量を設定する (サーバー管理者用)
     */
    public void setGuildVolume(long guildId, int volume) {
        int vol = Math.max(0, Math.min(100, volume)); // 0-100制限

        // DB保存
        guildSettingsService.setValue(guildId, GuildSettingsService.VOICE_VOLUME_KEY, IntNode.valueOf(vol));

        // アクティブなら即時適用
        GuildVoiceState state = guildStates.get(guildId);
        if (state != null) {
            state.applyVolume(vol, this.masterVolume);
        }
    }

    public int getMasterVolume() { return masterVolume; }

    public int getGuildVolume(long guildId) {
        // メモリにあればそれを、なければDBから、それもなければ100
        if (guildStates.containsKey(guildId)) {
            return guildStates.get(guildId).getCurrentGuildVolume();
        }
        return loadGuildVolume(guildId);
    }

    @Override
    public void shutdown() {
        stopReceiving();
        guildStates.values().forEach(GuildVoiceState::destroy);
        guildStates.clear();
        guildSettingsService.unregisterListeners("xross-voice");
        if (configurationPoller != null) {
            configurationPoller.shutdownNow();
            configurationPoller = null;
        }
        playerManager.shutdown();
    }

    @Override
    public String getName() { return "VoiceService"; }

    private GuildVoiceState getState(Guild guild) {
        // Idle polling is skipped, so refresh once before the first player starts.
        if (!guildStates.containsKey(guild.getIdLong())) loadMasterVolume();
        return guildStates.computeIfAbsent(guild.getIdLong(), k -> {
            GuildVoiceState state = new GuildVoiceState(playerManager, guild);
            // 作成時に初期音量を適用する
            int gVol = loadGuildVolume(guild.getIdLong());
            state.applyVolume(gVol, this.masterVolume);
            return state;
        });
    }

    /**
     * VCに参加させる
     */
    public void connect(AudioChannel channel) {
        channel.getGuild().getAudioManager().openAudioConnection(channel);
    }

    @FunctionalInterface
    public interface UserAudioListener {
        /** Called on the audio thread. Do not block. Each buffer belongs to the listener. */
        void onAudio(long userId, byte[] pcm);
    }

    /** Raw Opus payload with unsigned RTP fields. The listener owns the payload array. */
    public record OpusFrame(int sequence, long timestamp, long ssrc, byte[] payload) {}

    @FunctionalInterface
    public interface UserOpusListener {
        /** Called on the audio thread in arrival order. Do not block. */
        void onOpus(long userId, OpusFrame frame);
    }

    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    /**
     * Receive separate 48 kHz signed 16-bit big-endian stereo PCM buffers for consenting users.
     * One subscription per guild. Close on consent withdrawal, disconnect or plugin unload.
     * This does not join the channel, change self-deafen, or record to disk.
     */
    public Subscription receiveUserAudio(AudioChannel channel, Set<Long> userIds, UserAudioListener listener) {
        return subscribe(channel, userIds, Objects.requireNonNull(listener), null);
    }

    /**
     * Receive separate Opus packets without decoding to PCM. The same consent, channel and
     * lifetime rules as receiveUserAudio apply. Close the current subscription to switch formats.
     */
    public Subscription receiveUserOpus(AudioChannel channel, Set<Long> userIds, UserOpusListener listener) {
        return subscribe(channel, userIds, null, Objects.requireNonNull(listener));
    }

    private synchronized Subscription subscribe(AudioChannel channel, Set<Long> userIds,
                                                UserAudioListener pcm, UserOpusListener opus) {
        if (stopped) throw new IllegalStateException("Voice service stopped");
        var ids = Set.copyOf(userIds);
        if (ids.isEmpty()) throw new IllegalArgumentException("Select at least one consenting user");
        Guild guild = channel.getGuild();
        long guildId = guild.getIdLong();
        AudioManager manager = guild.getAudioManager();
        if (receivers.containsKey(guildId) || manager.getReceivingHandler() != null)
            throw new IllegalStateException("An audio receiver is already installed");
        Receiver receiver = new Receiver(manager, channel.getIdLong(), ids, pcm, opus);
        manager.setReceivingHandler(receiver);
        receivers.put(guildId, receiver);
        return () -> detach(guildId, receiver);
    }

    private synchronized void detach(long guildId, Receiver receiver) {
        if (!receivers.remove(guildId, receiver)) return;
        receiver.active = false;
        if (receiver.manager.getReceivingHandler() == receiver) receiver.manager.setReceivingHandler(null);
    }

    synchronized void stopReceiving() {
        stopped = true;
        Map.copyOf(receivers).forEach(this::detach);
    }

    private static final class Receiver implements AudioReceiveHandler {
        private final AudioManager manager;
        private final long channelId;
        private final Set<Long> ids;
        private final UserAudioListener listener;
        private final UserOpusListener opus;
        private volatile boolean active = true;

        Receiver(AudioManager manager, long channelId, Set<Long> ids, UserAudioListener listener, UserOpusListener opus) {
            this.manager = manager;
            this.channelId = channelId;
            this.ids = ids;
            this.listener = listener;
            this.opus = opus;
        }

        @Override public boolean canReceiveUser() {
            return listener != null && receiving();
        }

        @Override public boolean canReceiveEncoded() {
            return opus != null && receiving();
        }

        private boolean receiving() {
            if (!active) return false;
            var connected = manager.getConnectedChannel();
            return active && connected != null && connected.getIdLong() == channelId && !manager.isSelfDeafened();
        }

        @Override public void handleEncodedAudio(OpusPacket packet) {
            long userId = packet.getUserId();
            if (!ids.contains(userId) || !canReceiveEncoded()) return;
            try {
                opus.onOpus(userId, new OpusFrame(packet.getSequence(), Integer.toUnsignedLong(packet.getTimestamp()),
                        Integer.toUnsignedLong(packet.getSSRC()), packet.getOpusAudio()));
            } catch (RuntimeException failure) {
                disable();
            }
        }

        @Override public void handleUserAudio(UserAudio audio) {
            long userId = audio.getUser().getIdLong();
            if (!ids.contains(userId) || !canReceiveUser()) return;
            try {
                listener.onAudio(userId, audio.getAudioData(1.0));
            } catch (RuntimeException failure) {
                disable();
            }
        }

        private void disable() {
            active = false;
            logger.warn("Disabled failing voice listener. Close its subscription before subscribing again.");
        }
    }

    /**
     * 音声を再生する
     * @param guild 対象ギルド
     * @param identifier URLまたはファイルパス
     * @param interrupt trueなら割り込み再生(SE)、falseなら通常再生(BGM)
     */
    public void play(Guild guild, String identifier, boolean interrupt) {
        GuildVoiceState state = getState(guild);

        playerManager.loadItem(identifier, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                if (interrupt) {
                    state.playInterrupt(track);
                } else {
                    state.play(track);
                }
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                // プレイリストの場合は最初の曲だけ再生（簡易実装）
                if (!playlist.getTracks().isEmpty()) {
                    trackLoaded(playlist.getTracks().get(0));
                }
            }

            @Override
            public void noMatches() { logger.warn("Audio source not found: " + identifier); }
            @Override
            public void loadFailed(FriendlyException exception) { logger.error("Audio load failed", exception); }
        });
    }
}
