package com.ztraqto.openxross.launcher;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorHandoffSessionTest {
    static class Fake implements SupervisorHandoffSession.Engine, SupervisorHandoffSession.Drain {
        List<String> calls = new ArrayList<>();
        boolean failSnapshot;
        boolean failResume;
        public SupervisorHandoffSession.Drain open() { calls.add("open"); return this; }
        public void drain(Duration timeout) { calls.add("drain"); }
        public byte[] snapshot(Duration timeout) throws Exception {
            calls.add("snapshot");
            if (failSnapshot) throw new Exception("snapshot failed");
            return new byte[]{1, 2};
        }
        public void resume(Duration timeout) throws Exception {
            calls.add("resume");
            if (failResume) throw new Exception("resume failed");
        }
        public void commitAndUnload() { calls.add("unload"); }
        public void stop() { calls.add("stop"); }
        public void releaseAfterGatewayShutdown() { calls.add("release"); }
    }

    @Test void abortRequiresMatchingTransferAndRestoresAdmission() throws Exception {
        Fake engine = new Fake();
        SupervisorHandoffSession session = new SupervisorHandoffSession(engine);
        assertArrayEquals(new byte[]{1, 2}, session.prepare(42));
        assertThrows(IllegalStateException.class, () -> session.prepare(43));
        assertThrows(IllegalStateException.class, () -> session.abort(43));
        session.abort(42);
        assertEquals(List.of("open", "drain", "snapshot", "resume"), engine.calls);
        session.prepare(44);
    }

    @Test void commitStopsGatewayBeforeReleasingAdmission() throws Exception {
        Fake engine = new Fake();
        SupervisorHandoffSession session = new SupervisorHandoffSession(engine);
        session.prepare(1);
        session.commit(1);
        assertEquals(List.of("open", "drain", "snapshot", "unload", "stop", "release"), engine.calls);
        assertThrows(IllegalStateException.class, () -> session.abort(1));
    }

    @Test void failedSnapshotResumesOrReportsUnsafeFailure() {
        Fake engine = new Fake();
        engine.failSnapshot = true;
        SupervisorHandoffSession session = new SupervisorHandoffSession(engine);
        assertThrows(Exception.class, () -> session.prepare(1));
        assertEquals(List.of("open", "drain", "snapshot", "resume"), engine.calls);
        engine.failResume = true;
        assertThrows(SupervisorHandoffSession.UnsafeHandoffException.class, () -> session.prepare(2));
        assertThrows(IllegalStateException.class, () -> session.prepare(3));
    }
}
