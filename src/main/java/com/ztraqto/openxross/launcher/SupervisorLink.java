package com.ztraqto.openxross.launcher;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Child side of Supervisor's private control connection. */
final class SupervisorLink {
    static final String PORT_ENV = "XROSS_SUPERVISOR_PORT";
    static final String TOKEN_ENV = "XROSS_SUPERVISOR_TOKEN";
    static final String STANDBY_ENV = "XROSS_SUPERVISOR_STANDBY_GENERATION";
    private final Socket socket;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final long standbyGeneration;
    private boolean activationStarted;
    private volatile BooleanSupplier health = () -> true;
    private volatile Supplier<SupervisorContext> context;
    private volatile SupervisorHandoffSession handoff;
    private final java.util.concurrent.atomic.AtomicBoolean reloadRequested = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean reloadInProgress = new java.util.concurrent.atomic.AtomicBoolean();
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private SupervisorLink(Socket socket, long standbyGeneration) throws IOException {
        this.socket = socket;
        this.input = new DataInputStream(socket.getInputStream());
        this.output = new DataOutputStream(socket.getOutputStream());
        this.standbyGeneration = standbyGeneration;
    }

    static SupervisorLink connect() throws IOException {
        String port = System.getenv(PORT_ENV);
        String token = System.getenv(TOKEN_ENV);
        String standby = System.getenv(STANDBY_ENV);
        if (port == null && token == null && standby == null) return null;
        if (port == null || token == null || !token.matches("[0-9a-f]{64}")) throw new IOException("Invalid Supervisor connection information");
        long generation = 0;
        if (standby != null) {
            try { generation = Long.parseLong(standby); }
            catch (NumberFormatException invalid) { throw new IOException("Invalid Supervisor standby generation", invalid); }
            if (generation <= 0) throw new IOException("Invalid Supervisor standby generation");
        }
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(port)), 5000);
        SupervisorLink link = new SupervisorLink(socket, generation);
        link.output.writeUTF(token);
        link.output.flush();
        socket.setSoTimeout(10000);
        if (!"WELCOME/1".equals(link.input.readUTF())) throw new IOException("Supervisor control handshake failed");
        socket.setSoTimeout(0);
        if (generation == 0) link.startMonitor();
        return link;
    }

    boolean isStandby() { return standbyGeneration > 0; }

    /** Receives one authenticated, generation-bound bundle before the candidate starts. */
    synchronized byte[] awaitActivation() throws IOException {
        if (!isStandby()) throw new IllegalStateException("Engine is not a Supervisor standby candidate");
        if (activationStarted) throw new IllegalStateException("Supervisor standby activation was already requested");
        activationStarted = true;
        synchronized (output) { output.writeUTF("STANDBY/1"); output.flush(); }
        socket.setSoTimeout(300000);
        String command = input.readUTF();
        String[] parts = command.split("/", -1);
        if (parts.length != 3 || !"ACTIVATE".equals(parts[0])) throw new IOException("Invalid Supervisor standby activation");
        long transfer;
        long generation;
        try { transfer = Long.parseLong(parts[1]); generation = Long.parseLong(parts[2]); }
        catch (NumberFormatException invalid) { throw new IOException("Invalid Supervisor activation identity", invalid); }
        if (transfer <= 0 || generation != standbyGeneration) throw new IOException("Supervisor activation identity does not match candidate");
        byte[] state = new com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames.Receiver(generation, transfer).read(input);
        try { com.ztraqto.openxross.core.supervisor.SupervisorHandoff.decode(state); }
        catch (IOException | RuntimeException failure) { java.util.Arrays.fill(state, (byte) 0); throw failure; }
        socket.setSoTimeout(0);
        startMonitor();
        return state;
    }

    private void startMonitor() {
        Thread monitor = new Thread(() -> {
            try {
                while (true) {
                    String message = input.readUTF();
                    if ("RELOAD-FAILED/1".equals(message)) {
                        reloadInProgress.set(false);
                        synchronized (output) { output.writeUTF("RELOAD-FAILED-ACK/1"); output.flush(); }
                        continue;
                    }
                    if (message.startsWith("PREPARE/") || message.startsWith("ABORT/") || message.startsWith("COMMIT/")) {
                        if (handleHandoff(message)) return;
                        continue;
                    }
                    if (!message.startsWith("PING/") || !health.getAsBoolean()) break;
                    synchronized (output) {
                        Supplier<SupervisorContext> supplier = context;
                        if (supplier == null) output.writeUTF("PONG/" + message.substring(5));
                        else output.writeUTF((reloadRequested.getAndSet(false) ? "PONG3/" : "PONG2/") + message.substring(5) + "/" + JSON.writeValueAsString(supplier.get()));
                        output.flush();
                    }
                }
            } catch (IOException | RuntimeException ignored) { }
            System.err.println("Supervisor control connection lost; stopping Engine.");
            System.exit(1);
        }, "Supervisor-Parent-Monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    void ready() throws IOException {
        ready(() -> true);
    }

    void ready(BooleanSupplier health) throws IOException {
        this.health = java.util.Objects.requireNonNull(health);
        synchronized (output) {
            output.writeUTF("READY/1");
            output.flush();
        }
    }

    void ready(com.ztraqto.openxross.XrossEngine engine) throws IOException {
        engine.setSupervisorReloadRequest(this::requestReload);
        ready(engine::isRunning, () -> SupervisorContext.capture(engine), new SupervisorHandoffSession(engine));
    }

    boolean requestReload() {
        if (!reloadInProgress.compareAndSet(false, true)) return false;
        reloadRequested.set(true);
        return true;
    }

    void ready(BooleanSupplier health, Supplier<SupervisorContext> context, SupervisorHandoffSession handoff) throws IOException {
        this.handoff = java.util.Objects.requireNonNull(handoff);
        ready(health, context);
    }

    private boolean handleHandoff(String message) throws IOException {
        String[] parts = message.split("/", -1);
        if (handoff == null || parts.length < 2) throw new IOException("Invalid Supervisor handoff command");
        long transfer;
        try { transfer = Long.parseLong(parts[1]); }
        catch (NumberFormatException invalid) { throw new IOException("Invalid Supervisor transfer", invalid); }
        if (transfer <= 0) throw new IOException("Invalid Supervisor transfer");
        try {
            synchronized (output) {
                switch (parts[0]) {
                    case "PREPARE" -> {
                        if (parts.length != 3) throw new IOException("Invalid Supervisor prepare command");
                        long generation;
                        try { generation = Long.parseLong(parts[2]); }
                        catch (NumberFormatException invalid) { throw new IOException("Invalid Supervisor generation", invalid); }
                        if (generation <= 0) throw new IOException("Invalid Supervisor generation");
                        byte[] state = handoff.prepare(transfer);
                        try {
                            output.writeUTF("HANDOFF/" + transfer + "/" + generation);
                            com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames.write(output, transfer, generation, state);
                        } finally { java.util.Arrays.fill(state, (byte) 0); }
                    }
                    case "ABORT" -> {
                        if (parts.length != 2) throw new IOException("Invalid Supervisor abort command");
                        handoff.abort(transfer);
                        output.writeUTF("ABORTED/" + transfer);
                    }
                    case "COMMIT" -> {
                        if (parts.length != 2) throw new IOException("Invalid Supervisor commit command");
                        handoff.commit(transfer);
                        output.writeUTF("COMMITTED/" + transfer);
                        output.flush();
                        return true;
                    }
                    default -> throw new IOException("Unknown Supervisor handoff command");
                }
                output.flush();
            }
        } catch (SupervisorHandoffSession.UnsafeHandoffException failure) {
            throw new IOException("Supervisor handoff is unsafe", failure);
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            System.err.println("Supervisor: Engine rejected the handoff (" + failure.getClass().getSimpleName() + ").");
            synchronized (output) {
                output.writeUTF("REJECTED/" + transfer);
                output.flush();
            }
        }
        return false;
    }

    void ready(BooleanSupplier health, Supplier<SupervisorContext> context) throws IOException {
        this.health = java.util.Objects.requireNonNull(health);
        this.context = java.util.Objects.requireNonNull(context);
        synchronized (output) {
            output.writeUTF("READY/2");
            output.writeUTF(JSON.writeValueAsString(context.get()));
            output.flush();
        }
    }
}
