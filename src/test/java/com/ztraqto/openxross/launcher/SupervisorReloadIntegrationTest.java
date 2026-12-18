package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.core.supervisor.SupervisorHandoff;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorReloadIntegrationTest {
    @TempDir Path temp;
    private static final CountDownLatch stopped = new CountDownLatch(1);

    public static void main(String[] args) throws Exception {
        Path marker = Path.of(args[0]);
        SupervisorLink link = SupervisorLink.connect();
        if (link.isStandby()) {
            byte[] state = link.awaitActivation();
            SupervisorHandoff.decode(state);
            java.util.Arrays.fill(state, (byte) 0);
            if (args.length > 1 && args[1].equals("fail-candidate")) System.exit(1);
            link.ready(() -> true, SupervisorReloadIntegrationTest::context, new SupervisorHandoffSession(new FakeEngine(marker)));
            Files.writeString(marker.resolve("candidate-ready"), "ready");
            stopped.await(30, TimeUnit.SECONDS);
        } else {
            link.ready(() -> true, SupervisorReloadIntegrationTest::context, new SupervisorHandoffSession(new FakeEngine(marker)));
            link.requestReload();
            stopped.await(30, TimeUnit.SECONDS);
            Thread.sleep(250);
        }
    }

    static SupervisorContext context() { return new SupervisorContext("fake-token", 100, 200, Set.of(3L), 1, List.of(0), false); }

    static class FakeEngine implements SupervisorHandoffSession.Engine, SupervisorHandoffSession.Drain {
        private final Path marker;
        FakeEngine(Path marker) { this.marker = marker; }
        public SupervisorHandoffSession.Drain open() { return this; }
        public void drain(Duration timeout) { }
        public byte[] snapshot(Duration timeout) throws Exception { return SupervisorHandoff.capture(Map.of()); }
        public void resume(Duration timeout) throws Exception { Files.writeString(marker.resolve("old-resumed"), "resumed"); }
        public void commitAndUnload() { }
        public void stop() { stopped.countDown(); }
        public void releaseAfterGatewayShutdown() throws Exception { Files.writeString(marker.resolve("old-released"), "released"); }
    }

    @Test void supervisorAdoptsNewGenerationAndStopsItOnShutdown() throws Exception {
        Path data = temp.resolve("supervisor");
        var store = new SupervisorGenerationStore(data);
        var supervisor = new Supervisor(getClass().getName(), SupervisorTest.testClasspath(), new int[]{0}, 50, 1000, 3,
                store, false, (context, actions) -> { throw new AssertionError("Unexpected recovery"); }, 0);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> supervisor.run(List.of(temp.toString())));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            Path ready = data.resolve("runtime/engine/gen-000002/ready");
            while (!Files.exists(ready) && !result.isDone() && System.nanoTime() < deadline) Thread.sleep(50);
            assertTrue(Files.exists(temp.resolve("candidate-ready")));
            assertTrue(Files.exists(temp.resolve("old-released")));
            assertTrue(Files.exists(ready), "New generation was not adopted");
            supervisor.stop();
            assertEquals(0, result.get(15, TimeUnit.SECONDS));
            assertFalse(Files.exists(data.resolve("active.json")));
            assertFalse(Files.exists(data.resolve("candidate.json")));
        } finally {
            supervisor.stop();
            executor.shutdownNow();
        }
    }

    @Test void supervisorResumesOldGenerationWhenCandidateFails() throws Exception {
        Path data = temp.resolve("supervisor");
        var store = new SupervisorGenerationStore(data);
        var supervisor = new Supervisor(getClass().getName(), SupervisorTest.testClasspath(), new int[]{0}, 50, 1000, 3,
                store, false, (context, actions) -> { throw new AssertionError("Unexpected recovery"); }, 0);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> supervisor.run(List.of(temp.toString(), "fail-candidate")));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (!Files.exists(temp.resolve("old-resumed")) && !result.isDone() && System.nanoTime() < deadline) Thread.sleep(50);
            assertTrue(Files.exists(temp.resolve("old-resumed")), "Previous Engine was not resumed");
            assertFalse(Files.exists(temp.resolve("old-released")));
            assertFalse(Files.exists(data.resolve("runtime/engine/gen-000002/ready")));
            supervisor.stop();
            assertEquals(0, result.get(15, TimeUnit.SECONDS));
        } finally {
            supervisor.stop();
            executor.shutdownNow();
        }
    }
}
