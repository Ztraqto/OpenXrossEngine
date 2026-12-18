package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames;
import org.junit.jupiter.api.Test;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorHandoffProtocolTest {
    public static void main(String[] args) throws Exception {
        SupervisorLink link = SupervisorLink.connect();
        var engine = new SupervisorHandoffSessionTest.Fake();
        link.ready(() -> true, () -> new SupervisorContext("fake-token", 100, 200, Set.of(3L), 1, List.of(0), false), new SupervisorHandoffSession(engine));
        Thread.sleep(30000);
    }

    @Test void controlConnectionTransfersAndAbortsOneGeneration() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(15000);
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    SupervisorTest.testClasspath() + java.io.File.pathSeparator + System.getProperty("java.class.path"), getClass().getName());
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put(SupervisorLink.PORT_ENV, Integer.toString(server.getLocalPort()));
            builder.environment().put(SupervisorLink.TOKEN_ENV, "a".repeat(64));
            Process child = builder.start();
            try (var socket = server.accept()) {
                socket.setSoTimeout(10000);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                assertEquals("a".repeat(64), input.readUTF());
                output.writeUTF("WELCOME/1"); output.flush();
                assertEquals("READY/2", input.readUTF());
                input.readUTF();
                output.writeUTF("PREPARE/7/3"); output.flush();
                assertEquals("HANDOFF/7/3", input.readUTF());
                assertArrayEquals(new byte[]{1, 2}, new SupervisorHandoffFrames.Receiver(3, 7).read(input));
                output.writeUTF("ABORT/7"); output.flush();
                assertEquals("ABORTED/7", input.readUTF());
                output.writeUTF("PING/5"); output.flush();
                assertTrue(input.readUTF().startsWith("PONG2/5/"));
            } finally {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
