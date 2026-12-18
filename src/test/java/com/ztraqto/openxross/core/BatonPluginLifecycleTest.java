package com.ztraqto.openxross.core;

import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.config.XrossConfiguration;
import com.ztraqto.openxross.core.bus.PluginBus;
import com.ztraqto.openxross.db.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.ToolProvider;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.jar.*;
import static org.junit.jupiter.api.Assertions.*;

class BatonPluginLifecycleTest {
    @TempDir Path directory;
    static final class TestEngine extends XrossEngine {
        final PluginBus bus = new PluginBus();
        final ServiceManager services = new ServiceManager(this,
                new InProcessXrossDbClient(new XrossDbGateway(MapXrossDbRepository.memory())));
        @Override public XrossConfiguration getConfiguration() { return XrossConfiguration.combined("offline-test"); }
        @Override public ServiceManager getServiceManager() { return services; }
        @Override public PluginBus getPluginBus() { return bus; }
    }

    private XrossPlugin plugin(PluginManager manager) throws Exception {
        var field = PluginManager.class.getDeclaredField("plugins"); field.setAccessible(true);
        return (XrossPlugin) ((java.util.Map<?, ?>) field.get(manager)).get("fixture");
    }

    private Path build(String version, boolean failEnable, long timeout) throws Exception {
        Path root = Files.createTempDirectory(directory, "fixture-");
        Path source = root.resolve("sample/baton/Main.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package sample.baton;
                import com.ztraqto.openxross.api.plugin.*;
                public class Main extends XrossPlugin implements BatonPlugin {
                    public BatonWorkTracker.Ticket pending;
                    public String value() { return "%s"; }
                    public Object engineIdentity() { return getEngine(); }
                    public void onLoad() {
                        var json=com.ztraqto.openxross.core.security.SecureJson.newMapper();
                        registerAssetType("fixture.card",1,new com.ztraqto.openxross.api.assets.AssetSchema(json.createObjectNode().put("type","object")),json.createObjectNode().put("version",value()));
                    }
                    public void onEnable() {
                        if (value().equals("hung")) pending = getBatonWorkTracker().tryBegin();
                        if (%s) throw new IllegalStateException("expected fixture failure");
                    }
                }
                """.formatted(version, failEnable));
        Path classes = Files.createDirectory(root.resolve("classes"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            assertTrue(compiler.getTask(null, files, null, List.of("-classpath", System.getProperty("java.class.path"),
                    "-d", classes.toString()), null, files.getJavaFileObjects(source)).call());
        }
        Path jar = root.resolve("plugin.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("sample/baton/Main.class"));
            output.write(Files.readAllBytes(classes.resolve("sample/baton/Main.class"))); output.closeEntry();
            output.putNextEntry(new JarEntry("plugin.json"));
            output.write(("{\"id\":\"fixture\",\"name\":\"fixture\",\"main\":\"sample.baton.Main\","
                    + "\"version\":\"" + version + "\",\"runtimeOverwrite\":true,\"batonProtocol\":1,"
                    + "\"batonDrainTimeoutMillis\":" + timeout + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return jar;
    }

    private String value(XrossPlugin plugin) throws Exception {
        return (String) plugin.getClass().getMethod("value").invoke(plugin);
    }

    @Test void assetTypeOwnershipSurvivesReplacementAndRollbackThenReleases() throws Exception {
        Path folder=Files.createDirectory(directory.resolve("asset-plugins"));
        var engine=new TestEngine();var manager=new PluginManager(engine,folder);
        var assets=engine.services.getService(com.ztraqto.openxross.service.CommonAssetsService.class).assets();
        Path installed=folder.resolve("fixture.jar");
        try {
            Files.copy(build("one",false,3000),installed);manager.loadExternalPlugin(installed.toFile());
            assertEquals("one",assets.type("fixture.card",1).path("ui").path("version").asText());
            Files.copy(build("two",false,3000),installed,StandardCopyOption.REPLACE_EXISTING);manager.loadExternalPlugin(installed.toFile());
            assertEquals("two",assets.type("fixture.card",1).path("ui").path("version").asText());
            Files.copy(build("broken",true,3000),installed,StandardCopyOption.REPLACE_EXISTING);manager.loadExternalPlugin(installed.toFile());
            assertEquals("two",value(plugin(manager)));
            assertEquals("two",assets.type("fixture.card",1).path("ui").path("version").asText());
        } finally { manager.unloadAll(); }
        assertEquals(5,assets.typeIndex().size());
    }

    @Test void watcherActivatesAtomicJarReplacementWithoutRestartingEngine() throws Exception {
        Path folder = Files.createDirectory(directory.resolve("plugins"));
        var engine = new TestEngine(); var manager = new PluginManager(engine, folder);
        Path installed = folder.resolve("fixture.jar");
        Files.copy(build("one", false, 3000), installed); manager.loadExternalPlugin(installed.toFile());
        XrossPlugin old = plugin(manager);
        try {
            manager.startWatching();
            Path temporary = folder.resolve("upload.pending"); Files.copy(build("two", false, 3000), temporary);
            Files.move(temporary, installed, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (plugin(manager) == old && System.nanoTime() < deadline) Thread.sleep(20);
            assertNotSame(old, plugin(manager)); assertEquals("two", value(plugin(manager)));
            assertSame(engine, plugin(manager).getClass().getMethod("engineIdentity").invoke(plugin(manager)));
        } finally { manager.unloadAll(); }
    }

    @Test void onlySuccessfulLiveReplacementCommitsRestartJournal() throws Exception {
        Path folder = Files.createDirectory(directory.resolve("plugins"));
        Path installed = folder.resolve("fixture.jar");
        Files.copy(build("one", false, 3000), installed);
        Path manifest = directory.resolve("SUPERVISOR_SHA256SUMS.txt");
        Files.writeString(manifest, PluginManager.calculateFingerprint(installed.toFile()) + "  plugins/fixture.jar\n");
        Path journal = directory.resolve(".baton/accepted-plugins.json");
        var manager = new PluginManager(new TestEngine(), folder);
        try {
            manager.loadExternalPlugin(installed.toFile());
            assertFalse(Files.exists(journal), "Cold boot must not manufacture an acceptance record");
            Files.copy(build("two", false, 3000), installed, StandardCopyOption.REPLACE_EXISTING);
            manager.loadExternalPlugin(installed.toFile());
            var state = com.ztraqto.openxross.core.security.SecureJson.newMapper().readTree(journal.toFile());
            assertEquals(PluginManager.calculateFingerprint(manifest.toFile()), state.path("baselineSha256").asText());
            assertEquals(PluginManager.calculateFingerprint(installed.toFile()),
                    state.path("plugins").path("fixture.jar").path("sha256").asText());
            byte[] accepted = Files.readAllBytes(journal);
            Files.copy(build("broken", true, 3000), installed, StandardCopyOption.REPLACE_EXISTING);
            manager.loadExternalPlugin(installed.toFile());
            assertEquals("two", value(plugin(manager)));
            assertArrayEquals(accepted, Files.readAllBytes(journal));
        } finally { manager.unloadAll(); }
    }

    @Test void replacementWaitsForAsyncWorkAndRollbackRestoresPreviousArtifact() throws Exception {
        var manager = new PluginManager(new TestEngine());
        Path installed = directory.resolve("installed.jar");
        Files.copy(build("one", false, 3000), installed);
        manager.loadExternalPlugin(installed.toFile());
        XrossPlugin old = plugin(manager); assertNotNull(old); assertEquals("one", value(old));
        var ticket = old.getBatonWorkTracker().tryBegin();
        Files.copy(build("two", false, 3000), installed, StandardCopyOption.REPLACE_EXISTING);
        var executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> update = executor.submit(() -> manager.loadExternalPlugin(installed.toFile()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (old.getBatonWorkTracker().isAccepting() && System.nanoTime() < deadline) Thread.sleep(5);
            assertFalse(old.getBatonWorkTracker().isAccepting());
            assertFalse(update.isDone()); assertSame(old, plugin(manager));
            ticket.close(); update.get(5, TimeUnit.SECONDS);
            XrossPlugin next = plugin(manager); assertNotSame(old, next); assertEquals("two", value(next));
            assertNotSame(old.getClass().getClassLoader(), next.getClass().getClassLoader());
            String goodHash = PluginManager.calculateFingerprint(installed.toFile());
            Files.copy(build("broken", true, 3000), installed, StandardCopyOption.REPLACE_EXISTING);
            manager.loadExternalPlugin(installed.toFile());
            assertEquals("two", value(plugin(manager))); assertTrue(plugin(manager).isEnabled());
            assertEquals(goodHash, PluginManager.calculateFingerprint(installed.toFile()));
        } finally { ticket.close(); executor.shutdownNow(); manager.unloadAll(); }
    }

    @Test void timeoutKeepsOldInstanceAndRejectsNewAdmission() throws Exception {
        var manager = new PluginManager(new TestEngine());
        Path installed = directory.resolve("installed.jar");
        Files.copy(build("one", false, 30), installed);
        manager.loadExternalPlugin(installed.toFile());
        XrossPlugin old = plugin(manager); assertNotNull(old);
        var ticket = old.getBatonWorkTracker().tryBegin();
        try {
            Files.copy(build("two", false, 30), installed, StandardCopyOption.REPLACE_EXISTING);
            manager.loadExternalPlugin(installed.toFile());
            assertSame(old, plugin(manager)); assertTrue(old.isEnabled());
            assertNull(old.getBatonWorkTracker().tryBegin());
        } finally { ticket.close(); manager.unloadAll(); }
    }

    @Test void failedCandidateWithOutstandingWorkSuspendsRollbackAndRetainsSnapshot() throws Exception {
        var manager = new PluginManager(new TestEngine());
        Path installed = directory.resolve("installed.jar");
        Files.copy(build("one", false, 30), installed); manager.loadExternalPlugin(installed.toFile());
        XrossPlugin old = plugin(manager); assertNotNull(old);
        Files.copy(build("hung", true, 30), installed, StandardCopyOption.REPLACE_EXISTING);
        manager.loadExternalPlugin(installed.toFile());
        XrossPlugin failed = plugin(manager);
        try {
            assertNotSame(old, failed); assertEquals("hung", value(failed));
            assertEquals(1, failed.getBatonWorkTracker().activeCount());
            assertFalse(failed.getBatonWorkTracker().isAccepting());
            var field = PluginManager.class.getDeclaredField("loadedSnapshots"); field.setAccessible(true);
            Path retained = (Path) ((java.util.Map<?, ?>) field.get(manager)).get("fixture");
            assertTrue(Files.isRegularFile(retained));
            assertFalse(old.getBatonWorkTracker().isAccepting());
        } finally {
            ((AutoCloseable) failed.getClass().getField("pending").get(failed)).close();
            manager.unloadAll();
        }
    }
}
