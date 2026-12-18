package com.ztraqto.openxross.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.system.SystemPluginContext;
import com.ztraqto.openxross.api.system.SystemPluginMeta;
import com.ztraqto.openxross.api.system.SystemProviderRegistry;
import com.ztraqto.openxross.api.system.XrossSystemPlugin;
import com.ztraqto.openxross.config.XrossSystemPluginConfiguration;
import com.ztraqto.openxross.core.plugin.PluginClassLoader;
import com.ztraqto.openxross.core.security.SecureJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Bootstrap loader for trusted OpenXross system plugins.
 *
 * <p>1.6.0 adds opt-in runtime replacement for system plugins whose currently
 * running metadata declares {@code runtimeOverwrite=true}. The active database
 * provider is deliberately restart-only because engine services retain direct
 * references to it after bootstrap.</p>
 */
public final class SystemPluginManager {

    private static final Logger logger = LoggerFactory.getLogger(SystemPluginManager.class);
    private static final long MAX_JAR_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_METADATA_BYTES = 64 * 1024;

    private final XrossEngine engine;
    private final XrossSystemPluginConfiguration configuration;
    private final ObjectMapper mapper = SecureJson.newMapper();
    private final SystemProviderRegistry providers = new SystemProviderRegistry();
    private final List<LoadedSystemPlugin> loaded = new ArrayList<>();
    private final Map<String, DeferredSystemPlugin> deferredUpdates = new ConcurrentHashMap<>();
    private final Map<Path, ScheduledFuture<?>> scheduledReloads = new ConcurrentHashMap<>();

    private volatile WatchService watchService;
    private volatile ScheduledExecutorService reloadExecutor;
    private Thread watchThread;
    private volatile boolean engineReady;

    public SystemPluginManager(XrossEngine engine, XrossSystemPluginConfiguration configuration) {
        this.engine = engine;
        this.configuration = configuration;
    }

    public synchronized void loadAll() throws Exception {
        if (!loaded.isEmpty() || providers.isSealed()) {
            throw new IllegalStateException("System plugins are already loaded.");
        }

        Path directory = configuration.directory();
        Files.createDirectories(directory);
        File[] jars = directory.toFile().listFiles((ignored, name) -> name.toLowerCase(Locale.ROOT).endsWith(".jar"));
        if (jars == null || jars.length == 0) {
            providers.seal();
            logger.info("No external system plugins found in {}.", directory);
            return;
        }
        java.util.Arrays.sort(jars, Comparator.comparing(File::getName));

        Map<String, Candidate> candidates = discover(jars);
        for (Candidate candidate : resolveLoadOrder(candidates)) {
            loadInitial(candidate);
        }
        providers.seal();
        logger.info("Loaded {} system plugin(s). Registered providers are now sealed.", loaded.size());
    }

    public synchronized void notifyEngineReady() {
        engineReady = true;
        for (LoadedSystemPlugin entry : List.copyOf(loaded)) {
            try {
                entry.plugin().onEngineReady();
            } catch (Throwable error) {
                logger.error("System plugin {} failed in onEngineReady().", entry.meta().getId(), error);
                rethrowFatal(error);
            }
        }
        try {
            startWatching();
        } catch (Exception exception) {
            logger.warn("System-plugin runtime overwrite watcher could not start; restart-only operation will continue.", exception);
        }
    }

    public synchronized void notifyEngineStopping() {
        stopWatching();
        engineReady = false;
        List<LoadedSystemPlugin> reverse = new ArrayList<>(loaded);
        java.util.Collections.reverse(reverse);
        for (LoadedSystemPlugin entry : reverse) {
            try {
                entry.plugin().onEngineStopping();
            } catch (Throwable error) {
                logger.error("System plugin {} failed in onEngineStopping().", entry.meta().getId(), error);
                rethrowFatal(error);
            }
        }
    }

