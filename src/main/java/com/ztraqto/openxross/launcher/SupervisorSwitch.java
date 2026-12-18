package com.ztraqto.openxross.launcher;

import com.ztraqto.openxross.core.supervisor.SupervisorHandoffFrames;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Coordinates a single standby candidate while the existing Engine remains under control. */
final class SupervisorSwitch {
    static final class Rejected extends Exception {
        Rejected(Throwable cause) { super("Supervisor switch was safely aborted", cause); }
    }
    record Candidate(Process process, Socket socket, DataInputStream input, DataOutputStream output,
                     SupervisorGenerationStore.Generation generation, SupervisorContext context) { }
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final SupervisorGenerationStore generations;
    private final String classpath;
    private final String childMain;
    private final List<String> vmArguments;
    private final List<String> arguments;
    private final Consumer<Process> candidateOwner;
    private final int graceMillis;

    SupervisorSwitch(SupervisorGenerationStore generations, String classpath, String childMain, List<String> vmArguments,
                     List<String> arguments, Consumer<Process> candidateOwner, int graceMillis) {
        this.generations = generations;
        this.classpath = classpath;
        this.childMain = childMain;
        this.vmArguments = List.copyOf(vmArguments);
        this.arguments = List.copyOf(arguments);
        this.candidateOwner = candidateOwner;
        this.graceMillis = graceMillis;
    }

    Candidate execute(Socket oldSocket, DataInputStream oldInput, DataOutputStream oldOutput) throws Exception {
        SupervisorGenerationStore.Generation generation;
        try { generation = generations.create(classpath); }
        catch (IOException | RuntimeException failure) { throw new Rejected(failure); }
        long transfer = new SecureRandom().nextLong(Long.MAX_VALUE - 1) + 1;
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        String token = HexFormat.of().formatHex(secret);
        java.util.Arrays.fill(secret, (byte) 0);
        Process candidate = null;
        Socket candidateSocket = null;
        byte[] state = null;
        boolean prepared = false;
        boolean committing = false;
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(60000);
            List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.addAll(vmArguments);
            command.add("-cp"); command.add(generation.classpath());
            command.add(childMain); command.addAll(arguments);
            ProcessBuilder builder = new ProcessBuilder(command).inheritIO();
            builder.environment().put(SupervisorLink.PORT_ENV, Integer.toString(server.getLocalPort()));
            builder.environment().put(SupervisorLink.TOKEN_ENV, token);
            builder.environment().put(SupervisorLink.STANDBY_ENV, Long.toString(generation.number()));
            candidate = builder.start();
            candidateOwner.accept(candidate);
            generations.recordCandidate(candidate);
            candidateSocket = server.accept();
            candidateSocket.setSoTimeout(60000);
            DataInputStream input = new DataInputStream(candidateSocket.getInputStream());
            DataOutputStream output = new DataOutputStream(candidateSocket.getOutputStream());
            if (!MessageDigest.isEqual(token.getBytes(StandardCharsets.US_ASCII), input.readUTF().getBytes(StandardCharsets.US_ASCII))) throw new IOException("Candidate authentication failed");
            output.writeUTF("WELCOME/1"); output.flush();
            if (!"STANDBY/1".equals(input.readUTF())) throw new IOException("Candidate did not enter standby");

            oldSocket.setSoTimeout(120000);
            oldOutput.writeUTF("PREPARE/" + transfer + "/" + generation.number()); oldOutput.flush();
            prepared = true;
            String response = oldInput.readUTF();
            if (("REJECTED/" + transfer).equals(response)) { prepared = false; throw new IOException("Engine rejected the handoff"); }
            if (!("HANDOFF/" + transfer + "/" + generation.number()).equals(response)) throw new IOException("Unexpected handoff response");
            state = new SupervisorHandoffFrames.Receiver(generation.number(), transfer).read(oldInput);
            output.writeUTF("ACTIVATE/" + transfer + "/" + generation.number());
            SupervisorHandoffFrames.write(output, transfer, generation.number(), state);
            candidateSocket.setSoTimeout((int) TimeUnit.MINUTES.toMillis(20));
            String ready = input.readUTF();
            if (!"READY/2".equals(ready)) throw new IOException("Candidate did not become ready");
            SupervisorContext context = JSON.readValue(input.readUTF(), SupervisorContext.class);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis);
            long sequence = 0;
            while (System.nanoTime() < deadline) {
                if (!candidate.isAlive()) throw new IOException("Candidate exited during grace period");
                candidateSocket.setSoTimeout(5000);
                output.writeUTF("PING/" + ++sequence); output.flush();
                String pong = input.readUTF();
                String prefix = "PONG2/" + sequence + "/";
                String reloadPrefix = "PONG3/" + sequence + "/";
                if (pong.startsWith(reloadPrefix)) prefix = reloadPrefix;
                else if (!pong.startsWith(prefix)) throw new IOException("Candidate health check failed");
                context = JSON.readValue(pong.substring(prefix.length()), SupervisorContext.class);
                if (prefix.equals(reloadPrefix)) {
                    output.writeUTF("RELOAD-FAILED/1"); output.flush();
                    if (!"RELOAD-FAILED-ACK/1".equals(input.readUTF())) throw new IOException("Candidate did not acknowledge deferred reload rejection");
                    System.err.println("Supervisor: another reload cannot start during the grace period.");
                }
                oldSocket.setSoTimeout(5000);
                oldOutput.writeUTF("PING/" + sequence); oldOutput.flush();
                String oldPong = oldInput.readUTF();
                if (!oldPong.startsWith("PONG2/" + sequence + "/") && !oldPong.startsWith("PONG3/" + sequence + "/")) throw new IOException("Previous Engine health check failed");
                long remaining = deadline - System.nanoTime();
                if (remaining > 0) TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.SECONDS.toNanos(5)));
            }
            if (!candidate.isAlive()) throw new IOException("Candidate exited during grace period");
            oldSocket.setSoTimeout(120000);
            committing = true;
            oldOutput.writeUTF("COMMIT/" + transfer); oldOutput.flush();
            if (!("COMMITTED/" + transfer).equals(oldInput.readUTF())) throw new IOException("Engine did not commit handoff");
            return new Candidate(candidate, candidateSocket, input, output, generation, context);
        } catch (Exception failure) {
            if (candidateSocket != null) try { candidateSocket.close(); } catch (IOException ignored) { }
            if (candidate != null && candidate.isAlive()) {
                candidate.destroyForcibly();
                if (!candidate.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Candidate could not be stopped", failure);
            }
            if (candidate != null) generations.clearCandidate();
            candidateOwner.accept(null);
            if (committing) throw new IOException("Engine handoff commit outcome is uncertain", failure);
            if (prepared) {
                try {
                    oldSocket.setSoTimeout(120000);
                    oldOutput.writeUTF("ABORT/" + transfer); oldOutput.flush();
                    if (!("ABORTED/" + transfer).equals(oldInput.readUTF())) throw new IOException("Unexpected abort response");
                } catch (Exception abortFailure) {
                    failure.addSuppressed(abortFailure);
                    throw new IOException("Engine could not resume after handoff failure", failure);
                }
            }
            throw new Rejected(failure);
        } finally {
            if (state != null) java.util.Arrays.fill(state, (byte) 0);
        }
    }
}
