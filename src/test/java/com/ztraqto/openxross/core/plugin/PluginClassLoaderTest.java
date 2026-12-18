package com.ztraqto.openxross.core.plugin;

import com.ztraqto.openxross.api.plugin.XrossPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PluginClassLoaderTest {
    private static final String MAIN_CLASS = "sample.plugin.PluginMain";
    private static final String REMOVED_CLASS = "sample.plugin.RemovedPluginClass";
    private static final String RESOURCE = "sample/plugin/plugin.properties";

    @Test
    void batonLoaderUsesNewArtifactWithoutLeakingOldClassesAndLegacyConstructorStaysParentFirst(
            @TempDir Path temporaryDirectory) throws Exception {
        Path oldJar = createPluginJar(temporaryDirectory, "v1", true);
        Path newJar = createPluginJar(temporaryDirectory, "v2", false);

        try (URLClassLoader oldParent = new URLClassLoader(
                     new java.net.URL[]{oldJar.toUri().toURL()}, getClass().getClassLoader());
             PluginClassLoader batonLoader = new PluginClassLoader(
                     new java.net.URL[]{newJar.toUri().toURL()}, oldParent, MAIN_CLASS)) {
            Class<?> oldPlugin = oldParent.loadClass(MAIN_CLASS);
            assertEquals("v1", version(oldPlugin));

            Class<?> newPlugin = batonLoader.loadClass(MAIN_CLASS);
            assertNotSame(oldPlugin, newPlugin);
            assertEquals("v2", version(newPlugin));
            assertEquals("artifact-v2", resourceValue(batonLoader));

            assertNotNull(oldParent.loadClass(REMOVED_CLASS));
            assertThrows(ClassNotFoundException.class, () -> batonLoader.loadClass(REMOVED_CLASS));
            assertSame(XrossPlugin.class,
                    batonLoader.loadClass(XrossPlugin.class.getName()),
                    "Engine API classes must stay shared with the parent loader");
        }

        try (URLClassLoader oldParent = new URLClassLoader(
                     new java.net.URL[]{oldJar.toUri().toURL()}, getClass().getClassLoader());
             PluginClassLoader legacyLoader = new PluginClassLoader(
                     new java.net.URL[]{newJar.toUri().toURL()}, oldParent)) {
            Class<?> parentPlugin = oldParent.loadClass(MAIN_CLASS);
            assertSame(parentPlugin, legacyLoader.loadClass(MAIN_CLASS));
            assertEquals("v1", version(legacyLoader.loadClass(MAIN_CLASS)));
            assertEquals("artifact-v1", resourceValue(legacyLoader));
        }
    }

    private static String version(Class<?> pluginClass) throws ReflectiveOperationException {
        return (String) pluginClass.getMethod("version").invoke(pluginClass.getConstructor().newInstance());
    }

    private static String resourceValue(ClassLoader classLoader) throws IOException {
        try (InputStream input = classLoader.getResourceAsStream(RESOURCE)) {
            assertNotNull(input, "plugin resource should be available");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Path createPluginJar(Path temporaryDirectory, String version, boolean includeRemovedClass)
            throws IOException {
        Path sourceDirectory = Files.createDirectories(temporaryDirectory.resolve("src-" + version + "/sample/plugin"));
        Path classesDirectory = Files.createDirectories(temporaryDirectory.resolve("classes-" + version));
        Path mainSource = sourceDirectory.resolve("PluginMain.java");
        Files.writeString(mainSource, """
                package sample.plugin;
                public final class PluginMain {
                    public String version() { return "%s"; }
                }
                """.formatted(version), StandardCharsets.UTF_8);

        List<Path> sources = new ArrayList<>();
        sources.add(mainSource);
        if (includeRemovedClass) {
            Path removedSource = sourceDirectory.resolve("RemovedPluginClass.java");
            Files.writeString(removedSource, """
                    package sample.plugin;
                    public final class RemovedPluginClass {}
                    """, StandardCharsets.UTF_8);
            sources.add(removedSource);
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "PluginClassLoaderTest requires a JDK with the Java compiler");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var units = fileManager.getJavaFileObjectsFromPaths(sources);
            boolean compiled = Boolean.TRUE.equals(compiler.getTask(null, fileManager, diagnostics,
                    List.of("-d", classesDirectory.toString()), null, units).call());
            assertTrue(compiled, () -> "Fixture compilation failed: " + diagnostics.getDiagnostics());
        }

        Path resourcePath = classesDirectory.resolve(RESOURCE);
        Files.createDirectories(resourcePath.getParent());
        Files.writeString(resourcePath, "artifact-" + version, StandardCharsets.UTF_8);

        Path jar = temporaryDirectory.resolve("plugin-" + version + ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar));
             var paths = Files.walk(classesDirectory)) {
            for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
                String entryName = classesDirectory.relativize(file).toString().replace('\\', '/');
                output.putNextEntry(new JarEntry(entryName));
                Files.copy(file, output);
                output.closeEntry();
            }
        }
        return jar;
    }
}