    public synchronized void unloadAll() {
        stopWatching();
        List<LoadedSystemPlugin> reverse = new ArrayList<>(loaded);
        java.util.Collections.reverse(reverse);
        try (SystemProviderRegistry.RuntimeMutation ignored = providers.openRuntimeMutation()) {
            for (LoadedSystemPlugin entry : reverse) {
                providers.removeOwner(entry.meta().getId());
                unloadEntry(entry, false);
            }
        }
        loaded.clear();
        deferredUpdates.clear();
        providers.clear();
    }

    public SystemProviderRegistry providers() {
        return providers;
    }

    public synchronized List<LoadedSystemPluginInfo> getLoadedPlugins() {
        return loaded.stream()
                .map(entry -> new LoadedSystemPluginInfo(entry.meta(), entry.fingerprint(), entry.file()))
                .toList();
    }

    public List<DeferredSystemPlugin> getDeferredUpdates() {
        return deferredUpdates.values().stream()
                .sorted(Comparator.comparing(entry -> entry.meta().getId()))
                .toList();
    }

    private Map<String, Candidate> discover(File[] jars) throws Exception {
        LinkedHashMap<String, Candidate> candidates = new LinkedHashMap<>();
        for (File jar : jars) {
            Candidate candidate = inspectCandidate(jar);
            Candidate previous = candidates.putIfAbsent(candidate.meta().getId(), candidate);
            if (previous != null) {
                throw new IllegalStateException("Duplicate system plugin id: " + candidate.meta().getId());
            }
        }

        for (Candidate candidate : candidates.values()) {
            for (String dependency : candidate.meta().getRequires()) {
                if (!candidates.containsKey(dependency)) {
                    throw new IllegalStateException("System plugin '" + candidate.meta().getId()
                            + "' requires missing system plugin '" + dependency + "'.");
                }
                if (dependency.equals(candidate.meta().getId())) {
                    throw new IllegalStateException("System plugin cannot require itself: " + dependency);
                }
            }
        }
        return candidates;
    }

    private Candidate inspectCandidate(File jar) throws Exception {
        if (!isSafeJar(jar)) {
            throw new IllegalArgumentException("Unsafe or invalid system plugin JAR: " + jar);
        }
        String fingerprint = PluginManager.calculateFingerprint(jar);
        Path inspected = PluginManager.createVerifiedSnapshot(jar, "system-inspection", fingerprint);
        try {
            SystemPluginMeta meta = readMeta(inspected.toFile());
            validateMeta(meta, jar);
            return new Candidate(meta, fingerprint, jar.getAbsoluteFile());
        } finally {
            PluginManager.deleteSnapshot("system-inspection", inspected);
        }
    }

    /** Resolve deterministic dependency order before executing any plugin code. */
    private static List<Candidate> resolveLoadOrder(Map<String, Candidate> candidates) {
        ArrayList<Candidate> ordered = new ArrayList<>();
        Map<String, Visit> states = new LinkedHashMap<>();
        ArrayList<String> stack = new ArrayList<>();
        List<String> ids = candidates.keySet().stream().sorted().toList();
        for (String id : ids) visit(id, candidates, states, stack, ordered);
        return List.copyOf(ordered);
    }

    private static void visit(
            String id,
            Map<String, Candidate> candidates,
            Map<String, Visit> states,
            List<String> stack,
            List<Candidate> ordered
    ) {
        Visit state = states.get(id);
        if (state == Visit.DONE) return;
        if (state == Visit.VISITING) {
            int start = stack.indexOf(id);
            List<String> cycle = start >= 0 ? new ArrayList<>(stack.subList(start, stack.size())) : new ArrayList<>(stack);
            cycle.add(id);
            throw new IllegalStateException("System plugin dependency cycle: " + String.join(" -> ", cycle));
        }
        Candidate candidate = candidates.get(id);
        if (candidate == null) throw new IllegalStateException("Missing system plugin dependency: " + id);
        states.put(id, Visit.VISITING);
        stack.add(id);
        List<String> dependencies = java.util.Arrays.stream(candidate.meta().getRequires()).sorted().toList();
        for (String dependency : dependencies) visit(dependency, candidates, states, stack, ordered);
        stack.remove(stack.size() - 1);
        states.put(id, Visit.DONE);
        ordered.add(candidate);
    }

