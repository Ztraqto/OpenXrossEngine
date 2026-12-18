package com.ztraqto.openxross.core.eeob;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Linux {@code systemd-creds} bound to the TPM2 chip. The sealed file cannot be
 * decrypted on another machine. Requires read/write access to {@code /dev/tpmrm0}
 * (usually membership of the {@code tss} group).
 *
 * <p>The key travels only over the child process stdin/stdout; it is never passed
 * on the command line or through the environment.</p>
 */
final class SystemdCredsKeySealer implements EeobKeySealer {
    static final String ID = "systemd-tpm2";
    private static final String FILE_NAME = "master.cred";
    private static final String CREDENTIAL_NAME = "oxe-eeob-master";
    private static final Path TPM_DEVICE = Path.of("/dev/tpmrm0");
    private static final long TIMEOUT_SECONDS = 30;
    private static final int MAX_CREDENTIAL_BYTES = 64 * 1024;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String protection() {
        return "systemd-creds with TPM2 (this machine)";
    }

    @Override
    public boolean available() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) return false;
        if (!Files.isReadable(TPM_DEVICE) || !Files.isWritable(TPM_DEVICE)) return false;
        return executable() != null;
    }

    @Override
    public void seal(byte[] masterKey, Context context) throws IOException {
        Path target = context.storeDirectory().resolve(FILE_NAME);
        byte[] sealed = run(List.of(executable(), "encrypt", "--with-key=tpm2", "--name=" + CREDENTIAL_NAME, "-", "-"), masterKey);
        EeobPaths.writeAtomically(target, sealed);
    }

    @Override
    public byte[] unseal(Context context) throws IOException {
        Path source = context.storeDirectory().resolve(FILE_NAME);
        if (!Files.isRegularFile(source)) throw new EeobException("EEOB systemd-creds key file is missing.");
        String executable = executable();
        if (executable == null) throw new EeobException("systemd-creds is not installed; the EEOB key cannot be unsealed.");
        return run(List.of(executable, "decrypt", "--name=" + CREDENTIAL_NAME, "-", "-"),
                EeobPaths.readLimited(source, MAX_CREDENTIAL_BYTES));
    }

    @Override
    public void destroy(Context context) throws IOException {
        EeobPaths.secureDelete(context.storeDirectory().resolve(FILE_NAME));
    }

    private static String executable() {
        for (String candidate : List.of("/usr/bin/systemd-creds", "/bin/systemd-creds")) {
            if (Files.isExecutable(Path.of(candidate))) return candidate;
        }
        return null;
    }

    private static byte[] run(List<String> command, byte[] input) throws EeobException {
        return run(command, input, TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
    }

    static byte[] run(List<String> command, byte[] input, long timeoutMillis) throws EeobException {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException exception) {
            throw new EeobException("systemd-creds could not be started.", exception);
        }
        try {
            // Neither pipe may block the thread enforcing the shared deadline.
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            FutureTask<byte[]> reader = startIo(() -> {
                try (InputStream stdout = process.getInputStream()) {
                    return stdout.readNBytes(MAX_CREDENTIAL_BYTES + 1);
                }
            });
            FutureTask<Void> writer = startIo(() -> {
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(input);
                }
                return null;
            });
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            if (process.exitValue() != 0) {
                throw new EeobException("systemd-creds exited with status " + process.exitValue() + ".");
            }
            writer.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            byte[] output = reader.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (output.length == 0 || output.length > MAX_CREDENTIAL_BYTES) {
                throw new EeobException("systemd-creds returned an invalid credential size.");
            }
            return output;
        } catch (TimeoutException exception) {
            throw new EeobException("systemd-creds timed out.");
        } catch (ExecutionException exception) {
            throw new EeobException("systemd-creds I/O failed.", exception.getCause());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EeobException("Interrupted while waiting for systemd-creds.", exception);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static <T> FutureTask<T> startIo(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread thread = new Thread(task, "OpenXross-EEOB-systemd-creds");
        thread.setDaemon(true);
        thread.start();
        return task;
    }
}
