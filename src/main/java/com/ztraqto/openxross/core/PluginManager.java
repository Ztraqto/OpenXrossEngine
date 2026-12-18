package com.ztraqto.openxross.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.plugin.PluginMeta;
import com.ztraqto.openxross.api.plugin.BatonPlugin;
import java.time.Duration;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.core.plugin.PluginClassLoader;
import com.ztraqto.openxross.core.security.SecureJson;
import com.ztraqto.openxross.service.CommandService;
import com.ztraqto.openxross.service.GuildSettingsService;
import com.ztraqto.openxross.service.LocaleService;
import com.ztraqto.openxross.service.UserSettingsService;
import com.ztraqto.openxross.service.XrossConsoleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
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
 * Loads trusted in-process Xross plugins and performs transactional hot swaps.
 *
 * <p>OpenXross 1.6 intentionally removed the per-plugin approval/permission
 * security model. Installing a JAR into {@code plugins/} is the trust decision.
 * The manager therefore focuses on fault isolation: immutable snapshots,
 * deterministic cleanup, minimum swap gaps and rollback.</p>
 */
public final class PluginManager {

    private static final Logger logger = LoggerFactory.getLogger(PluginManager.class);
    static final long RELOAD_DEBOUNCE_MILLIS = 1000L;
    static final long MIN_SWAP_GAP_MILLIS = 1000L;
    static final long TARGET_MAX_SWAP_MILLIS = 10_000L;
    private static final long MAX_PLUGIN_JAR_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_PLUGIN_METADATA_BYTES = 64 * 1024;

    private final XrossEngine engine;
    private final ObjectMapper jsonMapper = SecureJson.newMapper();
    private final XrossConsoleService consoleService;
    private final Path pluginDirectory;
    private final Map<String, XrossPlugin> plugins = new ConcurrentHashMap<>();
    private Map<String, com.ztraqto.openxross.api.plugin.SupervisorPluginState> pendingSupervisorState;
    private com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain supervisorDrain;
    private boolean supervisorRetired;
    private final java.util.Set<Path> supervisorDeferredSources = new java.util.HashSet<>();

    /** Freeze plugin lifecycle and admission before a prospective Supervisor handoff. */
    public synchronized com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain openSupervisorDrain() {
        requireNoSupervisorDrain();
        if (pendingSupervisorState != null) throw new IllegalStateException("Candidate state is still being restored");
        var participants = new java.util.ArrayList<com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain.Participant>();
        for (XrossPlugin plugin : getEnabledPlugins()) {
            if (!plugin.isBatonEnabled() || !(plugin instanceof com.ztraqto.openxross.api.plugin.SupervisorStateParticipant participant)) {
                throw new IllegalStateException("Every enabled plugin must support Baton and Supervisor handoff: " + plugin.getMeta().getId());
            }
            if (!plugin.getBatonWorkTracker().isAccepting()) throw new IllegalStateException("Plugin is already draining: " + plugin.getMeta().getId());
            participants.add(new com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain.Participant(plugin.getMeta().getId(), plugin.getBatonWorkTracker(), participant));
        }
        for (var item : participants) item.tracker().quiesce();
        try {
            supervisorDrain = new com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain(participants, this::releaseSupervisorDrain, this::commitSupervisorDrain);
            return supervisorDrain;
        } catch (RuntimeException | Error failure) {
            for (var item : participants) item.tracker().resume();
            throw failure;
        }
    }

    private synchronized void releaseSupervisorDrain(com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain drain) {
        if (supervisorDrain != drain) throw new IllegalStateException("Supervisor drain ownership changed");
        var deferred = List.copyOf(supervisorDeferredSources);
        supervisorDrain = null;
        supervisorDeferredSources.clear();
        try {
            for (Path source : deferred) {
                try { scheduleReload(source); }
                catch (RuntimeException failure) { logger.warn("Could not reschedule plugin update after Supervisor drain: {}", source, failure); }
            }
        } catch (Error failure) {
            supervisorDrain = drain;
            throw failure;
        }
    }

    private synchronized void commitSupervisorDrain(com.ztraqto.openxross.core.supervisor.SupervisorPluginDrain drain) {
        if (supervisorDrain != drain) throw new IllegalStateException("Supervisor drain ownership changed");
        supervisorDrain = null;
        try { unloadAll(); supervisorRetired = true; supervisorDeferredSources.clear(); }
        catch (RuntimeException | Error failure) { supervisorDrain = drain; throw failure; }
    }

    private void requireNoSupervisorDrain() {
        if (supervisorDrain != null || supervisorRetired) throw new IllegalStateException("Plugin lifecycle is frozen for Supervisor handoff");
    }

    public synchronized void prepareSupervisorState(byte[] encoded) throws java.io.IOException {
        requireNoSupervisorDrain();
        if (pendingSupervisorState != null || !plugins.isEmpty() || watchService != null) throw new IllegalStateException("Supervisor state must be prepared before loading plugins");
        pendingSupervisorState = new java.util.LinkedHashMap<>(com.ztraqto.openxross.core.supervisor.SupervisorHandoff.decode(encoded));
    }

    public synchronized void finishSupervisorStateRestore() {
        if (pendingSupervisorState == null) return;
        if (!pendingSupervisorState.isEmpty()) throw new IllegalStateException("Supervisor handoff participants did not load: " + pendingSupervisorState.keySet());
        pendingSupervisorState = null;
    }

    private boolean restoreSupervisorStateBeforeEnable(XrossPlugin plugin) throws Exception {
        if (pendingSupervisorState == null || !pendingSupervisorState.containsKey(plugin.getMeta().getId())) return false;
        if (!plugin.isBatonEnabled() || !(plugin instanceof com.ztraqto.openxross.api.plugin.SupervisorStateParticipant participant)) {
            throw new IllegalStateException("Supervisor state requires a Baton participant: " + plugin.getMeta().getId());
        }
        participant.restoreSupervisorState(pendingSupervisorState.get(plugin.getMeta().getId()));
        return true;
    }
    /** Snapshot of active plugins for diagnostics; no plugin lifecycle lock is held by callers. */
    public List<XrossPlugin> getEnabledPlugins() {
        return plugins.values().stream().filter(XrossPlugin::isEnabled)
                .sorted(Comparator.comparing(plugin -> plugin.getMeta().getId())).toList();
    }