    private void loadInitial(Candidate candidate) throws Exception {
        Path snapshot = PluginManager.createVerifiedSnapshot(
                candidate.file(), "system-" + candidate.meta().getId(), candidate.fingerprint());
        LoadedSystemPlugin entry = loadFromSnapshot(candidate, snapshot, false, loaded.size());
        if (entry == null) {
            throw new IllegalStateException("Failed to load system plugin: " + candidate.meta().getId());
        }
    }

    private synchronized void handleRuntimeArtifact(File jar) {
        try {
            Candidate candidate = inspectCandidate(jar);
            LoadedSystemPlugin current = findLoaded(candidate.meta().getId());
            if (current == null) {
                logger.info("New system plugin {} detected at runtime. New system plugins are applied on the next restart.",
                        candidate.meta().getId());
                deferredUpdates.put(candidate.meta().getId(),
                        new DeferredSystemPlugin(candidate.meta(), candidate.fingerprint(), candidate.file(), "new-plugin"));
                return;
            }
            if (current.fingerprint().equals(candidate.fingerprint())) {
                deferredUpdates.remove(candidate.meta().getId());
                return;
            }
            if (!sameFile(current.file(), candidate.file())) {
                logger.error("Duplicate system plugin id '{}' detected in {} and {}. Keeping the running artifact.",
                        candidate.meta().getId(), current.file().getName(), candidate.file().getName());
                return;
            }
            if (!current.meta().isRuntimeOverwrite()) {
                defer(current, candidate, "runtimeOverwrite=false");
                return;
            }
            if (!configuration.usesBuiltinXrossDb()
                    && configuration.databaseProvider().equals(current.meta().getId())) {
                defer(current, candidate, "active-database-provider");
                logger.warn("System plugin {} is the active database provider and cannot be replaced safely while the engine is running.",
                        current.meta().getId());
                return;
            }
            String dependent = firstRunningDependent(current.meta().getId());
            if (dependent != null) {
                defer(current, candidate, "required-by-" + dependent);
                logger.warn("System plugin {} is required by running system plugin {} and is restart-only to avoid stale provider/class references.",
                        current.meta().getId(), dependent);
                return;
            }
            validateRuntimeDependencies(candidate);
            hotSwapSystemPlugin(current, candidate);
        } catch (Throwable error) {
            logger.error("Failed to process changed system plugin: " + jar.getName(), error);
            rethrowFatal(error);
        }
    }

    private void defer(LoadedSystemPlugin current, Candidate candidate, String reason) {
        deferredUpdates.put(candidate.meta().getId(),
                new DeferredSystemPlugin(candidate.meta(), candidate.fingerprint(), candidate.file(), reason));
        logger.info("System plugin {} changed to v{} [{}], but running v{} is restart-only ({}). "
                        + "The new artifact will be used after the next restart.",
                candidate.meta().getId(), candidate.meta().getVersion(), shortFingerprint(candidate.fingerprint()),
                current.meta().getVersion(), reason);
    }


    private String firstRunningDependent(String pluginId) {
        for (LoadedSystemPlugin entry : loaded) {
            if (entry.meta().getId().equals(pluginId)) continue;
            for (String dependency : entry.meta().getRequires()) {
                if (pluginId.equals(dependency)) return entry.meta().getId();
            }
        }
        return null;
    }
    private void validateRuntimeDependencies(Candidate candidate) {
        LinkedHashSet<String> loadedIds = new LinkedHashSet<>();
        loaded.forEach(entry -> loadedIds.add(entry.meta().getId()));
        for (String dependency : candidate.meta().getRequires()) {
            if (!loadedIds.contains(dependency)) {
                throw new IllegalStateException("Updated system plugin '" + candidate.meta().getId()
                        + "' requires system plugin '" + dependency + "', which is not running.");
            }
            if (dependency.equals(candidate.meta().getId())) {
                throw new IllegalStateException("System plugin cannot require itself: " + dependency);
            }
        }
    }

