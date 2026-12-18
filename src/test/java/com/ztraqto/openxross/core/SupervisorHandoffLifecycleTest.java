package com.ztraqto.openxross.core;

import com.ztraqto.openxross.api.plugin.SupervisorPluginState;
import com.ztraqto.openxross.api.plugin.SupervisorStateParticipant;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.core.supervisor.SupervisorHandoff;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorHandoffLifecycleTest {
    @TempDir Path directory;

    private Path pluginJar() throws Exception { return pluginJar(true); }

    private Path pluginJar(boolean supportsSupervisor) throws Exception {
        Path source = directory.resolve("source/example/handoff/Main.java");
        Files.createDirectories(source.getParent());
        String code = """
                package example.handoff;
                import com.ztraqto.openxross.api.plugin.*;
                import java.nio.charset.StandardCharsets;
                public class Main extends XrossPlugin implements SupervisorStateParticipant {
                    private String value = "initial";
                    private String enabledValue = "not enabled";
                    private volatile int quiesces;
                    private volatile int resumes;
                    public void onLoad() { value = "loaded"; }
                    public void onEnable() { enabledValue = value; }
                    public void setValue(String value) { this.value = value; }
                    public String enabledValue() { return enabledValue; }
                    public SupervisorPluginState snapshotSupervisorState() { return new SupervisorPluginState(3, value.getBytes(StandardCharsets.UTF_8)); }
                    public void restoreSupervisorState(SupervisorPluginState state) {
                        if (isEnabled() || state.schemaVersion() != 3) throw new IllegalStateException("invalid restore");
                        value = new String(state.bytes(), StandardCharsets.UTF_8);
                    }
                    public void onBatonQuiesce() { quiesces++; }
                    public void resumeSupervisorAfterAbort() { resumes++; }
                    public int quiesces() { return quiesces; }
                    public int resumes() { return resumes; }
                }
                """;
        Files.writeString(source, supportsSupervisor ? code : code.replace("implements SupervisorStateParticipant", "implements BatonPlugin"));
        Path classes = Files.createDirectory(directory.resolve("classes"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            assertTrue(compiler.getTask(null, files, null, List.of("-classpath", System.getProperty("java.class.path"), "-d", classes.toString()), null, files.getJavaFileObjects(source)).call());
        }
        Path jar = directory.resolve("fixture.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("example/handoff/Main.class"));
            output.write(Files.readAllBytes(classes.resolve("example/handoff/Main.class")));
            output.closeEntry();
            output.putNextEntry(new JarEntry("plugin.json"));
            output.write("{\"id\":\"fixture\",\"name\":\"fixture\",\"main\":\"example.handoff.Main\",\"version\":\"1\",\"runtimeOverwrite\":true,\"batonProtocol\":1}".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return jar;
    }

    private XrossPlugin plugin(PluginManager manager) throws Exception {
        var field = PluginManager.class.getDeclaredField("plugins");
        field.setAccessible(true);
        return (XrossPlugin) ((Map<?, ?>) field.get(manager)).get("fixture");
    }

    @Test void candidateRestoresAfterLoadAndBeforeEnable() throws Exception {
        Path jar = pluginJar();
        var old = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("old"));
        var candidate = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("candidate"));
        try {
            old.loadExternalPlugin(jar.toFile());
            XrossPlugin source = plugin(old);
            assertNotNull(source);
            source.getClass().getMethod("setValue", String.class).invoke(source, "live state");
            byte[] state = old.snapshotSupervisorState();
            candidate.prepareSupervisorState(state);
            candidate.loadExternalPlugin(jar.toFile());
            candidate.finishSupervisorStateRestore();
            XrossPlugin restored = plugin(candidate);
            assertNotNull(restored);
            assertEquals("live state", restored.getClass().getMethod("enabledValue").invoke(restored));
            assertThrows(IllegalStateException.class, () -> candidate.prepareSupervisorState(state));
        } finally { old.unloadAll(); candidate.unloadAll(); }
    }

    @Test void missingOrIncompatibleParticipantFailsCandidateStartup() throws Exception {
        Path jar = pluginJar();
        SupervisorStateParticipant source = new SupervisorStateParticipant() {
            @Override public SupervisorPluginState snapshotSupervisorState() { return new SupervisorPluginState(99, new byte[]{1}); }
            @Override public void restoreSupervisorState(SupervisorPluginState state) { }
            @Override public void resumeSupervisorAfterAbort() { }
        };
        byte[] encoded = SupervisorHandoff.capture(Map.of("fixture", source));
        var missing = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("missing"));
        var incompatible = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("bad"));
        try {
            missing.prepareSupervisorState(encoded);
            assertThrows(IllegalStateException.class, () -> missing.prepareSupervisorState(encoded));
            assertThrows(IllegalStateException.class, missing::finishSupervisorStateRestore);
            incompatible.prepareSupervisorState(encoded);
            incompatible.loadExternalPlugin(jar.toFile());
            assertNull(plugin(incompatible));
            assertThrows(IllegalStateException.class, incompatible::finishSupervisorStateRestore);
        } finally { missing.unloadAll(); incompatible.unloadAll(); }
    }

    @Test void managerFreezesLifecycleUntilTrackedWorkDrainsAndAbortResumes() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        XrossPlugin current = plugin(manager);
        assertNotNull(current);
        var ticket = current.getBatonWorkTracker().tryBegin();
        var drain = manager.openSupervisorDrain();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            assertNull(current.getBatonWorkTracker().tryBegin());
            assertThrows(IllegalStateException.class, () -> manager.loadExternalPlugin(jar.toFile()));
            assertThrows(IllegalStateException.class, manager::snapshotSupervisorState);
            assertThrows(IllegalStateException.class, manager::unloadAll);
            var waiting = executor.submit(() -> { drain.drain(java.time.Duration.ofSeconds(3)); return null; });
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while ((int) current.getClass().getMethod("quiesces").invoke(current) == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, current.getClass().getMethod("quiesces").invoke(current));
            assertFalse(waiting.isDone());
            ticket.close();
            waiting.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(SupervisorHandoff.decode(drain.snapshot(java.time.Duration.ofSeconds(2))).containsKey("fixture"));
            drain.resume(java.time.Duration.ofSeconds(2));
            assertTrue(current.getBatonWorkTracker().isAccepting());
            assertEquals(1, current.getClass().getMethod("resumes").invoke(current));
            assertDoesNotThrow(() -> manager.loadExternalPlugin(jar.toFile()));
        } finally { ticket.close(); executor.shutdownNow(); manager.unloadAll(); }
    }

    @Test void managerCanCommitDrainedPluginsForDeactivation() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        var drain = manager.openSupervisorDrain();
        drain.drain(java.time.Duration.ofSeconds(2));
        assertThrows(IllegalStateException.class, drain::commitAndUnload);
        assertTrue(SupervisorHandoff.decode(drain.snapshot(java.time.Duration.ofSeconds(2))).containsKey("fixture"));
        drain.commitAndUnload();
        assertNull(plugin(manager));
        assertThrows(IllegalStateException.class, () -> manager.loadExternalPlugin(jar.toFile()));
        assertDoesNotThrow(manager::unloadAll);
    }

    @Test void pluginUpdateDeferredDuringDrainIsRescannedAfterAbort() throws Exception {
        Path jar = pluginJar();
        Path folder = Files.createDirectory(directory.resolve("watched"));
        Path installed = folder.resolve("fixture.jar");
        Files.copy(jar, installed);
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), folder);
        manager.loadExternalPlugin(installed.toFile());
        XrossPlugin original = plugin(manager);
        manager.startWatching();
        var drain = manager.openSupervisorDrain();
        try {
            Path replacement = directory.resolve("replacement.jar");
            try (var input = new java.util.jar.JarInputStream(Files.newInputStream(jar));
                 var output = new JarOutputStream(Files.newOutputStream(replacement))) {
                for (JarEntry entry; (entry = input.getNextJarEntry()) != null;) {
                    output.putNextEntry(new JarEntry(entry.getName()));
                    input.transferTo(output);
                    output.closeEntry();
                }
                output.putNextEntry(new JarEntry("change-marker.txt"));
                output.write(1);
                output.closeEntry();
            }
            Files.move(replacement, installed, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThrows(IllegalStateException.class, () -> manager.loadExternalPlugin(installed.toFile()));
            drain.drain(java.time.Duration.ofSeconds(2));
            drain.resume(java.time.Duration.ofSeconds(2));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (plugin(manager) == original && System.nanoTime() < deadline) Thread.sleep(20);
            assertNotSame(original, plugin(manager));
        } finally { manager.unloadAll(); }
    }

    @Test void unsupportedPluginIsRejectedBeforeClosingAnyAdmission() throws Exception {
        Path jar = pluginJar(false);
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        try {
            manager.loadExternalPlugin(jar.toFile());
            var current = plugin(manager);
            assertNotNull(current);
            assertTrue(current.getBatonWorkTracker().isAccepting());
            assertThrows(IllegalStateException.class, manager::openSupervisorDrain);
            assertTrue(current.getBatonWorkTracker().isAccepting());
        } finally { manager.unloadAll(); }
    }

    @Test void engineDrainWaitsForCoreShardWorkAndResumesWithoutClearingFailover() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        var work = new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
        var ticket = work.beginSupervisorCore(0);
        var drain = com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain.open(manager, work, () -> java.util.Set.of(0), () -> false);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            assertNull(work.beginSupervisorCore(0));
            var waiting = executor.submit(() -> { drain.drain(java.time.Duration.ofSeconds(3)); return null; });
            Thread.sleep(100);
            assertFalse(waiting.isDone());
            ticket.close();
            waiting.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(SupervisorHandoff.decode(drain.snapshot(java.time.Duration.ofSeconds(2))).containsKey("fixture"));
            work.drain(0);
            assertThrows(IllegalStateException.class, drain::commitAndUnload);
            drain.resume(java.time.Duration.ofSeconds(2));
            assertTrue(work.isDraining(0));
            work.resume(0);
            assertFalse(work.isDraining(0));
            assertTrue(plugin(manager).getBatonWorkTracker().isAccepting());
        } finally { ticket.close(); executor.shutdownNow(); manager.unloadAll(); }
    }

    @Test void engineDrainKeepsCoreAdmissionClosedUntilGatewayActuallyStops() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        var work = new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        var drain = com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain.open(manager, work, () -> java.util.Set.of(0), stopped::get);
        drain.drain(java.time.Duration.ofSeconds(2));
        drain.snapshot(java.time.Duration.ofSeconds(2));
        drain.commitAndUnload();
        assertNull(plugin(manager));
        assertNull(work.beginSupervisorCore(0));
        assertThrows(IllegalStateException.class, drain::releaseAfterGatewayShutdown);
        stopped.set(true);
        drain.releaseAfterGatewayShutdown();
        try (var ticket = work.beginSupervisorCore(0)) { assertNotNull(ticket); }
        manager.unloadAll();
    }

    @Test void engineDrainReopensPluginsIfAnotherShardDrainAlreadyOwnsTheShard() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        var work = new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
        work.drain(0);
        try {
            assertThrows(IllegalStateException.class, () -> com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain.open(manager, work, () -> java.util.Set.of(0), () -> false));
            assertTrue(plugin(manager).getBatonWorkTracker().isAccepting());
            assertTrue(work.isDraining(0));
        } finally { work.resume(0); manager.unloadAll(); }
    }

    @Test void engineDrainRejectsTopologyChangesAndCanAbort() throws Exception {
        Path jar = pluginJar();
        var manager = new PluginManager(new BatonPluginLifecycleTest.TestEngine(), directory.resolve("plugins"));
        manager.loadExternalPlugin(jar.toFile());
        var work = new com.ztraqto.openxross.api.shard.XrossShardWorkTracker();
        var owned = new java.util.concurrent.atomic.AtomicReference<>(java.util.Set.of(0));
        var drain = com.ztraqto.openxross.core.supervisor.SupervisorEngineDrain.open(manager, work, owned::get, () -> false);
        try {
            owned.set(java.util.Set.of(1));
            assertThrows(IllegalStateException.class, () -> drain.drain(java.time.Duration.ofSeconds(2)));
            drain.resume(java.time.Duration.ofSeconds(2));
            assertFalse(work.isDraining(0));
            assertTrue(plugin(manager).getBatonWorkTracker().isAccepting());
        } finally { manager.unloadAll(); }
    }
}