    /** Capture opt-in plugin state under the lifecycle lock. The caller must perform the final drain before switching. */
    public synchronized byte[] snapshotSupervisorState() throws Exception {
        requireNoSupervisorDrain();
        Map<String, com.ztraqto.openxross.api.plugin.SupervisorStateParticipant> participants = new java.util.TreeMap<>();
        for (XrossPlugin plugin : getEnabledPlugins()) {
            if (plugin instanceof com.ztraqto.openxross.api.plugin.SupervisorStateParticipant participant) {
                if (!plugin.isBatonEnabled()) throw new IllegalStateException("Supervisor state participant requires Baton protocol 1: " + plugin.getMeta().getId());
                participants.put(plugin.getMeta().getId(), participant);
            }
        }
        return com.ztraqto.openxross.core.supervisor.SupervisorHandoff.capture(participants);
    }

    /** Restore into loaded, disabled candidate plugins; a failed candidate must be discarded. */
    public synchronized void restoreSupervisorState(byte[] encoded) throws Exception {
        requireNoSupervisorDrain();
        var states = com.ztraqto.openxross.core.supervisor.SupervisorHandoff.decode(encoded);
        Map<String, com.ztraqto.openxross.api.plugin.SupervisorStateParticipant> candidates = new java.util.TreeMap<>();
        for (String id : states.keySet()) {
            XrossPlugin plugin = plugins.get(id);
            if (plugin == null || plugin.isEnabled() || !plugin.isBatonEnabled() || !(plugin instanceof com.ztraqto.openxross.api.plugin.SupervisorStateParticipant participant)) {
                throw new IllegalStateException("Supervisor handoff requires a loaded, disabled Baton participant: " + id);
            }
            candidates.put(id, participant);
        }
        com.ztraqto.openxross.core.supervisor.SupervisorHandoff.restoreStates(states, candidates);
    }
    private final Map<String, PluginClassLoader> loaders = new ConcurrentHashMap<>();
    private final Map<String, String> loadedFingerprints = new ConcurrentHashMap<>();
    private final Map<String, File> loadedFiles = new ConcurrentHashMap<>();
    private final Map<String, Path> loadedSnapshots = new ConcurrentHashMap<>();
    private final Map<String, DeferredPlugin> deferredUpdates = new ConcurrentHashMap<>();
    private final Map<Path, ScheduledFuture<?>> scheduledReloads = new ConcurrentHashMap<>();

    private volatile WatchService watchService;
    private volatile ScheduledExecutorService reloadExecutor;
    private Thread watchThread;

    public PluginManager(XrossEngine engine) {
        this(engine, Path.of("plugins"));
    }

    PluginManager(XrossEngine engine, Path pluginDirectory) {
        this.engine = engine;
        this.pluginDirectory = pluginDirectory.toAbsolutePath().normalize();
        this.consoleService = engine.getServiceManager().getService(XrossConsoleService.class);
    }

    /** Inspect and load/update a plugin artifact without an approval step. */
    public synchronized void loadExternalPlugin(File jarFile) {
        if (supervisorDrain != null && jarFile != null) supervisorDeferredSources.add(jarFile.toPath().toAbsolutePath().normalize());
        requireNoSupervisorDrain();
        if (!isPluginJar(jarFile)) {
            logger.warn("Invalid plugin file: {}", jarFile);
            return;
        }

        Path inspected = null;
        try {
            String fingerprint = calculateFingerprint(jarFile);
            inspected = createVerifiedSnapshot(jarFile, "inspection", fingerprint);
            PluginMeta meta = loadMeta(inspected.toFile());
            validateMeta(meta, jarFile);
            PluginDescriptor descriptor = new PluginDescriptor(jarFile.getAbsoluteFile(), meta, fingerprint);
            Path sourcePath = jarFile.toPath().toAbsolutePath().normalize();
            for (var active : loadedFiles.entrySet()) {
                if (!active.getKey().equals(meta.getId())
                        && active.getValue().toPath().toAbsolutePath().normalize().equals(sourcePath)) {
                    throw new IllegalArgumentException("Changing plugin id at an active source path requires a restart.");
                }
            }

            if (fingerprint.equals(loadedFingerprints.get(meta.getId()))) {
                deferredUpdates.remove(meta.getId());
                return;
            }

            XrossPlugin current = plugins.get(meta.getId());
            if (current != null) {
                File currentSource = loadedFiles.get(meta.getId());
                if (currentSource != null
                        && !currentSource.toPath().toAbsolutePath().normalize()
                        .equals(jarFile.toPath().toAbsolutePath().normalize())) {
                    logger.error("Duplicate plugin id '{}' detected in {} and {}. Keeping the running artifact.",
                            meta.getId(), currentSource.getName(), jarFile.getName());
                    return;
                }

                if (!current.getMeta().isRuntimeOverwrite()) {
                    DeferredPlugin deferred = new DeferredPlugin(descriptor.jarFile(), descriptor.meta(), descriptor.fingerprint());
                    deferredUpdates.put(meta.getId(), deferred);
                    logger.info("Plugin {} changed to v{} [{}], but the running v{} has runtimeOverwrite=false. "
                                    + "The new artifact will be used after the next Bot restart.",
                            meta.getId(), meta.getVersion(), shortFingerprint(fingerprint), current.getMeta().getVersion());
                    sendNotice("プラグイン `" + meta.getId() + "` v" + meta.getVersion()
                            + " を検出しましたが、現在の v" + current.getMeta().getVersion()
                            + " は実行中の上書きを許可していません。次回再起動時に反映します。");
                    return;
                }
            }

            activateDescriptor(descriptor);
        } catch (Throwable error) {
            logger.error("Failed to inspect plugin: " + jarFile.getName(), error);
            rethrowFatal(error);
        } finally {
            deleteSnapshot("inspection", inspected);
        }
    }