    private void hotSwapSystemPlugin(LoadedSystemPlugin current, Candidate candidate) throws Exception {
        int index = loaded.indexOf(current);
        if (index < 0) throw new IllegalStateException("Running system plugin disappeared: " + current.meta().getId());

        Path candidateSnapshot = PluginManager.createVerifiedSnapshot(
                candidate.file(), "system-" + candidate.meta().getId() + "-candidate", candidate.fingerprint());
        Path rollbackSnapshot = copySnapshot(current.snapshot(),
                current.meta().getId() + "-system-rollback", current.fingerprint());
        long started = System.nanoTime();
        boolean candidateLoaded = false;

        logger.info("Hot updating system plugin {} v{} [{}] -> v{} [{}]. Runtime gap target: {}-{} ms.",
                current.meta().getId(), current.meta().getVersion(), shortFingerprint(current.fingerprint()),
                candidate.meta().getVersion(), shortFingerprint(candidate.fingerprint()),
                PluginManager.MIN_SWAP_GAP_MILLIS, PluginManager.TARGET_MAX_SWAP_MILLIS);

        try (SystemProviderRegistry.RuntimeMutation ignored = providers.openRuntimeMutation()) {
            loaded.remove(current);
            stopForRuntimeSwap(current);
            long oldStopped = System.nanoTime();
            ensureMinimumGap(oldStopped);

            LoadedSystemPlugin replacement = loadFromSnapshot(candidate, candidateSnapshot, true, index);
            if (replacement != null) {
                candidateLoaded = true;
                deferredUpdates.remove(candidate.meta().getId());
                long elapsed = elapsedMillis(started);
                logger.info("System plugin {} hot update completed in {} ms.", candidate.meta().getId(), elapsed);
                if (elapsed > PluginManager.TARGET_MAX_SWAP_MILLIS) {
                    logger.warn("System plugin {} hot update exceeded the {} ms target ({} ms).",
                            candidate.meta().getId(), PluginManager.TARGET_MAX_SWAP_MILLIS, elapsed);
                }
                PluginManager.deleteSnapshot(current.meta().getId(), rollbackSnapshot);
                rollbackSnapshot = null;
                return;
            }

            logger.warn("System plugin {} update failed; restoring verified v{} snapshot.",
                    current.meta().getId(), current.meta().getVersion());
            long failedCandidateStopped = System.nanoTime();
            ensureMinimumGap(failedCandidateStopped);
            try {
                PluginManager.restoreSourceArtifact(rollbackSnapshot, current.file(), current.fingerprint());
            } catch (Throwable restoreFileError) {
                logger.error("System plugin {} is rolling back in memory, but its source JAR could not be restored. "
                                + "The next restart may retry the broken artifact.",
                        current.meta().getId(), restoreFileError);
                rethrowFatal(restoreFileError);
            }
            Candidate rollbackCandidate = new Candidate(current.meta(), current.fingerprint(), current.file());
            LoadedSystemPlugin restored = loadFromSnapshot(rollbackCandidate, rollbackSnapshot, true, index);
            rollbackSnapshot = null;
            if (restored == null) {
                logger.error("CRITICAL: Failed to restore system plugin {} v{} after runtime update failure.",
                        current.meta().getId(), current.meta().getVersion());
            } else {
                logger.info("System plugin {} rollback completed; v{} is running again.",
                        current.meta().getId(), current.meta().getVersion());
            }
        } finally {
            if (!candidateLoaded) PluginManager.deleteSnapshot(candidate.meta().getId(), candidateSnapshot);
            PluginManager.deleteSnapshot(current.meta().getId(), rollbackSnapshot);
        }
    }

