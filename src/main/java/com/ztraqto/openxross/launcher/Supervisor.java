package com.ztraqto.openxross.launcher;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Separate process that starts and watches an Engine child. */
final class Supervisor {
    private static final long START_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(20);
    private static final long WINDOW_MILLIS = TimeUnit.MINUTES.toMillis(10);
    private static final int[] RETRY_SECONDS = {5, 30, 120};
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicReference<Process> child = new AtomicReference<>();
    private final AtomicReference<Process> candidate = new AtomicReference<>();
    private final AtomicReference<Thread> controlThread = new AtomicReference<>();
    private final String childMain;
    private final String childClasspath;
    private final int[] retrySeconds;
    private final int probeMillis;
    private final int responseMillis;
    private final int maximumMisses;
    private final List<String> vmArguments;
    private final SupervisorGenerationStore generations;
    private final boolean previous;
    private SupervisorGenerationStore.Generation generation;
    private String launchClasspath;
    private final AtomicReference<SupervisorContext> lastContext = new AtomicReference<>();
    private final java.util.concurrent.BlockingQueue<SupervisorRecoveryConsole.Action> recoveryActions = new java.util.concurrent.ArrayBlockingQueue<>(1);
    private final RecoveryFactory recoveryFactory;
    private final int reloadGraceMillis;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    Supervisor() {
        this(false);
    }

    Supervisor(boolean previous) {
        this(OpenXrossLauncher.class.getName(), System.getProperty("java.class.path"), RETRY_SECONDS, 5000, 2000, 3,
                new SupervisorGenerationStore(dataDirectory()), previous);
    }

    private static Path dataDirectory() {
        String configured = System.getenv("XROSS_SUPERVISOR_DATA_DIR");
        return Path.of(configured == null || configured.isBlank() ? "data/supervisor" : configured);
    }

    Supervisor(String childMain, String childClasspath, int[] retrySeconds) {
        this(childMain, childClasspath, retrySeconds, 5000, 2000, 3);
    }

    Supervisor(String childMain, String childClasspath, int[] retrySeconds, int probeMillis, int responseMillis, int maximumMisses) {
        this(childMain, childClasspath, retrySeconds, probeMillis, responseMillis, maximumMisses, null, false);
    }

    Supervisor(String childMain, String childClasspath, int[] retrySeconds, int probeMillis, int responseMillis, int maximumMisses,
                     SupervisorGenerationStore generations, boolean previous) {
        this(childMain, childClasspath, retrySeconds, probeMillis, responseMillis, maximumMisses, generations, previous, SupervisorRecoveryConsole::new);
    }

    Supervisor(String childMain, String childClasspath, int[] retrySeconds, int probeMillis, int responseMillis, int maximumMisses,
                     SupervisorGenerationStore generations, boolean previous, RecoveryFactory recoveryFactory) {
        this(childMain, childClasspath, retrySeconds, probeMillis, responseMillis, maximumMisses, generations, previous, recoveryFactory, 30000);
    }

    Supervisor(String childMain, String childClasspath, int[] retrySeconds, int probeMillis, int responseMillis, int maximumMisses,
               SupervisorGenerationStore generations, boolean previous, RecoveryFactory recoveryFactory, int reloadGraceMillis) {
        this.childMain = childMain;
        this.childClasspath = childClasspath;
        this.retrySeconds = retrySeconds.clone();
        this.probeMillis = probeMillis;
        this.responseMillis = responseMillis;
        this.maximumMisses = maximumMisses;
        this.vmArguments = childMain.equals(OpenXrossLauncher.class.getName()) ? inheritedVmArguments() : List.of();
        this.generations = generations;
        this.previous = previous;
        this.recoveryFactory = recoveryFactory;
        this.reloadGraceMillis = reloadGraceMillis;
    }

    @FunctionalInterface interface RecoveryFactory {
        SupervisorRecovery create(SupervisorContext context, java.util.function.Predicate<SupervisorRecoveryConsole.Action> actions);
    }