    public List<LoadedPlugin> getLoadedPlugins() {
        return plugins.entrySet().stream()
                .map(entry -> new LoadedPlugin(
                        entry.getValue().getMeta(),
                        loadedFingerprints.get(entry.getKey()),
                        loadedFiles.get(entry.getKey()),
                        entry.getValue().isEnabled()
                ))
                .sorted(Comparator.comparing(plugin -> plugin.meta().getId()))
                .toList();
    }

    public List<DeferredPlugin> getDeferredUpdates() {
        return deferredUpdates.values().stream()
                .sorted(Comparator.comparing(plugin -> plugin.meta().getId()))
                .toList();
    }

    public synchronized void enablePlugin(String pluginId) {
        requireNoSupervisorDrain();
        XrossPlugin plugin = plugins.get(pluginId);
        if (plugin == null || plugin.isEnabled()) {
            return;
        }

        try {
            LocaleService localeService = engine.getServiceManager().getService(LocaleService.class);
            if (localeService != null) {
                localeService.loadPluginLocales(plugin);
            }
            if (plugin.isBatonEnabled()) plugin.getBatonWorkTracker().resume();
            try (var scope = plugin.isBatonEnabled()
                    ? com.ztraqto.openxross.api.plugin.BatonTasks.enter(plugin.getBatonWorkTracker()) : null) {
                plugin.setEnabled(true);
            }
            engine.getPluginBus().register(plugin);
            logger.info("Enabled plugin: {}", plugin.getMeta().getName());
        } catch (Throwable error) {
            logger.error("Error enabling plugin: " + pluginId, error);
            if (plugin.isBatonEnabled()) {
                // The load transaction must drain partial onEnable work before cleanup/rollback.
                rethrowFatal(error);
                throw new IllegalStateException("Baton enable failed: " + pluginId, error);
            }
            engine.getPluginBus().unregister(plugin);
            if (plugin.isEnabled()) {
                try {
                    plugin.setEnabled(false);
                } catch (Throwable disableError) {
                    logger.error("Error rolling back plugin enable: " + pluginId, disableError);
                }
            }
            cleanupPluginResources(plugin);
            rethrowFatal(error);
        }
    }

    public synchronized void disablePlugin(String pluginId) {
        requireNoSupervisorDrain();
        XrossPlugin plugin = plugins.get(pluginId);
        if (plugin == null) {
            return;
        }
        if (plugin.isBatonEnabled() && !quiesceBaton(plugin))
            throw new IllegalStateException("Baton still has active work: " + pluginId);

        engine.getPluginBus().unregister(plugin);
        Throwable fatal = null;
        if (plugin.isEnabled()) {
            try {
                plugin.setEnabled(false);
            } catch (Throwable error) {
                logger.error("Error disabling plugin: " + pluginId, error);
                if (isFatal(error)) fatal = error;
            }
        }
        cleanupPluginResources(plugin);
        logger.info("Disabled plugin: {}", plugin.getMeta().getName());
        if (fatal != null) rethrowFatal(fatal);
    }

    public synchronized void unloadPlugin(String pluginId) {
        requireNoSupervisorDrain();
        XrossPlugin plugin = plugins.get(pluginId);
        if (plugin == null) {
            return;
        }
        if (plugin.isBatonEnabled() && !quiesceBaton(plugin))
            throw new IllegalStateException("Baton still has active work: " + pluginId);

        logger.info("Unloading plugin: {}", pluginId);
        Throwable fatal = null;
        try {
            disablePlugin(pluginId);
        } catch (Throwable error) {
            if (isFatal(error)) fatal = error;
        }

        plugin.getBatonWorkTracker().retire();
        plugins.remove(pluginId, plugin);
        loadedFingerprints.remove(pluginId);
        loadedFiles.remove(pluginId);
        try {
            plugin.onUnload();
        } catch (Throwable error) {
            logger.error("Error in onUnload: " + pluginId, error);
            if (isFatal(error)) fatal = error;
        } finally {
            try {
                plugin.releaseManagedResources();
            } catch (Throwable error) {
                logger.error("Error releasing managed resources for " + pluginId, error);
                if (isFatal(error)) fatal = error;
            }
        }

        unregisterSettingOwners(plugin.getMeta().getId());
        closeLoader(pluginId, loaders.remove(pluginId));
        deleteSnapshot(pluginId, loadedSnapshots.remove(pluginId));
        if (fatal != null) rethrowFatal(fatal);
    }