    private void stopForRuntimeSwap(LoadedSystemPlugin entry) {
        String id = entry.meta().getId();
        try {
            if (engineReady) entry.plugin().onEngineStopping();
        } catch (Throwable error) {
            logger.error("System plugin {} failed in onEngineStopping() during runtime overwrite.", id, error);
            rethrowFatal(error);
        }
        try {
            providers.removeOwner(id);
        } catch (Throwable error) {
            logger.error("Could not remove providers for system plugin {}.", id, error);
        }
        unloadEntry(entry, false);
    }

    private void unloadEntry(LoadedSystemPlugin entry, boolean notifyStopping) {
        String id = entry.meta().getId();
        if (notifyStopping && engineReady) {
            try {
                entry.plugin().onEngineStopping();
            } catch (Throwable error) {
                logger.error("System plugin {} failed in onEngineStopping().", id, error);
                rethrowFatal(error);
            }
        }
        try {
            entry.plugin().onUnload();
        } catch (Throwable error) {
            logger.error("System plugin {} failed in onUnload().", id, error);
            rethrowFatal(error);
        }
        try {
            entry.loader().close();
        } catch (Throwable error) {
            logger.warn("Could not close system plugin classloader for {}.", id, error);
        }
        PluginManager.deleteSnapshot(id, entry.snapshot());
    }

