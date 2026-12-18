package com.ztraqto.openxross.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VoiceServiceMasterVolumePollTest {
    private static final class Probe extends VoiceService {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicBoolean active = new AtomicBoolean();
        Probe() { super(null); }
        @Override boolean hasActivePlayers() { return active.get(); }
        @Override void loadMasterVolume() { loads.incrementAndGet(); }
    }

    @Test void idleNodeDoesNotReadSharedStorageEveryFiveSeconds() {
        var voice = new Probe();
        for (int i = 0; i < 720; i++) voice.pollMasterVolume(); // one hour of 5-second polls
        assertEquals(0, voice.loads.get(), "No live player: the master volume has nothing to apply to");
    }

    @Test void livePlayersKeepFiveSecondPropagation() {
        var voice = new Probe();
        voice.active.set(true);
        for (int i = 0; i < 12; i++) voice.pollMasterVolume();
        assertEquals(12, voice.loads.get());
        voice.active.set(false);
        voice.pollMasterVolume();
        assertEquals(12, voice.loads.get());
    }
}
