package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.core.supervisor.SupervisorHandoff;
import com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorSwitchTest {
    @TempDir Path temp;

    public static void main(String[] args) throws Exception {
        SupervisorLink link = SupervisorLink.connect();
        if (args[0].equals("standby-failure")) System.exit(1);
        byte[] state = link.awaitActivation();
        java.util.Arrays.fill(state, (byte) 0);
        if (args[0].equals("activation-failure")) System.exit(1);
        link.ready(() -> true, () -> new SupervisorContext("fake-token", 100, 200, Set.of(3L), 1, List.of(0), false));
        if (args[0].equals("during-grace")) link.requestReload();
        if (args[0].equals("grace-failure")) { Thread.sleep(50); System.exit(1); }
        Thread.sleep(30000);
    }

    @Test void healthyCandidateReceivesStateAndCommits() throws Exception { exercise("success", "COMMIT"); }
    @Test void extraReloadDuringGraceDoesNotAbortSwitch() throws Exception { exercise("during-grace", "COMMIT"); }
    @Test void failedCandidateAfterHandoffResumesOldEngine() throws Exception { exercise("activation-failure", "ABORT"); }
    @Test void candidateExitDuringGraceResumesOldEngine() throws Exception { exercise("grace-failure", "ABORT"); }
    @Test void failedStandbyLeavesOldEngineUntouched() throws Exception { exercise("standby-failure", "NONE"); }

    private void exercise(String mode, String expected) throws Exception {
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        var owner = new AtomicReference<Process>();
        try (var lease = store.lock(); var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var old = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort()); var peer = server.accept()) {
            peer.setSoTimeout(30000);
            var executor = Executors.newSingleThreadExecutor();
            try {
                var observed = executor.submit(() -> {
                    var input = new DataInputStream(peer.getInputStream());
                    var output = new DataOutputStream(peer.getOutputStream());
                    if (expected.equals("NONE")) return "NONE";
                    String[] prepare = input.readUTF().split("/");
                    assertEquals("PREPARE", prepare[0]);
                    long transfer = Long.parseLong(prepare[1]);
                    long generation = Long.parseLong(prepare[2]);
                    output.writeUTF("HANDOFF/" + transfer + "/" + generation);
                    SupervisorHandoffFrames.write(output, transfer, generation, SupervisorHandoff.capture(Map.of()));
                    String command = input.readUTF();
                    while (command.startsWith("PING/")) {
                        output.writeUTF("PONG2/" + command.substring(5) + "/{}");
                        output.flush();
                        command = input.readUTF();
                    }
                    if (command.equals("COMMIT/" + transfer)) { output.writeUTF("COMMITTED/" + transfer); output.flush(); return "COMMIT"; }
                    if (command.equals("ABORT/" + transfer)) { output.writeUTF("ABORTED/" + transfer); output.flush(); return "ABORT"; }
                    throw new AssertionError(command);
                });
                var switcher = new SupervisorSwitch(store, SupervisorTest.testClasspath(), getClass().getName(), List.of(), List.of(mode), owner::set, mode.equals("success") ? 5500 : 1000);
                var input = new DataInputStream(old.getInputStream());
                var output = new DataOutputStream(old.getOutputStream());
                if (expected.equals("COMMIT")) {
                    var candidate = switcher.execute(old, input, output);
                    assertTrue(candidate.process().isAlive());
                    candidate.socket().close();
                    candidate.process().destroyForcibly();
                    candidate.process().waitFor(5, TimeUnit.SECONDS);
                } else {
                    assertThrows(SupervisorSwitch.Rejected.class, () -> switcher.execute(old, input, output));
                    assertNull(owner.get());
                }
                assertEquals(expected, observed.get(10, TimeUnit.SECONDS));
            } finally {
                Process process = owner.get();
                if (process != null) process.destroyForcibly();
                executor.shutdownNow();
            }
        }
    }
}
