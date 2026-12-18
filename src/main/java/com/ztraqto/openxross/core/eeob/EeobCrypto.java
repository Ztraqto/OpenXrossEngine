package com.ztraqto.openxross.core.eeob;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * EEOB cryptography: HKDF-SHA256 key separation and AES-256-GCM file blobs.
 *
 * <p>Blob layout (all integers big-endian):</p>
 * <pre>
 * "OXEB" | version u8 | algorithm u8 | storeId 16 | generation u64 | nameLength u16 | name UTF-8
 *        | nonce 12 | ciphertext + 16-byte tag
 * </pre>
 * Everything before the nonce is the GCM additional authenticated data, so a blob
 * cannot be renamed, moved to another store or replayed as another generation.
 */
final class EeobCrypto {
    static final int KEY_BYTES = 32;
    static final int STORE_ID_BYTES = 16;
    private static final byte[] MAGIC = {'O', 'X', 'E', 'B'};
    private static final int FORMAT_VERSION = 1;
    private static final int ALGORITHM_AES_256_GCM = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private EeobCrypto() {
    }

    static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /** Keys derived from the master key for one store. */
    record Keys(byte[] fileKey, byte[] stateKey, String keyId) {
        void destroy() {
            Arrays.fill(fileKey, (byte) 0);
            Arrays.fill(stateKey, (byte) 0);
        }
    }

    static Keys deriveKeys(byte[] masterKey, byte[] storeId) {
        requireLength(masterKey, KEY_BYTES, "master key");
        requireLength(storeId, STORE_ID_BYTES, "store id");
        byte[] fileKey = hkdf(masterKey, storeId, "oxe-eeob/v1/file", KEY_BYTES);
        byte[] stateKey = hkdf(masterKey, storeId, "oxe-eeob/v1/state", KEY_BYTES);
        byte[] identifier = hkdf(masterKey, storeId, "oxe-eeob/v1/key-id", 16);
        return new Keys(fileKey, stateKey, HEX.formatHex(identifier));
    }

    static byte[] encrypt(byte[] fileKey, byte[] storeId, long generation, String name, byte[] plaintext) throws EeobException {
        byte[] header = header(storeId, generation, name);
        byte[] nonce = randomBytes(NONCE_BYTES);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(fileKey, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(header);
            byte[] sealed = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(header.length + nonce.length + sealed.length)
                    .put(header).put(nonce).put(sealed).array();
        } catch (GeneralSecurityException exception) {
            throw new EeobException("EEOB encryption failed for " + name + ".", exception);
        }
    }

    static byte[] decrypt(byte[] fileKey, byte[] storeId, long generation, String name, byte[] blob) throws EeobException {
        byte[] header = header(storeId, generation, name);
        if (blob.length < header.length + NONCE_BYTES + TAG_BITS / 8
                || !MessageDigest.isEqual(Arrays.copyOf(blob, header.length), header)) {
            throw new EeobException("EEOB blob header does not match " + name + " (generation " + generation + ").");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(fileKey, "AES"),
                    new GCMParameterSpec(TAG_BITS, blob, header.length, NONCE_BYTES));
            cipher.updateAAD(header);
            int offset = header.length + NONCE_BYTES;
            return cipher.doFinal(blob, offset, blob.length - offset);
        } catch (AEADBadTagException exception) {
            throw new EeobException("EEOB blob for " + name + " failed authentication (tampered or wrong key).", exception);
        } catch (GeneralSecurityException exception) {
            throw new EeobException("EEOB decryption failed for " + name + ".", exception);
        }
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HmacSHA256 is unavailable.", exception);
        }
    }

    /** RFC 5869 HKDF-SHA256 with a UTF-8 info label. */
    static byte[] hkdf(byte[] inputKey, byte[] salt, String info, int length) {
        return hkdf(inputKey, salt, info.getBytes(StandardCharsets.UTF_8), length);
    }

    /** RFC 5869 HKDF-SHA256. {@code salt} must be non-empty (use HashLen zero bytes for "no salt"). */
    static byte[] hkdf(byte[] inputKey, byte[] salt, byte[] infoBytes, int length) {
        byte[] pseudoRandomKey = hmac(salt, inputKey);
        ByteArrayOutputStream output = new ByteArrayOutputStream(length);
        byte[] previous = new byte[0];
        for (int counter = 1; output.size() < length; counter++) {
            byte[] block = ByteBuffer.allocate(previous.length + infoBytes.length + 1)
                    .put(previous).put(infoBytes).put((byte) counter).array();
            previous = hmac(pseudoRandomKey, block);
            output.writeBytes(previous);
        }
        Arrays.fill(pseudoRandomKey, (byte) 0);
        return Arrays.copyOf(output.toByteArray(), length);
    }

    static String sha256Hex(byte[] data) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    static String hex(byte[] data) {
        return HEX.formatHex(data);
    }

    static byte[] unhex(String value, int expectedLength, String field) throws EeobException {
        try {
            byte[] bytes = HEX.parseHex(value);
            if (bytes.length != expectedLength) throw new IllegalArgumentException("length");
            return bytes;
        } catch (RuntimeException exception) {
            throw new EeobException("EEOB state field " + field + " is invalid.");
        }
    }

    private static byte[] header(byte[] storeId, long generation, String name) {
        requireLength(storeId, STORE_ID_BYTES, "store id");
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length > 0xFFFF) throw new IllegalArgumentException("EEOB file name is too long.");
        return ByteBuffer.allocate(MAGIC.length + 2 + STORE_ID_BYTES + Long.BYTES + 2 + nameBytes.length)
                .put(MAGIC)
                .put((byte) FORMAT_VERSION)
                .put((byte) ALGORITHM_AES_256_GCM)
                .put(storeId)
                .putLong(generation)
                .putShort((short) nameBytes.length)
                .put(nameBytes)
                .array();
    }

    private static void requireLength(byte[] value, int length, String field) {
        if (value == null || value.length != length) {
            throw new IllegalArgumentException("EEOB " + field + " must be " + length + " bytes.");
        }
    }
}