    /**
     * Loads one already-verified immutable snapshot. Runtime calls are made while
     * SystemProviderRegistry has an open mutation window.
     */
    private LoadedSystemPlugin loadFromSnapshot(Candidate candidate, Path snapshot, boolean notifyReady, int index) {
        SystemPluginMeta meta = candidate.meta();
        PluginClassLoader loader = null;
        XrossSystemPlugin plugin = null;
        LoadedSystemPlugin insertedEntry = null;
        boolean success = false;
        try {
            String actual = PluginManager.calculateFingerprint(snapshot.toFile());
            if (!MessageDigest.isEqual(
                    candidate.fingerprint().getBytes(StandardCharsets.US_ASCII),
                    actual.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("System plugin snapshot fingerprint mismatch: " + meta.getId());
            }

            loader = new PluginClassLoader(new URL[]{snapshot.toUri().toURL()}, getClass().getClassLoader());
            Class<?> mainClass = Class.forName(meta.getMain(), true, loader);
            if (!XrossSystemPlugin.class.isAssignableFrom(mainClass)) {
                throw new IllegalArgumentException("System plugin main does not extend XrossSystemPlugin: " + meta.getMain());
            }
            plugin = (XrossSystemPlugin) mainClass.getDeclaredConstructor().newInstance();
            plugin.init(new SystemPluginContext(engine, providers), meta);
            plugin.onLoad();
            try (SystemProviderRegistry.RegistrationScope ignored = providers.openRegistrationScope(meta.getId())) {
                plugin.registerProviders(providers);
            }
            LoadedSystemPlugin entry = new LoadedSystemPlugin(
                    plugin, meta, candidate.fingerprint(), candidate.file(), snapshot, loader);
            int insertAt = Math.max(0, Math.min(index, loaded.size()));
            loaded.add(insertAt, entry);
            insertedEntry = entry;
            if (notifyReady && engineReady) plugin.onEngineReady();
            success = true;
            logger.info("Loaded system plugin {} v{} [{}] (runtimeOverwrite={}).",
                    meta.getName(), meta.getVersion(), shortFingerprint(candidate.fingerprint()), meta.isRuntimeOverwrite());
            return entry;
        } catch (Throwable error) {
            if (insertedEntry != null) loaded.remove(insertedEntry);
            logger.error("Failed to load system plugin: " + meta.getId(), error);
            try {
                providers.removeOwner(meta.getId());
            } catch (Throwable ignored) {
            }
            if (plugin != null) {
                try {
                    plugin.onUnload();
                } catch (Throwable ignored) {
                }
            }
            if (loader != null) {
                try {
                    loader.close();
                } catch (Throwable ignored) {
                }
            }
            if (!success) PluginManager.deleteSnapshot(meta.getId(), snapshot);
            rethrowFatal(error);
            return null;
        }
    }

    private synchronized void startWatching() throws Exception {
        if (watchService != null) return;
        Path directory = configuration.directory();
        Files.createDirectories(directory);
        WatchService watcher = FileSystems.getDefault().newWatchService();
        directory.register(watcher,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_DELETE);
        watchService = watcher;
        reloadExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Xross-SystemPlugin-Reload");
            thread.setDaemon(true);
            return thread;
        });
        watchThread = new Thread(() -> watchLoop(watcher), "Xross-SystemPlugin-Watcher");
        watchThread.setDaemon(true);
        watchThread.start();
        logger.info("Watching system plugin directory for opt-in runtime overwrite: {}", directory);
    }

    private synchronized void stopWatching() {
        WatchService watcher = watchService;
        watchService = null;
        if (watcher != null) {
            try {
                watcher.close();
            } catch (Exception exception) {
                logger.warn("Could not close system-plugin watcher.", exception);
            }
        }
        if (watchThread != null) {
            watchThread.interrupt();
            watchThread = null;
        }
        scheduledReloads.values().forEach(future -> future.cancel(false));
        scheduledReloads.clear();
        if (reloadExecutor != null) {
            reloadExecutor.shutdownNow();
            reloadExecutor = null;
        }
    }

    private void watchLoop(WatchService watcher) {
        try {
            while (watchService == watcher) {
                WatchKey key = watcher.take();
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) continue;
                    if (event.context() instanceof Path relative) {
                        scheduleReload(configuration.directory().resolve(relative).normalize());
                    }
                }
                if (!key.reset()) break;
            }
        } catch (ClosedWatchServiceException ignored) {
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            logger.error("System-plugin directory watcher failed.", error);
            rethrowFatal(error);
        }
    }

    private void scheduleReload(Path path) {
        Path directory = configuration.directory().toAbsolutePath().normalize();
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(directory)
                || !normalized.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) return;
        ScheduledExecutorService executor = reloadExecutor;
        if (executor == null || executor.isShutdown()) return;
        ScheduledFuture<?> previous = scheduledReloads.put(normalized, executor.schedule(() -> {
            scheduledReloads.remove(normalized);
            if (waitUntilStable(normalized)) handleRuntimeArtifact(normalized.toFile());
        }, PluginManager.RELOAD_DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS));
        if (previous != null) previous.cancel(false);
    }

    private boolean waitUntilStable(Path path) {
        try {
            long previousSize = -1L;
            long previousModified = -1L;
            for (int attempt = 0; attempt < 20; attempt++) {
                if (!Files.isRegularFile(path)) {
                    Thread.sleep(250L);
                    continue;
                }
                long size = Files.size(path);
                long modified = Files.getLastModifiedTime(path).toMillis();
                if (size > 0L && size == previousSize && modified == previousModified) return true;
                previousSize = size;
                previousModified = modified;
                Thread.sleep(250L);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception exception) {
            logger.warn("Could not inspect changed system plugin file: {}", path, exception);
        }
        logger.warn("System plugin file did not become stable in time: {}", path);
        return false;
    }

    private SystemPluginMeta readMeta(File jarFile) throws Exception {
        try (JarFile jar = new JarFile(jarFile)) {
            JarEntry entry = jar.getJarEntry("system-plugin.json");
            if (entry == null) throw new IllegalArgumentException("system-plugin.json not found in " + jarFile.getName());
            try (InputStream input = jar.getInputStream(entry)) {
                byte[] bytes = input.readNBytes(MAX_METADATA_BYTES + 1);
                if (bytes.length > MAX_METADATA_BYTES) {
                    throw new IllegalArgumentException("system-plugin.json exceeds " + MAX_METADATA_BYTES + " bytes.");
                }
                return mapper.readValue(bytes, SystemPluginMeta.class);
            }
        }
    }

    private static void validateMeta(SystemPluginMeta meta, File jar) {
        if (meta == null) throw new IllegalArgumentException("System plugin metadata missing: " + jar.getName());
        require(meta.getId(), "id");
        require(meta.getName(), "name");
        require(meta.getVersion(), "version");
        require(meta.getMain(), "main");
        meta.setId(normalizeId(meta.getId(), "id"));
        if (!meta.getMain().matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+")) {
            throw new IllegalArgumentException("System plugin main must be a fully-qualified Java class name.");
        }
        if (meta.getEngineApi() == null || !XrossSystemPlugin.API_MAJOR.equals(meta.getEngineApi().trim())) {
            throw new IllegalArgumentException("Unsupported system plugin engineApi: " + meta.getEngineApi()
                    + " (expected " + XrossSystemPlugin.API_MAJOR + ")");
        }
        String[] requires = meta.getRequires();
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String dependency : requires) {
            String id = normalizeId(dependency, "requires");
            if (!normalized.add(id)) {
                throw new IllegalArgumentException("Duplicate system plugin dependency '" + id + "' in " + meta.getId());
            }
        }
        meta.setRequires(normalized.toArray(String[]::new));
    }

    private static String normalizeId(String value, String field) {
        require(value, field);
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9][a-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid system plugin " + field + ": " + value);
        }
        return normalized;
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("System plugin metadata field is required: " + field);
        }
    }

    private static boolean isSafeJar(File file) {
        if (file == null || !file.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) return false;
        Path path = file.toPath();
        return Files.isRegularFile(path) && !Files.isSymbolicLink(path)
                && file.length() > 0L && file.length() <= MAX_JAR_BYTES;
    }

    private LoadedSystemPlugin findLoaded(String id) {
        return loaded.stream().filter(entry -> entry.meta().getId().equals(id)).findFirst().orElse(null);
    }

    private static boolean sameFile(File left, File right) {
        return left.toPath().toAbsolutePath().normalize().equals(right.toPath().toAbsolutePath().normalize());
    }

    private static Path copySnapshot(Path source, String label, String expectedFingerprint) throws Exception {
        Path copy = Files.createTempFile("xross-system-" + label.replaceAll("[^A-Za-z0-9._-]", "_") + "-", ".jar");
        boolean success = false;
        try {
            Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING);
            String actual = PluginManager.calculateFingerprint(copy.toFile());
            if (!MessageDigest.isEqual(expectedFingerprint.getBytes(StandardCharsets.US_ASCII),
                    actual.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("System-plugin rollback snapshot fingerprint mismatch: " + label);
            }
            success = true;
            return copy;
        } finally {
            if (!success) Files.deleteIfExists(copy);
        }
    }

    private static void ensureMinimumGap(long startedNanos) {
        long remaining = PluginManager.MIN_SWAP_GAP_MILLIS - elapsedMillis(startedNanos);
        if (remaining <= 0L) return;
        try {
            Thread.sleep(remaining);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static String shortFingerprint(String fingerprint) {
        return fingerprint == null || fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12);
    }

    private static boolean isFatal(Throwable error) {
        return error instanceof VirtualMachineError
                || (error instanceof Error && "java.lang.ThreadDeath".equals(error.getClass().getName()));
    }

    private static void rethrowFatal(Throwable error) {
        if (error instanceof VirtualMachineError fatal) throw fatal;
        if (error instanceof Error fatal && "java.lang.ThreadDeath".equals(fatal.getClass().getName())) throw fatal;
    }

    private enum Visit { VISITING, DONE }

    private record Candidate(SystemPluginMeta meta, String fingerprint, File file) { }

    private record LoadedSystemPlugin(
            XrossSystemPlugin plugin,
            SystemPluginMeta meta,
            String fingerprint,
            File file,
            Path snapshot,
            PluginClassLoader loader
    ) { }

    public record LoadedSystemPluginInfo(SystemPluginMeta meta, String fingerprint, File file) { }
    public record DeferredSystemPlugin(SystemPluginMeta meta, String fingerprint, File file, String reason) { }
}
