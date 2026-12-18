package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.core.supervisor.SupervisorHandoff;
import com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorStandbyProtocolTest {
    @TempDir Path temp;

    public static void main(String[] args) throws Exception {
        SupervisorLink link = SupervisorLink.connect();
        byte[] state = link.awaitActivation();
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(state));
        java.util.Arrays.fill(state, (byte) 0);
        Files.writeString(Path.of(args[0]), digest);
        link.ready();
        Thread.sleep(30000);
    }

    private Process start(String main, String token, int port, List<String> args) throws Exception {
        return start(main, token, port, args, null);
    }

    private Process start(String main, String token, int port, List<String> args, Path log) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(SupervisorTest.testClasspath() + java.io.File.pathSeparator + System.getProperty("java.class.path"));
        command.add(main);
        command.addAll(args);
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log == null ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.to(log.toFile()));
        builder.environment().put(SupervisorLink.PORT_ENV, Integer.toString(port));
        builder.environment().put(SupervisorLink.TOKEN_ENV, token);
        builder.environment().put(SupervisorLink.STANDBY_ENV, "3");
        return builder.start();
    }

    @Test void candidateWaitsForAuthenticatedActivationAndReceivesBoundedState() throws Exception {
        String token = "a".repeat(64);
        Path marker = temp.resolve("activated.txt");
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(15000);
            Process child = start(getClass().getName(), token, server.getLocalPort(), List.of(marker.toString()));
            try (var socket = server.accept()) {
                socket.setSoTimeout(10000);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                assertEquals(token, input.readUTF());
                output.writeUTF("WELCOME/1"); output.flush();
                assertEquals("STANDBY/1", input.readUTF());
                assertFalse(Files.exists(marker));
                socket.setSoTimeout(250);
                assertThrows(java.net.SocketTimeoutException.class, input::readUTF);
                socket.setSoTimeout(10000);
                byte[] state = SupervisorHandoff.capture(Map.of());
                output.writeUTF("ACTIVATE/7/3");
                SupervisorHandoffFrames.write(output, 7, 3, state);
                assertEquals("READY/1", input.readUTF());
                assertEquals(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(state)), Files.readString(marker));
                output.writeUTF("PING/5"); output.flush();
                assertEquals("PONG/5", input.readUTF());
            } finally { child.destroyForcibly(); child.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    @Test void mismatchedTransferCannotActivateCandidate() throws Exception {
        String token = "b".repeat(64);
        Path marker = temp.resolve("must-not-activate.txt");
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(15000);
            Process child = start(getClass().getName(), token, server.getLocalPort(), List.of(marker.toString()));
            try (var socket = server.accept()) {
                socket.setSoTimeout(10000);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                assertEquals(token, input.readUTF()); output.writeUTF("WELCOME/1"); output.flush();
                assertEquals("STANDBY/1", input.readUTF());
                output.writeUTF("ACTIVATE/7/3");
                SupervisorHandoffFrames.write(output, 8, 3, SupervisorHandoff.capture(Map.of()));
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertNotEquals(0, child.exitValue());
                assertFalse(Files.exists(marker));
            } finally { child.destroyForcibly(); }
        }
    }

    @Test void realLauncherPreflightDoesNotConnectToDatabaseOrWriteConfiguration() throws Exception {
        String token = "c".repeat(64);
        try (var database = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            database.setSoTimeout(500);
            server.setSoTimeout(15000);
            Path config = temp.resolve("candidate.json");
            String contents = "{\"discord\":{\"token\":\"fake-test-token\"},\"database\":{\"serverUrl\":\"http://127.0.0.1\",\"port\":" + database.getLocalPort() + ",\"authToken\":\"" + "x".repeat(32) + "\"},\"shards\":{\"mode\":\"fixed\",\"totalShards\":1,\"shardIds\":[0]}}";
            Files.writeString(config, contents);
            Path log = temp.resolve("changed-activation.log");
            Process child = start(OpenXrossLauncher.class.getName(), token, server.getLocalPort(), List.of("--mode=bot", "--config", config.toString()), log);
            try (var socket = server.accept()) {
                socket.setSoTimeout(15000);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                assertEquals(token, input.readUTF()); output.writeUTF("WELCOME/1"); output.flush();
                assertEquals("STANDBY/1", input.readUTF());
                assertThrows(java.net.SocketTimeoutException.class, database::accept);
                assertEquals(contents, Files.readString(config));
                output.writeUTF("ACTIVATE/7/4"); output.flush();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertNotEquals(0, child.exitValue());
                assertEquals(contents, Files.readString(config));
                assertThrows(java.net.SocketTimeoutException.class, database::accept);
            } finally { child.destroyForcibly(); }
        }
    }

    @Test void changedConfigurationRejectsActivationBeforeDatabaseConnection() throws Exception {
        String token = "d".repeat(64);
        try (var database = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            database.setSoTimeout(500);
            server.setSoTimeout(15000);
            Path config = temp.resolve("changed.json");
            String contents = "{\"discord\":{\"token\":\"fake-test-token\"},\"database\":{\"serverUrl\":\"http://127.0.0.1\",\"port\":" + database.getLocalPort() + ",\"authToken\":\"" + "x".repeat(32) + "\"},\"shards\":{\"mode\":\"fixed\",\"totalShards\":1,\"shardIds\":[0]}}";
            Files.writeString(config, contents);
            Path log = temp.resolve("changed-configuration.log");
            Process child = start(OpenXrossLauncher.class.getName(), token, server.getLocalPort(), List.of("--mode=bot", "--config", config.toString()), log);
            try (var socket = server.accept()) {
                socket.setSoTimeout(15000);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                assertEquals(token, input.readUTF()); output.writeUTF("WELCOME/1"); output.flush();
                assertEquals("STANDBY/1", input.readUTF());
                String changed = contents.substring(0, contents.length() - 1) + ",\"eeob\":true}";
                Files.writeString(config, changed);
                output.writeUTF("ACTIVATE/7/3");
                SupervisorHandoffFrames.write(output, 7, 3, SupervisorHandoff.capture(Map.of()));
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertNotEquals(0, child.exitValue());
                assertTrue(Files.readString(log).contains("Supervisor candidate configuration changed while in standby"));
                assertEquals(changed, Files.readString(config));
                assertFalse(Files.exists(temp.resolve("eeob")));
                assertThrows(java.net.SocketTimeoutException.class, database::accept);
            } finally { child.destroyForcibly(); }
        }
    }
}
