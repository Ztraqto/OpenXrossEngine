package com.ztraqto.openxross.core.eeob;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** File-system rules shared by the EEOB store and the plugin read API. */
final class EeobPaths {
    static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private EeobPaths() {
    }

    /**
     * Validates a relative file name and returns its canonical form ({@code a/b.json}).
     * Rejects absolute paths, drive letters, backslashes, {@code .}/{@code ..} segments,
     * hidden segments and characters outside {@code [A-Za-z0-9._-]}.
     */
    static String normalizeRelative(String raw, String field) {
        if (raw == null) throw new IllegalArgumentException(field + " must be a relative path.");
        String value = raw.trim();
        if (value.isEmpty() || value.length() > 255) {
            throw new IllegalArgumentException(field + " must be a relative path of 1-255 characters.");
        }
        if (value.indexOf('\\') >= 0 || value.startsWith("/") || value.indexOf(':') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(field + " must be a relative path using '/' separators: " + safeEcho(value));
        }
        String[] segments = value.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.startsWith(".")
                    || !SEGMENT.matcher(segment).matches()) {
                throw new IllegalArgumentException(field + " contains an unsupported path segment: " + safeEcho(value));
            }
        }
        return String.join("/", segments);
    }

    /** {@link #normalizeRelative} plus the {@code eeob_list} rules. */
    static String normalizeListEntry(String raw, String configFileName) {
        String value = normalizeRelative(raw, "eeob_list entry");
        if (!value.toLowerCase(Locale.ROOT).endsWith(".json")) {
            throw new IllegalArgumentException("eeob_list entries must be .json files: " + safeEcho(value));
        }
        if (value.equals(configFileName)) {
            throw new IllegalArgumentException("eeob_list must not contain " + configFileName + "; it is always encrypted.");
        }
        if (value.equals(EeobStore.STORE_DIRECTORY) || value.startsWith(EeobStore.STORE_DIRECTORY + "/")) {
            throw new IllegalArgumentException("eeob_list must not point into the " + EeobStore.STORE_DIRECTORY + " directory.");
        }
        return value;
    }

    static Path resolveInside(Path base, String relative) {
        Path resolved = base.resolve(relative).normalize();
        if (!resolved.startsWith(base)) {
            throw new IllegalArgumentException("Path escapes the engine directory: " + safeEcho(relative));
        }
        return resolved;
    }

    /**
     * True for a regular, non-symlinked file whose real path stays inside {@code base}.
     * A symbolic link at the file or in a parent directory is an error, not "absent".
     */
    static boolean isRegularFileInside(Path base, Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new EeobException("EEOB refuses a symbolic link or non-regular file: " + base.relativize(file));
        }
        Path realBase = base.toRealPath();
        if (!file.toRealPath().startsWith(realBase)) {
            throw new EeobException("EEOB refuses a file that resolves outside the engine directory: " + base.relativize(file));
        }
        return true;
    }

    static byte[] readLimited(Path file, int maximumBytes) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(maximumBytes + 1);
            if (data.length > maximumBytes) {
                throw new EeobException("EEOB file exceeds " + maximumBytes + " bytes: " + file.getFileName());
            }
            return data;
        }
    }

    /** Writes via a temporary sibling, fsync and atomic rename; the result is owner-only. */
    static void writeAtomically(Path target, byte[] data) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.deleteIfExists(temporary);
        try (FileChannel channel = FileChannel.open(temporary,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            restrictFile(temporary);
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Best-effort erase: overwrite with zeros, fsync, delete. SSD wear levelling,
     * copy-on-write file systems, snapshots and backups can still retain old data.
     */
    static void secureDelete(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            long size = Files.size(file);
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                ByteBuffer zeros = ByteBuffer.allocate(8192);
                long written = 0;
                while (written < size) {
                    zeros.clear();
                    zeros.limit((int) Math.min(zeros.capacity(), size - written));
                    written += channel.write(zeros, written);
                }
                channel.force(true);
            } catch (FileSystemException ignored) {
                // Read-only or locked files are still deleted below when possible.
            }
        }
        Files.delete(file);
    }

    static void createPrivateDirectory(Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) {
            throw new EeobException("EEOB directory must not be a symbolic link: " + directory.getFileName());
        }
        Files.createDirectories(directory);
        restrictDirectory(directory);
    }

    static void restrictDirectory(Path directory) {
        restrict(directory, "rwx------", true);
    }

    static void restrictFile(Path file) {
        restrict(file, "rw-------", false);
    }

    private static void restrict(Path path, String posixPermissions, boolean directory) {
        try {
            PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                posix.setPermissions(PosixFilePermissions.fromString(posixPermissions));
                return;
            }
            AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (acl != null) {
                UserPrincipal owner = acl.getOwner();
                Set<AclEntryFlag> flags = directory
                        ? EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                        : EnumSet.noneOf(AclEntryFlag.class);
                acl.setAcl(List.of(AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .setFlags(flags)
                        .build()));
            }
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Permission hardening is best effort; the encryption does not depend on it.
        }
    }

    static String safeEcho(String value) {
        String clipped = value.length() > 80 ? value.substring(0, 80) + "..." : value;
        return clipped.replaceAll("[^\\x20-\\x7E]", "?");
    }
}
