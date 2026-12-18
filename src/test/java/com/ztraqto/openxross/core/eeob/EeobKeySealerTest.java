package com.ztraqto.openxross.core.eeob;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EeobKeySealerTest {

    @TempDir
    Path directory;

    @Test
    void dpapiRoundTripsOnWindows() throws Exception {
        DpapiKeySealer sealer = new DpapiKeySealer();
        assumeTrue(sealer.available(), "DPAPI is only available on Windows");
        EeobKeySealer.Context context = new EeobKeySealer.Context(directory, "00112233445566778899aabbccddeeff");
        byte[] key = EeobCrypto.randomBytes(32);

        sealer.seal(key, context);

        byte[] sealed = Files.readAllBytes(directory.resolve("master.dpapi"));
        assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains(new String(key, StandardCharsets.ISO_8859_1)));
        assertArrayEquals(key, sealer.unseal(context));
        // The entropy binds the blob to its store id.
        assertThrows(EeobException.class, () -> sealer.unseal(
                new EeobKeySealer.Context(directory, "ffeeddccbbaa99887766554433221100")));
        sealer.destroy(context);
        assertFalse(Files.exists(directory.resolve("master.dpapi")));
    }

    @Test
    void externalKeyAcceptsBase64AndRejectsWrongLength() throws Exception {
        byte[] key = EeobCrypto.randomBytes(32);
        Path keyFile = directory.resolve("eeob.key");
        Files.writeString(keyFile, Base64.getEncoder().encodeToString(key) + "\n");
        ExternalKeySealer sealer = new ExternalKeySealer(Map.of(ExternalKeySealer.KEY_FILE_ENVIRONMENT, keyFile.toString()));

        assertTrue(sealer.available());
        assertArrayEquals(key, sealer.suppliedKey().orElseThrow());
        assertArrayEquals(key, sealer.unseal(new EeobKeySealer.Context(directory, "00")));

        Files.writeString(keyFile, Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(EeobException.class, sealer::suppliedKey);
    }

    @Test
    void externalKeyFromSystemdCredentialsDirectory() throws Exception {
        byte[] key = EeobCrypto.randomBytes(32);
        Files.write(directory.resolve(ExternalKeySealer.SYSTEMD_CREDENTIAL), key);
        ExternalKeySealer sealer = new ExternalKeySealer(Map.of("CREDENTIALS_DIRECTORY", directory.toString()));

        assertArrayEquals(key, sealer.suppliedKey().orElseThrow());
    }

    @Test
    void unconfiguredExternalKeyIsUnavailable() {
        assertFalse(new ExternalKeySealer(Map.of()).available());
    }

    @Test
    void homeKeyFileLivesOutsideTheStore() throws Exception {
        Path profile = directory.resolve("profile");
        Map<String, String> environment = Map.of("XDG_CONFIG_HOME", profile.toString(), "LOCALAPPDATA", profile.toString());
        LocalFileKeySealer sealer = LocalFileKeySealer.home(environment);
        Path store = Files.createDirectories(directory.resolve("engine/eeob"));
        EeobKeySealer.Context context = new EeobKeySealer.Context(store, "0123456789abcdef0123456789abcdef");
        byte[] key = EeobCrypto.randomBytes(32);

        sealer.seal(key, context);

        try (var files = Files.walk(store)) {
            assertEquals(0, files.filter(Files::isRegularFile).count());
        }
        assertArrayEquals(key, sealer.unseal(context));
    }

    @Test
    void forcedSealerMustExistAndBeAvailable() {
        EeobKeySealer external = new ExternalKeySealer(Map.of());
        assertThrows(EeobException.class, () -> EeobSealers.of(List.of(external),
                Map.of(EeobSealers.OVERRIDE_ENVIRONMENT, "external")).provisioningOrder());
        assertThrows(EeobException.class, () -> EeobSealers.of(List.of(external),
                Map.of(EeobSealers.OVERRIDE_ENVIRONMENT, "nope")).provisioningOrder());
    }

    @Test
    void externalKeyWinsWhenConfigured() throws Exception {
        Path keyFile = directory.resolve("k");
        Files.write(keyFile, EeobCrypto.randomBytes(32));
        EeobKeySealer external = new ExternalKeySealer(Map.of(ExternalKeySealer.KEY_FILE_ENVIRONMENT, keyFile.toString()));
        EeobKeySealer store = LocalFileKeySealer.store();

        List<EeobKeySealer> order = EeobSealers.of(List.of(external, store), Map.of()).provisioningOrder();

        assertEquals("external", order.get(0).id());
    }
}
