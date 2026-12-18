package com.ztraqto.openxross.core.eeob;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class SystemdCredsKeySealerTest {

    @Test
    void stalledHelperCannotBlockBeforeTheTimeout() throws Exception {
        List<String> command = helper("stall");
        assertTimeout(Duration.ofSeconds(4), () -> {
            var failure = assertThrows(EeobException.class,
                    () -> SystemdCredsKeySealer.run(command, new byte[64 * 1024], 250));
            assertEquals("systemd-creds timed out.", failure.getMessage());
        });
    }

    @Test
    void returnsOnlyTheCompleteBinaryOutput() throws Exception {
        byte[] input = EeobCrypto.randomBytes(64 * 1024);
        assertArrayEquals(input, SystemdCredsKeySealer.run(helper("echo"), input, 10_000));
    }

    @Test
    void reportsExitStatusWithoutExposingHelperDiagnostics() throws Exception {
        List<String> command = helper("failure");
        var failure = assertThrows(EeobException.class, () -> SystemdCredsKeySealer.run(command, new byte[32], 10_000));
        assertEquals("systemd-creds exited with status 7.", failure.getMessage());
    }

    @Test
    void refusesOversizedHelperOutput() throws Exception {
        List<String> command = helper("oversized");
        assertThrows(EeobException.class, () -> SystemdCredsKeySealer.run(command, new byte[32], 10_000));
    }

    private static List<String> helper(String mode) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        Path classes = Path.of(Helper.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return List.of(java, "-cp", classes.toString(), Helper.class.getName(), mode);
    }

    public static class Helper {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "stall" -> Thread.sleep(6_000);
                case "echo" -> {
                    System.err.write(new byte[128 * 1024]);
                    System.in.transferTo(System.out);
                }
                case "oversized" -> {
                    System.in.readAllBytes();
                    System.out.write(new byte[64 * 1024 + 1]);
                }
                case "failure" -> {
                    System.err.println("private diagnostics");
                    System.exit(7);
                }
                default -> throw new AssertionError();
            }
        }
    }
}
