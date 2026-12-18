package com.ztraqto.openxross.launcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Immutable Engine classpath snapshots and an exclusive per-instance lock. */
final class SupervisorGenerationStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;

    record Digest(String path, long size, String sha256) { }
    record Manifest(long generation, List<String> classpath, List<Digest> files) { }
    record Generation(long number, Path directory, String classpath) { }
    record ActiveProcess(long pid, String start, String commandDigest) { }

    SupervisorGenerationStore(Path root) { this.root = root.toAbsolutePath().normalize(); }

    Lease lock() throws IOException {
        Files.createDirectories(root);
        FileChannel channel = FileChannel.open(root.resolve("supervisor.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Another Supervisor is using " + root);
            return new Lease(channel, lock);
        } catch (IOException | OverlappingFileLockException error) {
            channel.close();
            throw new IOException("Cannot acquire Supervisor instance lock: " + root, error);
        }
    }

    static final class Lease implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;
        Lease(FileChannel channel, FileLock lock) { this.channel = channel; this.lock = lock; }
        @Override public void close() throws IOException { try { lock.release(); } finally { channel.close(); } }
    }

    Generation create(String classpath) throws IOException {
        Path runtime = root.resolve("runtime").resolve("engine");
        Files.createDirectories(runtime);
        requireInsideRoot(runtime);
        long next = list(runtime).stream().mapToLong(Long::longValue).max().orElse(0) + 1;
        if (next <= 0) throw new IOException("Supervisor generation number exhausted");
        Path staging = runtime.resolve(".staging-" + UUID.randomUUID());
        Files.createDirectory(staging);
        try {
            List<String> entries = new ArrayList<>();
            List<Digest> files = new ArrayList<>();
            String[] sources = classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1);
            for (int index = 0; index < sources.length; index++) {
                Path source = Path.of(sources[index].isEmpty() ? "." : sources[index]).toAbsolutePath().normalize();
                if (Files.isSymbolicLink(source)) throw new IOException("Symbolic classpath entries cannot be snapshotted: " + source);
                String entry = String.format("entry-%04d", index);
                Path entryDir = staging.resolve(entry);
                Files.createDirectory(entryDir);
                if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                    if (root.toRealPath().startsWith(source.toRealPath())) throw new IOException("Classpath directory contains Supervisor data directory: " + source);
                    Path destination = entryDir.resolve("classes");
                    Files.createDirectory(destination);
                    copyDirectory(source, destination, staging, files);
                    entries.add(entry + "/classes");
                } else if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                    Path destination = entryDir.resolve(source.getFileName().toString());
                    copyFile(source, destination, staging, files);
                    entries.add(entry + "/" + source.getFileName());
                } else {
                    throw new IOException("Classpath entry does not exist or is not a regular file: " + source);
                }
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(staging.resolve("manifest.json").toFile(), new Manifest(next, entries, files));
            Path target = runtime.resolve(String.format("gen-%06d", next));
            try { Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(staging, target); }
            return load(target, next);
        } catch (IOException | RuntimeException error) {
            deleteStaging(runtime, staging);
            throw error;
        }
    }

    Generation previousReady() throws IOException {
        Path runtime = root.resolve("runtime").resolve("engine");
        if (Files.exists(runtime)) requireInsideRoot(runtime);
        List<Long> generations = list(runtime);
        if (generations.isEmpty()) throw new IOException("No previous Supervisor generation exists");
        long latest = generations.get(generations.size() - 1);
        return previousReadyBefore(latest);
    }

    Generation previousReadyBefore(long current) throws IOException {
        Path runtime = root.resolve("runtime").resolve("engine");
        if (Files.exists(runtime)) requireInsideRoot(runtime);
        List<Long> generations = list(runtime);
        for (int i = generations.size() - 1; i >= 0; i--) {
            long generation = generations.get(i);
            if (generation >= current) continue;
            Path directory = runtime.resolve(String.format("gen-%06d", generation));
            if (Files.isRegularFile(directory.resolve("ready"), LinkOption.NOFOLLOW_LINKS)) return load(directory, generation);
        }
        throw new IOException("No earlier ready Supervisor generation exists before generation " + current);
    }

    void markReady(Generation generation) throws IOException {
        Path marker = generation.directory().resolve("ready");
        try { Files.writeString(marker, "ready\n", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); }
        catch (java.nio.file.FileAlreadyExistsException existing) {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) throw existing;
        }
    }

    Generation verify(Generation generation) throws IOException {
        return load(generation.directory(), generation.number());
    }

    void recordProcess(Process process) throws IOException { recordProcess(process, "active.json"); }

    void recordCandidate(Process process) throws IOException { recordProcess(process, "candidate.json"); }

    private void recordProcess(Process process, String filename) throws IOException {
        ProcessHandle.Info info = process.info();
        String start = info.startInstant().orElseThrow(() -> new IOException("Cannot identify Engine process start time")).toString();
        ActiveProcess record = new ActiveProcess(process.pid(), start, commandDigest(info));
        byte[] bytes = JSON.writeValueAsBytes(record);
        Path temporary = Files.createTempFile(root, ".active-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { Files.move(temporary, root.resolve(filename), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, root.resolve(filename), StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    void clearProcess() throws IOException {
        Files.deleteIfExists(root.resolve("active.json"));
    }

    void clearCandidate() throws IOException { Files.deleteIfExists(root.resolve("candidate.json")); }

    void recoverOrphan() throws IOException {
        recoverOrphan(root.resolve("candidate.json"));
        recoverOrphan(root.resolve("active.json"));
    }

    private void recoverOrphan(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 16384) throw new IOException("Invalid Supervisor process record");
        ActiveProcess saved = JSON.readValue(path.toFile(), ActiveProcess.class);
        if (saved.pid() <= 0 || saved.start() == null || saved.commandDigest() == null) throw new IOException("Invalid Supervisor process identity");
        if (saved.pid() == ProcessHandle.current().pid()) throw new IOException("Invalid previous Engine process identity");
        var handle = ProcessHandle.of(saved.pid()).filter(ProcessHandle::isAlive);
        if (handle.isEmpty()) { Files.deleteIfExists(path); return; }
        ProcessHandle process = handle.get();
        ProcessHandle.Info info = process.info();
        String start = info.startInstant().orElseThrow(() -> new IOException("Cannot verify previous Engine process start time")).toString();
        if (!saved.start().equals(start)) { Files.deleteIfExists(path); return; }
        if (!saved.commandDigest().equals(commandDigest(info))) throw new IOException("Previous Engine process identity cannot be verified; refusing to start another Engine");
        process.destroy();
        try {
            try { process.onExit().get(30, java.util.concurrent.TimeUnit.SECONDS); }
            catch (java.util.concurrent.TimeoutException timeout) {
                process.destroyForcibly();
                process.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while stopping previous Engine", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Previous Engine did not stop", failure);
        }
        if (process.isAlive()) throw new IOException("Previous Engine is still running");
        Files.deleteIfExists(path);
    }

    private static String commandDigest(ProcessHandle.Info info) throws IOException {
        String command = info.command().orElseThrow(() -> new IOException("Cannot verify Engine executable"));
        var arguments = info.arguments();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(command.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) (arguments.isPresent() ? 1 : 0));
            for (String argument : arguments.orElseGet(() -> new String[0])) {
                digest.update((byte) 0);
                digest.update(argument.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private Generation load(Path directory, long number) throws IOException {
        requireInsideRoot(directory);
        Path manifestPath = directory.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid Supervisor generation manifest");
        Manifest manifest = JSON.readValue(manifestPath.toFile(), Manifest.class);
        if (manifest.generation() != number || manifest.classpath() == null || manifest.classpath().isEmpty() || manifest.files() == null) throw new IOException("Invalid Supervisor generation manifest");
        Map<Path, Digest> expected = new HashMap<>();
        for (Digest file : manifest.files()) {
            Path path = safeResolve(directory, file.path());
            if (expected.put(path, file) != null) throw new IOException("Duplicate file in Supervisor generation manifest");
        }
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic link in Supervisor generation");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (file.equals(directory.resolve("manifest.json")) || file.equals(directory.resolve("ready"))) {
                    if (!attrs.isRegularFile()) throw new IOException("Invalid Supervisor generation metadata");
                    return FileVisitResult.CONTINUE;
                }
                Digest digest = expected.remove(file);
                if (!attrs.isRegularFile() || digest == null || attrs.size() != digest.size() || !hash(file).equals(digest.sha256())) throw new IOException("Supervisor generation failed integrity verification: " + file);
                return FileVisitResult.CONTINUE;
            }
        });
        if (!expected.isEmpty()) throw new IOException("Supervisor generation is incomplete");
        List<String> paths = new ArrayList<>();
        for (String entry : manifest.classpath()) {
            Path path = safeResolve(directory, entry);
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Supervisor classpath entry is missing: " + entry);
            paths.add(path.toString());
        }
        return new Generation(number, directory, String.join(java.io.File.pathSeparator, paths));
    }

    private static Path safeResolve(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank()) throw new IOException("Invalid Supervisor snapshot path");
        Path value = Path.of(relative);
        Path resolved = root.resolve(value).normalize();
        if (value.isAbsolute() || !resolved.startsWith(root) || resolved.equals(root)) throw new IOException("Supervisor snapshot path escapes generation");
        return resolved;
    }

    private void requireInsideRoot(Path path) throws IOException {
        if (!path.toRealPath().startsWith(root.toRealPath())) throw new IOException("Supervisor runtime path escapes its data directory");
    }

    private static void copyDirectory(Path source, Path destination, Path staging, List<Digest> files) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic link in classpath: " + directory);
                Path target = destination.resolve(source.relativize(directory));
                if (!directory.equals(source)) Files.createDirectory(target);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("Non-regular file in classpath: " + file);
                copyFile(file, destination.resolve(source.relativize(file)), staging, files);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void copyFile(Path source, Path destination, Path staging, List<Digest> files) throws IOException {
        Files.copy(source, destination, LinkOption.NOFOLLOW_LINKS);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Classpath file changed type during snapshot: " + source);
        }
        String copied = hash(destination);
        if (!copied.equals(hash(source))) throw new IOException("Classpath file changed during snapshot: " + source);
        files.add(new Digest(staging.relativize(destination).toString().replace('\\', '/'), Files.size(destination), copied));
    }

    private static String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static List<Long> list(Path runtime) throws IOException {
        if (!Files.exists(runtime)) return List.of();
        try (var paths = Files.list(runtime)) {
            return paths.map(path -> path.getFileName().toString()).filter(name -> name.matches("gen-[0-9]{6,19}"))
                    .map(name -> { try { return Long.parseLong(name.substring(4)); } catch (NumberFormatException invalid) { return 0L; } })
                    .filter(number -> number > 0).sorted(Comparator.naturalOrder()).toList();
        }
    }

    private static void deleteStaging(Path runtime, Path staging) throws IOException {
        if (!staging.normalize().getParent().equals(runtime.normalize()) || !staging.getFileName().toString().startsWith(".staging-")) throw new IOException("Invalid staging directory");
        if (!Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) return;
        if (!staging.toRealPath().getParent().equals(runtime.toRealPath())) throw new IOException("Staging directory escapes its runtime directory");
        Files.walkFileTree(staging, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException { if (error != null) throw error; Files.delete(directory); return FileVisitResult.CONTINUE; }
        });
    }
}