    int run(List<String> arguments) throws Exception {
        Thread hook = new Thread(this::stop, "Supervisor-Shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        List<Long> crashes = new ArrayList<>();
        SupervisorGenerationStore.Lease lease = null;
        try {
            if (generations != null) lease = generations.lock();
            if (generations != null) {
                generations.recoverOrphan();
                generation = previous ? generations.previousReady() : generations.create(childClasspath);
                launchClasspath = generation.classpath();
                System.out.println("Supervisor: using Engine generation " + generation.number() + ".");
            } else {
                launchClasspath = childClasspath;
            }
            while (!stopping.get()) {
                if (generation != null) launchClasspath = generations.verify(generation).classpath();
                Outcome outcome = launch(arguments);
                if (stopping.get()) return 0;
                if (!outcome.ready()) {
                    System.err.println("Supervisor: Engine failed before it became ready (exit " + outcome.exitCode() + ").");
                    SupervisorContext context = lastContext.get();
                    if (context == null || !recover(context, -1)) return stopping.get() ? 0 : 1;
                    continue;
                }
                long now = System.currentTimeMillis();
                crashes.removeIf(time -> now - time > WINDOW_MILLIS);
                crashes.add(now);
                boolean automatic = crashes.size() <= retrySeconds.length;
                if (!automatic) {
                    System.err.println("Supervisor: restart limit reached; operator intervention is required.");
                }
                int delay = automatic ? retrySeconds[crashes.size() - 1] : -1;
                if (automatic) System.err.println("Supervisor: Engine exited unexpectedly (exit " + outcome.exitCode() + "); restarting in " + delay + " seconds.");
                SupervisorContext context = lastContext.get();
                if (context == null) {
                    if (!automatic) return 1;
                    Thread.sleep(TimeUnit.SECONDS.toMillis(delay));
                } else if (!recover(context, delay)) {
                    return stopping.get() ? 0 : 1;
                }
            }
            return 0;
        } finally {
            stop();
            try {
                Process remaining = child.get();
                try {
                    if (lease != null && remaining != null && !remaining.isAlive()) generations.clearProcess();
                } finally {
                    if (lease != null) lease.close();
                }
            } finally {
                try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) { }
            }
        }
    }

