package com.ztraqto.openxross.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SupervisorTest {
    @TempDir Path temp;

    public static void main(String[] args) throws Exception {
        Path marker = Path.of(args[0]);
        Files.writeString(marker, "start\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        if (args[1].equals("hung")) {
            try (var socket = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), Integer.parseInt(System.getenv(SupervisorLink.PORT_ENV)))) {
                var output = new java.io.DataOutputStream(socket.getOutputStream());
                output.writeUTF(System.getenv(SupervisorLink.TOKEN_ENV));
                output.writeUTF("READY/1");
                output.flush();
                Thread.sleep(30000);
            }
            return;
        }
        SupervisorLink link = SupervisorLink.connect();
        if (args[1].equals("ready2")) {
            link.ready(() -> true, () -> new SupervisorContext("fake-token", 100, 200, java.util.Set.of(3L), 1, List.of(0), false));
            Thread.sleep(300);
            return;
        }
        if (args[1].equals("tamper")) {
            link.ready();
            String first = System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))[0];
            Files.writeString(Path.of(first).resolve("com/ztraqto/openxross/launcher/SupervisorLink.class"), "changed");
            Thread.sleep(300);
            return;
        }
        if (args[1].equals("ready") || args[1].equals("hold")) {
            link.ready();
            Thread.sleep(args[1].equals("hold") ? 30000 : 300);
        }
    }

    private Supervisor supervisor() throws Exception {
        return new Supervisor(getClass().getName(), testClasspath(), new int[]{0});
    }

    static String testClasspath() throws Exception {
        return String.join(java.io.File.pathSeparator, List.of(
                location(SupervisorLink.class), location(SupervisorTest.class),
                location(com.fasterxml.jackson.databind.ObjectMapper.class),
                location(com.fasterxml.jackson.core.JsonFactory.class),
                location(com.fasterxml.jackson.annotation.JsonProperty.class),
                location(net.dv8tion.jda.api.JDA.class), location(org.slf4j.Logger.class),
                location(ch.qos.logback.classic.LoggerContext.class), location(ch.qos.logback.core.Context.class)));
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    @Test void startupFailureDoesNotRestart() throws Exception {
        Path marker = temp.resolve("startup.txt");
        assertEquals(1, supervisor().run(List.of(marker.toString(), "fail")));
        assertEquals(1, Files.readAllLines(marker).size());
    }

    @Test void unexpectedExitAfterReadyRestartsAndHonorsLimit() throws Exception {
        Path marker = temp.resolve("ready.txt");
        assertEquals(1, supervisor().run(List.of(marker.toString(), "ready")));
        assertEquals(2, Files.readAllLines(marker).size());
    }

    @Test void childStopsWhenParentConnectionCloses() throws Exception {
        try (var server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", testClasspath(), getClass().getName(), temp.resolve("hold.txt").toString(), "hold");
            builder.environment().put(SupervisorLink.PORT_ENV, Integer.toString(server.getLocalPort()));
            builder.environment().put(SupervisorLink.TOKEN_ENV, "a".repeat(64));
            Process child = builder.start();
            try {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var input = new java.io.DataInputStream(socket.getInputStream());
                    assertEquals("a".repeat(64), input.readUTF());
                    socket.setSoTimeout(250);
                    org.junit.jupiter.api.Assertions.assertThrows(java.net.SocketTimeoutException.class, input::readUTF);
                    socket.setSoTimeout(5000);
                    var output = new java.io.DataOutputStream(socket.getOutputStream());
                    output.writeUTF("WELCOME/1");
                    output.flush();
                    assertEquals("READY/1", input.readUTF());
                    output.writeUTF("PING/42");
                    output.flush();
                    assertEquals("PONG/42", input.readUTF());
                }
                org.junit.jupiter.api.Assertions.assertTrue(child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(1, child.exitValue());
            } finally {
                child.destroyForcibly();
            }
        }
    }

    @Test void unresponsiveChildIsStoppedAndRestarted() throws Exception {
        Supervisor fast = new Supervisor(getClass().getName(), testClasspath(), new int[]{0}, 50, 100, 2);
        Path marker = temp.resolve("hung.txt");
        assertEquals(1, fast.run(List.of(marker.toString(), "hung")));
        assertEquals(2, Files.readAllLines(marker).size());
    }

    @Test void recoveryHaltResumeAndShutdownControlTheSupervisor() throws Exception {
        var recoveries = new java.util.concurrent.atomic.AtomicInteger();
        var closes = new java.util.concurrent.atomic.AtomicInteger();
        var halted = new java.util.concurrent.atomic.AtomicInteger();
        Supervisor.RecoveryFactory factory = (context, actions) -> new SupervisorRecovery() {
            private int number;
            @Override public boolean start() {
                number = recoveries.incrementAndGet();
                actions.test(number == 1 ? SupervisorRecoveryConsole.Action.HALT : SupervisorRecoveryConsole.Action.SHUTDOWN);
                return true;
            }
            @Override public void setHalted(boolean value) {
                if (value) { halted.incrementAndGet(); actions.test(SupervisorRecoveryConsole.Action.RESTART); }
            }
            @Override public void close() { closes.incrementAndGet(); }
        };
        Supervisor supervisor = new Supervisor(getClass().getName(), testClasspath(),
                new int[]{0}, 50, 100, 2, null, false, factory);
        Path marker = temp.resolve("recovery.txt");
        assertEquals(0, supervisor.run(List.of(marker.toString(), "ready2")));
        assertEquals(2, Files.readAllLines(marker).size());
        assertEquals(2, recoveries.get());
        assertEquals(2, closes.get());
        assertEquals(1, halted.get());
    }

    @Test void childCrashFlowsThroughHttpReportAndRecoveryBeforeRestart() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var report = new java.util.concurrent.atomic.AtomicReference<String>();
        var reports = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/api/oauth2/applications/@me", exchange -> {
            byte[] bytes = "{\"owner\":{\"id\":\"3\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.createContext("/api/channels/100/messages", exchange -> {
            if (exchange.getRequestMethod().equals("POST")) {
                report.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                reports.incrementAndGet();
            }
            byte[] bytes = "{\"id\":\"222\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var recoveries = new java.util.concurrent.atomic.AtomicInteger();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Supervisor.RecoveryFactory factory = (context, actions) -> {
            int number = recoveries.incrementAndGet();
            if (number > 1) assertEquals(number - 1, closed.get());
            var console = new SupervisorRecoveryConsole(context, actions, java.net.http.HttpClient.newHttpClient(),
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/"),
                    (ctx, listener) -> { listener.markReady(0); return () -> closed.incrementAndGet(); });
            return new SupervisorRecovery() {
                @Override public boolean start() {
                    boolean available = console.start();
                    try {
                        var buttons = mapper.readTree(report.get()).path("components").get(0).path("components");
                        String id = buttons.get(number == 1 ? 0 : 3).path("custom_id").asText();
                        var action = console.authorizedAction(id, 100, 222, 3);
                        org.junit.jupiter.api.Assertions.assertNotNull(action);
                        actions.test(action);
                    } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                    return available;
                }
                @Override public void setHalted(boolean value) { console.setHalted(value); }
                @Override public void close() { console.close(); }
            };
        };
        try {
            Supervisor supervisor = new Supervisor(getClass().getName(), testClasspath(), new int[]{0}, 50, 100, 2, null, false, factory);
            Path marker = temp.resolve("http-recovery.txt");
            assertEquals(0, supervisor.run(List.of(marker.toString(), "ready2")));
            assertEquals(2, Files.readAllLines(marker).size());
            assertEquals(2, reports.get());
            assertEquals(2, closed.get());
            org.junit.jupiter.api.Assertions.assertFalse(report.get().contains("fake-token"));
        } finally { server.stop(0); }
    }
}
