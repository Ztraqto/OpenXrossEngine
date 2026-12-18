package com.ztraqto.openxross.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class PluginArtifactSecurityTest {
    private static final long MAX_PLUGIN_ENTRY_BYTES = 128L * 1024L * 1024L;

    @TempDir Path directory;

    private Path jar(String classPath, boolean index) throws Exception {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (classPath != null) manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
        Path jar = directory.resolve("plugin.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            output.putNextEntry(new JarEntry(index ? "META-INF/INDEX.LIST" : "plugin.json"));
            output.write((index ? "JarIndex-Version: 1.0\n\nexternal.jar\nprobe\n" : "{}")
                    .getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return jar;
    }

    private String hash(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private void assertSnapshotRejected(Path jar) throws Exception {
        String fingerprint = hash(jar);
        assertThrows(SecurityException.class,
                () -> PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint));
    }

    @Test void rejectsManifestDependenciesEvenWhenFingerprintMatches() throws Exception {
        Path jar = jar("file:/unapproved/helper.jar", false);
        String fingerprint = hash(jar);
        assertThrows(SecurityException.class, () -> PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint));
    }

    @Test void rejectsJarIndexLoadingOutsideTheFingerprint() throws Exception {
        Path jar = jar(null, true);
        String fingerprint = hash(jar);
        assertThrows(SecurityException.class, () -> PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint));
    }

    @Test void rejectsAlternateManifestSpellingRecognizedByJava() throws Exception {
        Path jar = directory.resolve("mixed-case.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("meta-inf/manifest.mf"));
            output.write("Manifest-Version: 1.0\r\nClass-Path: file:/unapproved.jar\r\n\r\n"
                    .getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        try (var archive = new java.util.jar.JarFile(jar.toFile())) {
            assertNotNull(archive.getManifest(), "This spelling must exercise Java's manifest fallback");
        }
        String fingerprint = hash(jar);
        assertThrows(SecurityException.class, () -> PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint));
    }

    @Test void rejectsStoredEntryWithCorruptCrcEvenWhenFingerprintMatchesTamperedBytes() throws Exception {
        byte[] original = "stored plugin payload".getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(original);
        Path jar = directory.resolve("stored-crc-mismatch.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            JarEntry entry = new JarEntry("payload.bin");
            entry.setMethod(JarEntry.STORED);
            entry.setSize(original.length);
            entry.setCompressedSize(original.length);
            entry.setCrc(crc.getValue());
            output.putNextEntry(entry);
            output.write(original);
            output.closeEntry();
        }

        byte[] archiveBytes = Files.readAllBytes(jar);
        int fileNameLength = littleEndianUnsignedShort(archiveBytes, 26);
        int extraLength = littleEndianUnsignedShort(archiveBytes, 28);
        int dataOffset = 30 + fileNameLength + extraLength;
        assertTrue(dataOffset < archiveBytes.length, "Expected a local file header followed by entry bytes");
        archiveBytes[dataOffset] ^= 0x01;
        Files.write(jar, archiveBytes);

        // Fingerprint after tampering: rejection must come from validating the entry CRC,
        // not from detecting a mismatch against an earlier fingerprint.
        assertSnapshotRejected(jar);
    }

    @Test void rejectsPathTraversalEntry() throws Exception {
        Path jar = directory.resolve("path-traversal.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("../outside.txt"));
            output.write("outside".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        assertSnapshotRejected(jar);
    }

    @Test void rejectsCompressedEntryExpandedBeyond128MiBUsingBoundedWrites() throws Exception {
        Path jar = directory.resolve("expanded-entry.jar");
        byte[] zeros = new byte[8192];
        long remaining = MAX_PLUGIN_ENTRY_BYTES + 1;
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("payload.bin"));
            while (remaining > 0) {
                int count = (int) Math.min(zeros.length, remaining);
                output.write(zeros, 0, count);
                remaining -= count;
            }
            output.closeEntry();
        }
        assertTrue(Files.size(jar) < MAX_PLUGIN_ENTRY_BYTES,
                "The test archive must remain small so the expanded-size guard is exercised");

        assertSnapshotRejected(jar);
    }

    @Test void keepsStandaloneArtifactAndRejectsPostFingerprintReplacement() throws Exception {
        Path jar = jar(null, false);
        String fingerprint = hash(jar);
        Path snapshot = PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint);
        try {
            assertEquals(fingerprint, hash(snapshot));
            Files.writeString(jar, "changed after fingerprint");
            assertThrows(SecurityException.class, () -> PluginManager.createVerifiedSnapshot(jar.toFile(), "test", fingerprint));
            assertEquals(fingerprint, hash(snapshot));
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }

    private static int littleEndianUnsignedShort(byte[] bytes, int offset) {
        return Byte.toUnsignedInt(bytes[offset]) | (Byte.toUnsignedInt(bytes[offset + 1]) << 8);
    }
}