    private boolean recover(SupervisorContext context, int delaySeconds) throws Exception {
        recoveryActions.clear();
        try (SupervisorRecovery recovery = recoveryFactory.create(context, recoveryActions::offer)) {
            boolean canControl = recovery.start();
            if (stopping.get()) return false;
            if (delaySeconds < 0 && !canControl) return false;
            boolean halted = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(delaySeconds, 0));
            while (!stopping.get()) {
                SupervisorRecoveryConsole.Action action;
                if (delaySeconds >= 0 && !halted) {
                    long remaining = Math.max(0, deadline - System.nanoTime());
                    action = recoveryActions.poll(remaining, TimeUnit.NANOSECONDS);
                    if (action == null) return true;
                } else {
                    action = recoveryActions.take();
                }
                switch (action) {
                    case RESTART -> { return true; }
                    case PREVIOUS -> {
                        try {
                            if (generations == null || generation == null) throw new IOException("No generation store is available");
                            generation = generations.previousReadyBefore(generation.number());
                            launchClasspath = generation.classpath();
                            System.out.println("Supervisor: recovery selected Engine generation " + generation.number() + ".");
                            return true;
                        } catch (IOException unavailable) {
                            System.err.println("Supervisor: previous ready generation is unavailable.");
                            recovery.notice("No previous ready generation is available. Engine remains stopped.");
                            halted = true;
                            recovery.setHalted(true);
                        }
                    }
                    case HALT -> {
                        if (!canControl) return false;
                        halted = true;
                        recovery.setHalted(true);
                    }
                    case SHUTDOWN -> { stopping.set(true); return false; }
                }
            }
            return false;
        }
    }

    private Outcome launch(List<String> arguments) throws Exception {
        lastContext.set(null);
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        String token = HexFormat.of().formatHex(secret);
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(1000);
            List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.addAll(vmArguments);
            command.add("-cp");
            command.add(launchClasspath);
            command.add(childMain);
            command.addAll(arguments);
            ProcessBuilder builder = new ProcessBuilder(command).inheritIO();
            builder.environment().put(SupervisorLink.PORT_ENV, Integer.toString(server.getLocalPort()));
            builder.environment().put(SupervisorLink.TOKEN_ENV, token);
            Process process = builder.start();
            child.set(process);
            if (generations != null) generations.recordProcess(process);
            AtomicBoolean ready = new AtomicBoolean();
            Thread control = new Thread(() -> watchControl(server, process, token, ready, arguments), "Supervisor-Control");
            control.setDaemon(true);
            controlThread.set(control);
            control.start();
            Process current = process;
            int exitCode;
            while (true) {
                exitCode = current.waitFor();
                control.join(TimeUnit.MINUTES.toMillis(3));
                if (control.isAlive()) throw new IOException("Supervisor control did not stop after Engine exit");
                Process next = child.get();
                if (next == null || next == current) break;
                current = next;
                control = controlThread.get();
            }
            server.close();
            if (generations != null) generations.clearProcess();
            child.compareAndSet(current, null);
            return new Outcome(ready.get(), exitCode);
        }
    }

    private void watchControl(ServerSocket server, Process process, String token, AtomicBoolean ready, List<String> arguments) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(START_TIMEOUT_MILLIS);
        try {
            while (!stopping.get() && System.nanoTime() < deadline) {
                Socket socket;
                try { socket = server.accept(); } catch (SocketTimeoutException timeout) {
                    if (!process.isAlive()) break;
                    continue;
                }
                try (socket) {
                    socket.setSoTimeout(5000);
                    DataInputStream input = new DataInputStream(socket.getInputStream());
                    String supplied = input.readUTF();
                    if (!MessageDigest.isEqual(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII), supplied.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) continue;
                    DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                    output.writeUTF("WELCOME/1");
                    output.flush();
                    socket.setSoTimeout((int) START_TIMEOUT_MILLIS);
                    String hello = input.readUTF();
                    boolean hasContext = "READY/2".equals(hello);
                    if (!hasContext && !"READY/1".equals(hello)) break;
                    SupervisorContext initialContext = hasContext ? JSON.readValue(input.readUTF(), SupervisorContext.class) : null;
                    if (generation != null) generations.markReady(generation);
                    if (hasContext) lastContext.set(initialContext);
                    ready.set(true);
                    watchActive(socket, input, output, process, hasContext, arguments);
                    break;
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        if (process.isAlive() && !stopping.get()) {
            System.err.println("Supervisor: Engine control connection lost or startup timed out.");
            process.destroy();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }

    private void watchActive(Socket socket, DataInputStream input, DataOutputStream output, Process process,
                             boolean hasContext, List<String> arguments) throws IOException, InterruptedException {
        int missed = 0;
        long sequence = 0;
        while (process.isAlive() && !stopping.get()) {
            Thread.sleep(probeMillis);
            if (!process.isAlive() || stopping.get()) break;
            output.writeUTF("PING/" + ++sequence);
            output.flush();
            socket.setSoTimeout(responseMillis);
            try {
                String answer = input.readUTF();
                String contextPrefix = "PONG2/" + sequence + "/";
                String reloadPrefix = "PONG3/" + sequence + "/";
                if (hasContext && (answer.startsWith(contextPrefix) || answer.startsWith(reloadPrefix))) {
                    boolean reload = answer.startsWith(reloadPrefix);
                    lastContext.set(JSON.readValue(answer.substring((reload ? reloadPrefix : contextPrefix).length()), SupervisorContext.class));
                    missed = 0;
                    if (reload && (generations == null || generation == null)) {
                        output.writeUTF("RELOAD-FAILED/1"); output.flush();
                        socket.setSoTimeout(responseMillis);
                        if (!"RELOAD-FAILED-ACK/1".equals(input.readUTF())) throw new IOException("Engine did not acknowledge reload failure");
                    } else if (reload) {
                        try {
                            var switcher = new SupervisorSwitch(generations, childClasspath, childMain, vmArguments, arguments, processCandidate -> {
                                candidate.set(processCandidate);
                                if (processCandidate != null && stopping.get()) processCandidate.destroyForcibly();
                            }, reloadGraceMillis);
                            var next = switcher.execute(socket, input, output);
                            adopt(next, process, arguments);
                            return;
                        } catch (SupervisorSwitch.Rejected rejected) {
                            System.err.println("Supervisor: reload aborted: " + rejected.getCause());
                            output.writeUTF("RELOAD-FAILED/1"); output.flush();
                            socket.setSoTimeout(responseMillis);
                            if (!"RELOAD-FAILED-ACK/1".equals(input.readUTF())) throw new IOException("Engine did not acknowledge reload failure");
                        } catch (InterruptedException interrupted) {
                            throw interrupted;
                        } catch (Exception failure) {
                            throw new IOException("Supervisor reload failed unsafely", failure);
                        }
                    }
                } else if (!hasContext && ("PONG/" + sequence).equals(answer)) missed = 0;
                else missed++;
            } catch (SocketTimeoutException timeout) {
                missed++;
            }
            if (missed >= maximumMisses) break;
        }
    }

    private void adopt(SupervisorSwitch.Candidate next, Process previous, List<String> arguments) throws Exception {
        try {
            if (stopping.get()) throw new IOException("Supervisor is stopping");
            if (!previous.waitFor(10, TimeUnit.SECONDS)) {
                previous.destroy();
                if (!previous.waitFor(30, TimeUnit.SECONDS)) {
                    previous.destroyForcibly();
                    if (!previous.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Previous Engine did not stop");
                }
            }
            if (!next.process().isAlive() || stopping.get()) throw new IOException("Candidate stopped before adoption");
            generations.recordProcess(next.process());
            generations.markReady(next.generation());
            generations.clearCandidate();
            generation = next.generation();
            launchClasspath = generation.classpath();
            lastContext.set(next.context());
            child.set(next.process());
            Thread control = new Thread(() -> watchAdopted(next, arguments), "Supervisor-Control-" + generation.number());
            control.setDaemon(true);
            controlThread.set(control);
            candidate.compareAndSet(next.process(), null);
            control.start();
            System.out.println("Supervisor: switched to Engine generation " + generation.number() + ".");
        } catch (Exception failure) {
            try { next.socket().close(); } catch (IOException ignored) { }
            next.process().destroyForcibly();
            if (next.process().waitFor(10, TimeUnit.SECONDS)) {
                generations.clearCandidate();
                candidate.compareAndSet(next.process(), null);
            }
            throw failure;
        }
    }

    private void watchAdopted(SupervisorSwitch.Candidate next, List<String> arguments) {
        try (Socket socket = next.socket()) {
            watchActive(socket, next.input(), next.output(), next.process(), true, arguments);
        } catch (IOException ignored) {
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (next.process().isAlive() && !stopping.get()) {
                next.process().destroy();
                try {
                    if (!next.process().waitFor(30, TimeUnit.SECONDS)) next.process().destroyForcibly();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    next.process().destroyForcibly();
                }
            }
        }
    }

    void stop() {
        stopping.set(true);
        recoveryActions.offer(SupervisorRecoveryConsole.Action.SHUTDOWN);
        Process standby = candidate.get();
        if (standby != null && standby.isAlive()) {
            standby.destroyForcibly();
            try { standby.waitFor(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        Process process = child.get();
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private record Outcome(boolean ready, int exitCode) { }

    private static List<String> inheritedVmArguments() {
        return java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(argument -> !argument.startsWith("-agentlib:") && !argument.startsWith("-agentpath:") &&
                        !argument.startsWith("-javaagent:") && !argument.startsWith("-Xrun") &&
                        !argument.startsWith("-Djava.class.path="))
                .toList();
    }
}
