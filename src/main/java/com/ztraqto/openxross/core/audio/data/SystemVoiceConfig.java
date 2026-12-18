package com.ztraqto.openxross.core.audio.data;

import com.ztraqto.openxross.api.wrider.WriderId;

public class SystemVoiceConfig {
    @WriderId
    public String id = "MASTER"; // 固定ID
    public int volume = 100;     // デフォルト100%

    public SystemVoiceConfig() {}
    public SystemVoiceConfig(int volume) { this.volume = volume; }
}