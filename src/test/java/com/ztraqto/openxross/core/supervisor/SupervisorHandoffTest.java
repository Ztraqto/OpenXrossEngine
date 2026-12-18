package com.ztraqto.openxross.core.supervisor;

import com.ztraqto.openxross.api.plugin.SupervisorPluginState;
import com.ztraqto.openxross.api.plugin.SupervisorStateParticipant;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorHandoffTest {
    private static final class Participant implements SupervisorStateParticipant {
        private SupervisorPluginState state;
        private int restored;
        Participant(int version, String value) { state = new SupervisorPluginState(version, value.getBytes(StandardCharsets.UTF_8)); }
        @Override public SupervisorPluginState snapshotSupervisorState() { return state; }
        @Override public void restoreSupervisorState(SupervisorPluginState state) { this.state = state; restored++; }
        @Override public void resumeSupervisorAfterAbort() { }
    }

    @Test void capturesDeterministicallyAndRestoresVersionedState() throws Exception {
        var alpha = new Participant(3, "alpha secret");
        var beta = new Participant(2, "beta");
        byte[] first = SupervisorHandoff.capture(Map.of("z.beta", beta, "a.alpha", alpha));
        byte[] second = SupervisorHandoff.capture(Map.of("a.alpha", alpha, "z.beta", beta));
        assertArrayEquals(first, second);
        var targetA = new Participant(0, "old");
        var targetB = new Participant(0, "old");
        SupervisorHandoff.restore(first, Map.of("a.alpha", targetA, "z.beta", targetB));
        assertEquals(3, targetA.state.schemaVersion());
        assertEquals("alpha secret", new String(targetA.state.bytes(), StandardCharsets.UTF_8));
        assertEquals(2, targetB.state.schemaVersion());
        assertEquals(1, targetA.restored);
    }

    @Test void rejectsCorruptTruncatedDuplicateAndTrailingDataBeforeRestore() throws Exception {
        byte[] valid = SupervisorHandoff.capture(Map.of("plugin", new Participant(1, "state")));
        byte[] corrupt = valid.clone(); corrupt[corrupt.length - 1] ^= 1;
        assertThrows(IOException.class, () -> SupervisorHandoff.decode(corrupt));
        assertThrows(IOException.class, () -> SupervisorHandoff.decode(Arrays.copyOf(valid, valid.length - 1)));
        assertThrows(IOException.class, () -> SupervisorHandoff.decode(Arrays.copyOf(valid, valid.length + 1)));
        var output = new java.io.ByteArrayOutputStream();
        try (var data = new java.io.DataOutputStream(output)) {
            data.writeInt(0x58534831); data.writeInt(2);
            data.write(valid, 8, valid.length - 8); data.write(valid, 8, valid.length - 8);
        }
        assertThrows(IOException.class, () -> SupervisorHandoff.decode(output.toByteArray()));
        var target = new Participant(0, "untouched");
        assertThrows(IOException.class, () -> SupervisorHandoff.restore(corrupt, Map.of("plugin", target)));
        assertEquals(0, target.restored);
    }

    @Test void validatesEveryTargetBeforeCallingAnyRestore() throws Exception {
        byte[] encoded = SupervisorHandoff.capture(Map.of("first", new Participant(1, "one"), "second", new Participant(1, "two")));
        var first = new Participant(0, "unchanged");
        assertThrows(IOException.class, () -> SupervisorHandoff.restore(encoded, Map.of("first", first)));
        assertEquals(0, first.restored);
        assertThrows(IOException.class, () -> SupervisorHandoff.capture(Map.of("bad id", first)));
    }

    @Test void stateIsDefensivelyCopiedAndBounded() {
        byte[] input = {1, 2, 3};
        var state = new SupervisorPluginState(1, input);
        input[0] = 9;
        byte[] exported = state.bytes(); exported[1] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, state.bytes());
        assertThrows(IllegalArgumentException.class, () -> new SupervisorPluginState(-1, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new SupervisorPluginState(0, new byte[SupervisorPluginState.MAX_BYTES + 1]));
    }

    @Test void rejectsAggregateStateLargerThanTheTransferLimit() {
        var state = new SupervisorPluginState(0, new byte[SupervisorPluginState.MAX_BYTES]);
        SupervisorStateParticipant participant = new SupervisorStateParticipant() {
            @Override public SupervisorPluginState snapshotSupervisorState() { return state; }
            @Override public void restoreSupervisorState(SupervisorPluginState ignored) { }
            @Override public void resumeSupervisorAfterAbort() { }
        };
        assertThrows(IOException.class, () -> SupervisorHandoff.capture(Map.of("one", participant, "two", participant, "three", participant, "four", participant)));
    }

    @Test void engineAcceptsOneDefensiveHandoffAndConsumesItOnce() {
        var engine = new com.ztraqto.openxross.XrossEngine();
        byte[] source = {1, 2, 3};
        engine.prepareSupervisorHandoff(source);
        source[0] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, engine.consumeSupervisorHandoff());
        assertNull(engine.consumeSupervisorHandoff());
        assertThrows(IllegalStateException.class, () -> engine.prepareSupervisorHandoff(new byte[]{4}));
    }

    @Test void engineRejectsDatabaseOnlyHandoffBeforeStartingDatabase() {
        var engine = new com.ztraqto.openxross.XrossEngine();
        engine.prepareSupervisorHandoff(new byte[0]);
        var database = com.ztraqto.openxross.config.XrossDbConfiguration.builder().build();
        var config = com.ztraqto.openxross.config.XrossConfiguration.database(database);
        assertThrows(IllegalArgumentException.class, () -> engine.start(config));
        assertFalse(engine.isRunning());
        engine.stop();
    }
}