    public int scanDirectory() {
        File directory = pluginDirectory.toFile();
        if (!directory.exists() && !directory.mkdirs()) {
            logger.error("Could not create plugin directory: {}", directory.getAbsolutePath());
            return 0;
        }
        File[] files = directory.listFiles((ignored, name) -> name.toLowerCase(Locale.ROOT).endsWith(".jar"));
        if (files == null) {
            return 0;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (File file : files) {
            loadExternalPlugin(file);
        }
        return files.length;
    }

    public void loadAll() {
        scanDirectory();
    }

    public synchronized void startWatching() throws IOException {
        requireNoSupervisorDrain();
        if (watchService != null) {
            return;
        }
        ensurePluginDirectory(pluginDirectory);
        WatchService watcher = FileSystems.getDefault().newWatchService();
        pluginDirectory.register(
                watcher,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_DELETE
        );
        watchService = watcher;
        reloadExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Xross-Plugin-Reload");
            thread.setDaemon(true);
            return thread;
        });
        watchThread = new Thread(() -> watchLoop(watcher), "Xross-Plugin-Watcher");
        watchThread.setDaemon(true);
        watchThread.start();
        logger.info("Watching external plugin directory: {}", pluginDirectory);
    }

    static void ensurePluginDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            Files.createDirectories(directory);
        }
    }

    public synchronized void stopWatching() {
        WatchService watcher = watchService;
        watchService = null;
        if (watcher != null) {
            try {
                watcher.close();
            } catch (IOException exception) {
                logger.warn("Could not close plugin directory watcher.", exception);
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

    public synchronized void unloadAll() {
        if (supervisorRetired && supervisorDrain == null && plugins.isEmpty()) { stopWatching(); pendingSupervisorState = null; return; }
        requireNoSupervisorDrain();
        stopWatching();
        for (String pluginId : List.copyOf(plugins.keySet())) {
            unloadPlugin(pluginId);
        }
        deferredUpdates.clear();
        synchronized (this) { pendingSupervisorState = null; }
    }

    private void activateDescriptor(PluginDescriptor descriptor) throws Exception {
        StagedPlugin candidate = stageDescriptor(descriptor, "candidate");
        PluginDescriptor previous = currentDescriptor(descriptor.meta().getId());
        if (previous == null) {
            if (!loadStagedPlugin(candidate)) {
                deleteSnapshot(descriptor.meta().getId(), candidate.snapshot());
            }
            return;
        }

        hotSwap(previous, candidate);
    }

    private void hotSwap(PluginDescriptor previous, StagedPlugin candidate) throws Exception {
        String pluginId = previous.meta().getId();
        XrossPlugin running = plugins.get(pluginId);
        boolean baton = previous.meta().getBatonProtocol() == 1;
        if (baton != (candidate.descriptor().meta().getBatonProtocol() == 1)) {
            deleteSnapshot(pluginId, candidate.snapshot());
            throw new IllegalArgumentException("Changing Baton protocol requires a restart: " + pluginId);
        }
        Path currentSnapshot = loadedSnapshots.get(pluginId);
        if (currentSnapshot == null || !Files.isRegularFile(currentSnapshot)) {
            deleteSnapshot(pluginId, candidate.snapshot());
            throw new IllegalStateException("Running plugin has no verified rollback snapshot: " + pluginId);
        }

        Path rollbackSnapshot = copySnapshot(currentSnapshot, pluginId + "-rollback", previous.fingerprint());
        long swapStart = System.nanoTime();
        logger.info("Hot updating plugin {} v{} [{}] -> v{} [{}]. Runtime gap target: {}-{} ms.",
                pluginId,
                previous.meta().getVersion(), shortFingerprint(previous.fingerprint()),
                candidate.descriptor().meta().getVersion(), shortFingerprint(candidate.descriptor().fingerprint()),
                MIN_SWAP_GAP_MILLIS, TARGET_MAX_SWAP_MILLIS);

        boolean candidateLoaded = false;
        try {
            if (baton) preflightBaton(candidate);
            if (baton && !quiesceBaton(running)) {
                logger.warn("Baton drain failed; retaining old plugin {} without unloading.", pluginId);
                return;
            }
            unloadPlugin(pluginId);
            long oldStopped = System.nanoTime();
            if (!baton) ensureMinimumGap(oldStopped);
            candidateLoaded = loadStagedPlugin(candidate);
            if (candidateLoaded) {
                if (baton && !recordBatonAcceptance(candidate.descriptor())) return;
                deferredUpdates.remove(pluginId);
                long elapsed = elapsedMillis(swapStart);
                logger.info("Plugin {} hot update completed in {} ms.", pluginId, elapsed);
                if (elapsed > TARGET_MAX_SWAP_MILLIS) {
                    logger.warn("Plugin {} hot update exceeded the {} ms target ({} ms). Plugin lifecycle methods should return promptly.",
                            pluginId, TARGET_MAX_SWAP_MILLIS, elapsed);
                }
                sendNotice("プラグイン `" + pluginId + "` を v"
                        + candidate.descriptor().meta().getVersion() + " へ実行中に更新しました（" + elapsed + "ms）。");
                return;
            }

            logger.warn("Plugin {} update failed; restoring verified v{} snapshot.", pluginId, previous.meta().getVersion());
            long failedCandidateStopped = System.nanoTime();
            ensureMinimumGap(failedCandidateStopped);
            try {
                if (candidate.descriptor().fingerprint().equals(calculateFingerprint(previous.jarFile()))) {
                    restoreSourceArtifact(rollbackSnapshot, previous.jarFile(), previous.fingerprint());
                } else {
                    logger.warn("Source JAR changed again during update; preserving newer upload for {}.", pluginId);
                }
            } catch (Throwable restoreFileError) {
                logger.error("Plugin {} is rolling back in memory, but the source JAR could not be restored. "
                                + "The next restart may retry the broken artifact.", pluginId, restoreFileError);
                rethrowFatal(restoreFileError);
            }
            StagedPlugin rollback = new StagedPlugin(previous, rollbackSnapshot);
            rollbackSnapshot = null; // ownership transferred to loadStagedPlugin
            if (!loadStagedPlugin(rollback)) {
                logger.error("CRITICAL: Failed to restore previous plugin {} v{} after hot-update failure.",
                        pluginId, previous.meta().getVersion());
                sendNotice("⚠️ プラグイン `" + pluginId + "` の更新とロールバックの両方に失敗しました。ログを確認してください。");
            } else {
                long elapsed = elapsedMillis(swapStart);
                logger.info("Plugin {} rollback completed in {} ms; v{} is running again.",
                        pluginId, elapsed, previous.meta().getVersion());
                sendNotice("プラグイン `" + pluginId + "` の新しい版の起動に失敗したため、v"
                        + previous.meta().getVersion() + " へ自動ロールバックしました。");
            }
        } finally {
            if (!candidateLoaded && !candidate.snapshot().equals(loadedSnapshots.get(pluginId))) {
                // loadStagedPlugin deletes a failed candidate snapshot, but this is
                // harmless and also covers failures before it acquired ownership.
                deleteSnapshot(pluginId, candidate.snapshot());
            }
            deleteSnapshot(pluginId, rollbackSnapshot);
        }
    }

    private boolean recordBatonAcceptance(PluginDescriptor descriptor) {
        if (!descriptor.jarFile().toPath().toAbsolutePath().normalize().getParent().equals(pluginDirectory)) return true;
        Path runtime = pluginDirectory.getParent();
        Path baseline = null;
        for (String filename : List.of("SUPERVISOR_SHA256SUMS.txt", "ASHIKA_SHA256SUMS.txt", "SHA256SUMS.txt")) {
            Path path = runtime.resolve(filename);
            if (Files.isRegularFile(path)) { baseline = path; break; }
        }
        if (baseline == null) return true; // Standalone OXE has no supervisor integrity manifest.
        try {
            com.ztraqto.openxross.core.plugin.BatonPaths.requireNoLinks(descriptor.jarFile().toPath());
            com.ztraqto.openxross.core.plugin.BatonPaths.requireNoLinks(baseline);
            if (Files.isSymbolicLink(baseline)) throw new IOException("Baseline manifest must not be a symbolic link");
            new com.ztraqto.openxross.core.plugin.BatonAcceptanceStore(runtime).accept(
                    descriptor.jarFile().getName(), descriptor.meta().getId(), descriptor.fingerprint(),
                    calculateFingerprint(baseline.toFile()));
            return true;
        } catch (Exception failure) {
            logger.error("Baton activated {}, but restart integrity journal could not be committed.",
                    descriptor.meta().getId(), failure);
            sendNotice("⚠️ 新版は稼働していますがBaton更新の整合性記録を保存できませんでした。再起動前にログを確認してください。");
            return false;
        }
    }

    private void preflightBaton(StagedPlugin staged) throws Exception {
        PluginMeta meta = staged.descriptor().meta();
        try (var loader = new PluginClassLoader(new URL[]{staged.snapshot().toUri().toURL()},
                getClass().getClassLoader(), meta.getMain(), meta.getBatonOwnedPackages())) {
            Class<?> main = Class.forName(meta.getMain(), false, loader);
            if (main.getClassLoader() != loader || !XrossPlugin.class.isAssignableFrom(main)
                    || !BatonPlugin.class.isAssignableFrom(main))
                throw new IllegalArgumentException("Baton requires an isolated XrossPlugin implementing BatonPlugin.");
            main.getConstructor();
        }
    }

    private StagedPlugin stageDescriptor(PluginDescriptor descriptor, String label) throws Exception {
        Path snapshot = createVerifiedSnapshot(
                descriptor.jarFile(),
                descriptor.meta().getId() + "-" + label,
                descriptor.fingerprint()
        );
        try {
            PluginMeta snapshotMeta = loadMeta(snapshot.toFile());
            validateMeta(snapshotMeta, descriptor.jarFile());
            if (!descriptor.meta().getId().equals(snapshotMeta.getId())
                    || !descriptor.meta().getVersion().equals(snapshotMeta.getVersion())
                    || !descriptor.meta().getMain().equals(snapshotMeta.getMain())) {
                throw new SecurityException("Plugin metadata changed while staging: " + descriptor.meta().getId());
            }
            PluginDescriptor stagedDescriptor = new PluginDescriptor(
                    descriptor.jarFile(), snapshotMeta, descriptor.fingerprint());
            return new StagedPlugin(stagedDescriptor, snapshot);
        } catch (Throwable error) {
            deleteSnapshot(descriptor.meta().getId(), snapshot);
            throw error;
        }
    }

    private PluginDescriptor currentDescriptor(String pluginId) {
        XrossPlugin plugin = plugins.get(pluginId);
        File file = loadedFiles.get(pluginId);
        String fingerprint = loadedFingerprints.get(pluginId);
        if (plugin == null || file == null || fingerprint == null) {
            return null;
        }
        return new PluginDescriptor(file, plugin.getMeta(), fingerprint);
    }

    private boolean loadStagedPlugin(StagedPlugin staged) {
        PluginDescriptor descriptor = staged.descriptor();
        PluginClassLoader loader = null;
        XrossPlugin plugin = null;
        boolean transferred = false;
        try {
            PluginMeta meta = descriptor.meta();
            Path snapshot = staged.snapshot();
            String snapshotFingerprint = calculateFingerprint(snapshot.toFile());
            if (!MessageDigest.isEqual(
                    descriptor.fingerprint().getBytes(StandardCharsets.US_ASCII),
                    snapshotFingerprint.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("Staged plugin fingerprint mismatch: " + meta.getId());
            }

            logger.info("Loading plugin: {} v{} [{}]", meta.getName(), meta.getVersion(), shortFingerprint(descriptor.fingerprint()));
            loader = new PluginClassLoader(new URL[]{snapshot.toUri().toURL()}, getClass().getClassLoader(),
                    meta.getBatonProtocol() == 1 ? meta.getMain() : null, meta.getBatonOwnedPackages());
            Class<?> mainClass = Class.forName(meta.getMain(), true, loader);
            if (meta.getBatonProtocol() == 1 && (mainClass.getClassLoader() != loader
                    || !BatonPlugin.class.isAssignableFrom(mainClass))) {
                throw new IllegalArgumentException("Baton main must be isolated and implement BatonPlugin.");
            }
            if (!XrossPlugin.class.isAssignableFrom(mainClass)) {
                throw new IllegalArgumentException("Main class does not extend XrossPlugin: " + meta.getMain());
            }

            plugin = (XrossPlugin) mainClass.getDeclaredConstructor().newInstance();
            plugin.init(engine, meta);
            plugins.put(meta.getId(), plugin);
            loaders.put(meta.getId(), loader);
            loadedFingerprints.put(meta.getId(), descriptor.fingerprint());
            loadedFiles.put(meta.getId(), descriptor.jarFile());
            loadedSnapshots.put(meta.getId(), snapshot);
            transferred = true;
            loader = null;

            try (var scope = plugin.isBatonEnabled()
                    ? com.ztraqto.openxross.api.plugin.BatonTasks.enter(plugin.getBatonWorkTracker()) : null) {
                plugin.onLoad();
            }
            boolean restoredSupervisorState = restoreSupervisorStateBeforeEnable(plugin);
            enablePlugin(meta.getId());
            if (!plugin.isEnabled()) {
                throw new IllegalStateException("Plugin did not enable successfully: " + meta.getId());
            }
            if (restoredSupervisorState) pendingSupervisorState.remove(meta.getId());
            return true;
        } catch (Throwable error) {
            logger.error("Failed to load plugin: " + descriptor.jarFile().getName(), error);
            if (plugin instanceof BatonPlugin && !quiesceBaton(plugin)) {
                // Keep ownership of loader/snapshot/resources while callbacks may still be using them.
                throw new IllegalStateException("Failed candidate could not drain; automatic rollback suspended.", error);
            }
            cleanupFailedLoad(plugin, loader, descriptor.meta());
            if (!transferred) {
                deleteSnapshot(descriptor.meta().getId(), staged.snapshot());
            }
            rethrowFatal(error);
            return false;
        }
    }

    private boolean quiesceBaton(XrossPlugin plugin) {
        var tracker = plugin.getBatonWorkTracker();
        boolean wasAccepting = tracker.isAccepting();
        tracker.quiesce();
        try {
            if (wasAccepting) ((BatonPlugin) plugin).onBatonQuiesce();
            if (tracker.awaitIdle(Duration.ofMillis(plugin.getMeta().getBatonDrainTimeoutMillis()))) return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            rethrowFatal(error);
            logger.error("Baton quiesce failed for {}", plugin.getMeta().getId(), error);
        }
        // Remain quiesced: a failing stop hook cannot safely restart producers automatically.
        return false;
    }

    static Path createVerifiedSnapshot(File jarFile, String pluginId, String fingerprint) throws Exception {
        if (!isPluginJar(jarFile)) {
            throw new SecurityException("Plugin artifact is no longer a safe regular JAR: " + jarFile.getName());
        }

        Path snapshot = Files.createTempFile("xross-plugin-" + sanitizeTempId(pluginId) + "-", ".jar");
        boolean complete = false;
        try (InputStream input = Files.newInputStream(jarFile.toPath());
             OutputStream output = Files.newOutputStream(snapshot)) {
            byte[] buffer = new byte[8192];
            long total = 0L;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                total += read;
                if (total > MAX_PLUGIN_JAR_BYTES) {
                    throw new SecurityException("Plugin JAR exceeds " + MAX_PLUGIN_JAR_BYTES + " bytes.");
                }
                output.write(buffer, 0, read);
            }
            complete = true;
        } finally {
            if (!complete) Files.deleteIfExists(snapshot);
        }

        try {
            String currentFingerprint = calculateFingerprint(snapshot.toFile());
            if (!MessageDigest.isEqual(
                    fingerprint.getBytes(StandardCharsets.US_ASCII),
                    currentFingerprint.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("Plugin artifact changed while it was being staged; retry after the file becomes stable: " + pluginId);
            }
            validateArchive(snapshot);
            return snapshot;
        } catch (Throwable error) {
            Files.deleteIfExists(snapshot);
            if (error instanceof Exception exception) throw exception;
            throw error;
        }
    }

    static void restoreSourceArtifact(Path snapshot, File sourceFile, String expectedFingerprint) throws Exception {
        if (snapshot == null || sourceFile == null) return;
        Path source = sourceFile.toPath().toAbsolutePath().normalize();
        Path parent = source.getParent();
        if (parent == null) throw new IOException("Plugin source path has no parent: " + source);
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, source.getFileName() + ".rollback-", ".jar");
        boolean moved = false;
        try {
            Files.copy(snapshot, temporary, StandardCopyOption.REPLACE_EXISTING);
            String copied = calculateFingerprint(temporary.toFile());
            if (!MessageDigest.isEqual(expectedFingerprint.getBytes(StandardCharsets.US_ASCII),
                    copied.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("Rollback source fingerprint mismatch: " + source.getFileName());
            }
            try {
                Files.move(temporary, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, source, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) Files.deleteIfExists(temporary);
        }
    }

    private static void validateArchive(Path snapshot) throws Exception {
        try (JarFile archive = new JarFile(snapshot.toFile())) {
            int manifestCount = 0;
            var names = new java.util.HashSet<String>();
            long expanded = 0;
            byte[] buffer = new byte[8192];
            var entries = archive.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!names.add(name) || names.size() > 100_000 || name.contains("\\")
                        || name.startsWith("/") || Arrays.asList(name.split("/")).contains("..")) {
                    throw new SecurityException("Unsafe or duplicate plugin archive entry: " + name);
                }
                // Read every entry before unloading the old instance. ZIP central directories alone
                // do not prove a copied archive has intact compressed data or matching CRC values.
                var crc = new java.util.zip.CRC32();
                long entryBytes = 0;
                try (InputStream input = archive.getInputStream(entry)) {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        entryBytes += read;
                        expanded += read;
                        if (entryBytes > MAX_PLUGIN_JAR_BYTES || expanded > 512L * 1024 * 1024)
                            throw new SecurityException("Plugin archive expanded size exceeds limit.");
                        crc.update(buffer, 0, read);
                    }
                }
                if (entry.getCrc() != crc.getValue() || entry.getSize() != entryBytes)
                    throw new SecurityException("Corrupt plugin archive entry: " + name);
                if ("META-INF/MANIFEST.MF".equalsIgnoreCase(entry.getName())) {
                    if (!"META-INF/MANIFEST.MF".equals(entry.getName()) || ++manifestCount > 1) {
                        throw new SecurityException("Plugin requires a single canonical META-INF/MANIFEST.MF entry.");
                    }
                }
                if ("META-INF/INDEX.LIST".equalsIgnoreCase(entry.getName())) {
                    throw new SecurityException("Plugin JAR indexes are forbidden because they can load external archives.");
                }
            }
            java.util.jar.Manifest manifest = null;
            var manifestEntry = archive.getJarEntry("META-INF/MANIFEST.MF");
            if (manifestEntry != null) {
                try (InputStream input = archive.getInputStream(manifestEntry)) {
                    byte[] bytes = input.readNBytes(MAX_PLUGIN_METADATA_BYTES + 1);
                    if (bytes.length > MAX_PLUGIN_METADATA_BYTES) {
                        throw new SecurityException("Plugin manifest exceeds the metadata size limit.");
                    }
                    manifest = new java.util.jar.Manifest(new java.io.ByteArrayInputStream(bytes));
                }
            }
            String classPath = manifest == null ? null
                    : manifest.getMainAttributes().getValue(java.util.jar.Attributes.Name.CLASS_PATH);
            if (classPath != null && !classPath.isBlank()) {
                throw new SecurityException("Plugin manifest Class-Path is forbidden; package dependencies inside the plugin JAR.");
            }
        }
    }

    private PluginMeta loadMeta(File jarFile) throws Exception {
        try (JarFile jar = new JarFile(jarFile)) {
            JarEntry entry = jar.getJarEntry("plugin.json");
            if (entry == null) {
                throw new IllegalArgumentException("plugin.json not found in " + jarFile.getName());
            }
            try (InputStream input = jar.getInputStream(entry)) {
                byte[] metadata = input.readNBytes(MAX_PLUGIN_METADATA_BYTES + 1);
                if (metadata.length > MAX_PLUGIN_METADATA_BYTES) {
                    throw new IllegalArgumentException("plugin.json exceeds " + MAX_PLUGIN_METADATA_BYTES + " bytes.");
                }
                return jsonMapper.readValue(metadata, PluginMeta.class);
            }
        }
    }

    private static String shortFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) return "unknown";
        return fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12);
    }

    static String calculateFingerprint(File jarFile) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(jarFile.toPath())) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean isPluginJar(File file) {
        if (file == null || !file.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) return false;
        Path path = file.toPath();
        long size = file.length();
        return Files.isRegularFile(path) && !Files.isSymbolicLink(path) && size > 0L && size <= MAX_PLUGIN_JAR_BYTES;
    }

    private static void validateMeta(PluginMeta meta, File jarFile) {
        if (meta == null) throw new IllegalArgumentException("Plugin metadata is missing in " + jarFile.getName());
        if (meta.getBatonProtocol() < 0 || meta.getBatonProtocol() > 1)
            throw new IllegalArgumentException("Unsupported Baton protocol.");
        if (meta.getBatonDrainTimeoutMillis() < 1 || meta.getBatonDrainTimeoutMillis() > 300_000)
            throw new IllegalArgumentException("Baton drain timeout must be 1..300000 ms.");
        if (meta.getBatonProtocol() == 1 && !meta.isRuntimeOverwrite())
            throw new IllegalArgumentException("Baton requires runtimeOverwrite=true.");
        if (meta.getBatonOwnedPackages().length > 32) throw new IllegalArgumentException("Too many Baton owned packages.");
        for (String prefix : meta.getBatonOwnedPackages()) {
            if (prefix == null || prefix.length() > 255
                    || !prefix.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+"))
                throw new IllegalArgumentException("Invalid Baton owned package.");
        }
        requireMetaValue(meta.getId(), "id");
        requireMetaValue(meta.getName(), "name");
        requireMetaValue(meta.getVersion(), "version");
        requireMetaValue(meta.getMain(), "main");
        if (!meta.getId().matches("[a-z0-9][a-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Plugin id must use lowercase letters, numbers, '.', '_' or '-'.");
        }
        if (meta.getName().length() > 100) throw new IllegalArgumentException("Plugin name must not exceed 100 characters.");
        if (meta.getVersion().length() > 64) throw new IllegalArgumentException("Plugin version must not exceed 64 characters.");
        if (meta.getMain().length() > 255
                || !meta.getMain().matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+")) {
            throw new IllegalArgumentException("Plugin main must be a valid fully-qualified Java class name.");
        }
    }

    private static void requireMetaValue(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Plugin metadata field '" + name + "' is required.");
        }
    }

    private void cleanupPluginResources(XrossPlugin plugin) {
        if (plugin == null || plugin.getMeta() == null) return;
        String pluginId = plugin.getMeta().getId();
        try {
            CommandService commandService = engine.getServiceManager().getService(CommandService.class);
            if (commandService != null) commandService.unregisterAll(plugin);
        } catch (Throwable error) {
            logger.error("Failed to unregister commands for {}.", pluginId, error);
        }
        try {
            LocaleService localeService = engine.getServiceManager().getService(LocaleService.class);
            if (localeService != null) localeService.unloadPluginLocales(pluginId);
        } catch (Throwable error) {
            logger.error("Failed to unload locales for {}.", pluginId, error);
        }
        try {
            GuildSettingsService guildSettingsService = engine.getServiceManager().getService(GuildSettingsService.class);
            if (guildSettingsService != null) guildSettingsService.unregisterListeners(pluginId);
        } catch (Throwable error) {
            logger.error("Failed to unregister guild-setting listeners for {}.", pluginId, error);
        }
        try {
            UserSettingsService userSettingsService = engine.getServiceManager().getService(UserSettingsService.class);
            if (userSettingsService != null) userSettingsService.unregisterListeners(pluginId);
        } catch (Throwable error) {
            logger.error("Failed to unregister user-setting listeners for {}.", pluginId, error);
        }
        try {
            plugin.releaseManagedResources();
        } catch (Throwable error) {
            logger.error("Failed to release managed resources for {}.", pluginId, error);
        }
    }

    private void cleanupFailedLoad(XrossPlugin plugin, PluginClassLoader unregisteredLoader, PluginMeta meta) {
        Path failedSnapshot = null;
        String pluginId = meta != null ? meta.getId() : "unknown";
        if (plugin != null) {
            plugin.getBatonWorkTracker().retire();
            try {
                if (plugin.isEnabled()) plugin.setEnabled(false);
                else if (plugin.isBatonEnabled()) plugin.onDisable();
            } catch (Throwable error) {
                logger.error("Failed to disable plugin after load failure: {}", pluginId, error);
            }
            cleanupPluginResources(plugin);
            try {
                plugin.onUnload();
            } catch (Throwable error) {
                logger.error("Failed to run onUnload after load failure: {}", pluginId, error);
            }
        }
        if (meta != null) {
            unregisterSettingOwners(pluginId);
            if (plugin == null) plugins.remove(pluginId);
            else plugins.remove(pluginId, plugin);
            loadedFingerprints.remove(pluginId);
            loadedFiles.remove(pluginId);
            failedSnapshot = loadedSnapshots.remove(pluginId);
            PluginClassLoader registeredLoader = loaders.remove(pluginId);
            if (unregisteredLoader == null) unregisteredLoader = registeredLoader;
            else if (registeredLoader != unregisteredLoader) closeLoader(pluginId, registeredLoader);
        }
        closeLoader(pluginId, unregisteredLoader);
        deleteSnapshot(pluginId, failedSnapshot);
    }

    private void unregisterSettingOwners(String pluginId) {
        try {
            GuildSettingsService service = engine.getServiceManager().getService(GuildSettingsService.class);
            if (service != null) service.unregisterOwner(pluginId);
        } catch (Throwable error) {
            logger.error("Failed to unregister guild settings owned by {}.", pluginId, error);
        }
        try {
            UserSettingsService service = engine.getServiceManager().getService(UserSettingsService.class);
            if (service != null) service.unregisterOwner(pluginId);
        } catch (Throwable error) {
            logger.error("Failed to unregister user settings owned by {}.", pluginId, error);
        }
    }

    private void closeLoader(String pluginId, PluginClassLoader loader) {
        if (loader == null) return;
        try {
            loader.close();
        } catch (Throwable error) {
            logger.error("Error closing ClassLoader for " + pluginId, error);
        }
    }

    static void deleteSnapshot(String pluginId, Path snapshot) {
        if (snapshot == null) return;
        try {
            Files.deleteIfExists(snapshot);
        } catch (IOException exception) {
            logger.warn("Could not delete private plugin snapshot for {}.", pluginId, exception);
        }
    }

    private static Path copySnapshot(Path source, String label, String expectedFingerprint) throws Exception {
        Path copy = Files.createTempFile("xross-plugin-" + sanitizeTempId(label) + "-", ".jar");
        boolean success = false;
        try {
            Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING);
            String copiedFingerprint = calculateFingerprint(copy.toFile());
            if (!MessageDigest.isEqual(
                    expectedFingerprint.getBytes(StandardCharsets.US_ASCII),
                    copiedFingerprint.getBytes(StandardCharsets.US_ASCII))) {
                throw new SecurityException("Rollback snapshot fingerprint mismatch: " + label);
            }
            success = true;
            return copy;
        } finally {
            if (!success) Files.deleteIfExists(copy);
        }
    }

    private void watchLoop(WatchService watcher) {
        try {
            while (watchService == watcher) {
                WatchKey key = watcher.take();
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        try (var files = Files.list(pluginDirectory)) {
                            files.forEach(this::scheduleReload);
                        } catch (IOException failure) {
                            logger.warn("Could not rescan plugins after watcher overflow.", failure);
                        }
                        continue;
                    }
                    Object context = event.context();
                    if (context instanceof Path relativePath) {
                        scheduleReload(pluginDirectory.resolve(relativePath).normalize());
                    }
                }
                if (!key.reset()) break;
            }
        } catch (ClosedWatchServiceException ignored) {
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            logger.error("Plugin directory watcher failed.", error);
            rethrowFatal(error);
        }
    }

    private void scheduleReload(Path path) {
        if (!path.startsWith(pluginDirectory)
                || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return;
        }
        ScheduledExecutorService executor = reloadExecutor;
        if (executor == null || executor.isShutdown()) return;
        var own = new java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>>();
        ScheduledFuture<?> scheduled = executor.schedule(() -> {
            scheduledReloads.remove(path, own.get());
            if (waitUntilStable(path)) loadExternalPlugin(path.toFile());
        }, RELOAD_DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
        own.set(scheduled);
        ScheduledFuture<?> previous = scheduledReloads.put(path, scheduled);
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
        } catch (IOException exception) {
            logger.warn("Could not inspect changed plugin file: {}", path, exception);
        }
        logger.warn("Plugin file did not become stable in time: {}", path);
        return false;
    }

    private static void ensureMinimumGap(long swapStartNanos) {
        long elapsed = elapsedMillis(swapStartNanos);
        long remaining = MIN_SWAP_GAP_MILLIS - elapsed;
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

    private static String sanitizeTempId(String value) {
        String safe = value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() < 3 ? (safe + "___").substring(0, 3) : safe;
    }

    private void sendNotice(String message) {
        if (consoleService != null) {
            try {
                consoleService.sendNotice(message);
            } catch (Throwable error) {
                logger.debug("Could not send plugin lifecycle notice.", error);
            }
        }
    }

    private static boolean isFatal(Throwable error) {
        return error instanceof VirtualMachineError
                || (error instanceof Error && "java.lang.ThreadDeath".equals(error.getClass().getName()));
    }

    private static void rethrowFatal(Throwable error) {
        if (error instanceof VirtualMachineError fatal) throw fatal;
        if (error instanceof Error fatal && "java.lang.ThreadDeath".equals(fatal.getClass().getName())) throw fatal;
    }

    private record PluginDescriptor(File jarFile, PluginMeta meta, String fingerprint) { }
    private record StagedPlugin(PluginDescriptor descriptor, Path snapshot) { }

    public record DeferredPlugin(File jarFile, PluginMeta meta, String fingerprint) { }
    public record LoadedPlugin(PluginMeta meta, String fingerprint, File jarFile, boolean enabled) { }
}
