package com.ztraqto.openxross.core.eeob;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EeobCryptoTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void hkdfMatchesRfc5869TestCase1() {
        byte[] ikm = HEX.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = HEX.parseHex("000102030405060708090a0b0c");
        byte[] info = HEX.parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] expected = HEX.parseHex(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
        assertArrayEquals(expected, EeobCrypto.hkdf(ikm, salt, info, 42));
    }

    @Test
    void hkdfMatchesRfc5869TestCase3() {
        // A.3 has no salt; RFC 5869 defines that as HashLen zero bytes.
        byte[] ikm = HEX.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] expected = HEX.parseHex(
                "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8");
        assertArrayEquals(expected, EeobCrypto.hkdf(ikm, new byte[32], new byte[0], 42));
    }

    @Test
    void blobRoundTripsAndBindsNameGenerationAndStore() throws Exception {
        byte[] key = EeobCrypto.randomBytes(32);
        byte[] store = EeobCrypto.randomBytes(16);
        byte[] plain = "{\"discord\":{\"token\":\"secret-value\"}}".getBytes(StandardCharsets.UTF_8);

        byte[] blob = EeobCrypto.encrypt(key, store, 3, "xross.config.json", plain);

        assertFalse(new String(blob, StandardCharsets.ISO_8859_1).contains("secret-value"));
        assertArrayEquals(plain, EeobCrypto.decrypt(key, store, 3, "xross.config.json", blob));
        assertThrows(EeobException.class, () -> EeobCrypto.decrypt(key, store, 4, "xross.config.json", blob));
        assertThrows(EeobException.class, () -> EeobCrypto.decrypt(key, store, 3, "other.json", blob));
        assertThrows(EeobException.class, () -> EeobCrypto.decrypt(key, EeobCrypto.randomBytes(16), 3, "xross.config.json", blob));
        assertThrows(EeobException.class, () -> EeobCrypto.decrypt(EeobCrypto.randomBytes(32), store, 3, "xross.config.json", blob));
    }

    @Test
    void tamperedCiphertextFailsAuthentication() throws Exception {
        byte[] key = EeobCrypto.randomBytes(32);
        byte[] store = EeobCrypto.randomBytes(16);
        byte[] blob = EeobCrypto.encrypt(key, store, 1, "a.json", "{}".getBytes(StandardCharsets.UTF_8));
        blob[blob.length - 1] ^= 1;
        assertThrows(EeobException.class, () -> EeobCrypto.decrypt(key, store, 1, "a.json", blob));
    }

    @Test
    void encryptionUsesFreshNonces() throws Exception {
        byte[] key = EeobCrypto.randomBytes(32);
        byte[] store = EeobCrypto.randomBytes(16);
        byte[] plain = "{}".getBytes(StandardCharsets.UTF_8);
        assertNotEquals(HEX.formatHex(EeobCrypto.encrypt(key, store, 1, "a.json", plain)),
                HEX.formatHex(EeobCrypto.encrypt(key, store, 1, "a.json", plain)));
    }

    @Test
    void derivedKeysAreSeparatedAndStable() {
        byte[] master = EeobCrypto.randomBytes(32);
        byte[] store = EeobCrypto.randomBytes(16);
        EeobCrypto.Keys first = EeobCrypto.deriveKeys(master, store);
        EeobCrypto.Keys second = EeobCrypto.deriveKeys(master, store);
        assertArrayEquals(first.fileKey(), second.fileKey());
        assertEquals(first.keyId(), second.keyId());
        assertFalse(java.util.Arrays.equals(first.fileKey(), first.stateKey()));
        assertNotEquals(first.keyId(), EeobCrypto.deriveKeys(master, EeobCrypto.randomBytes(16)).keyId());
    }
}
