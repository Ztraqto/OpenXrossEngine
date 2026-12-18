package com.ztraqto.openxross.core.audio.data;

import com.ztraqto.openxross.api.wrider.WriderId;

public class GuildVoiceConfig {
    @WriderId
    public long guildId;
    public int volume = 100;     // デフォルト100%

    public GuildVoiceConfig() {}
    public GuildVoiceConfig(long guildId, int volume) {
        this.guildId = guildId;
        this.volume = volume;
    }
}