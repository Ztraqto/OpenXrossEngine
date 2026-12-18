package com.ztraqto.openxross.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorGenerationStoreTest {
    @TempDir Path temp;

    public static void main(String[] args) throws Exception { Thread.sleep(30000); }

    @Test void recoversBothActiveAndCandidateAfterSupervisorLoss() throws Exception {
        String executable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        try (var lease = store.lock()) {
            Process active = new ProcessBuilder(executable, "-cp", classpath, getClass().getName()).start();
            Process candidate = new ProcessBuilder(executable, "-cp", classpath, getClass().getName()).start();
            try {
                store.recordProcess(active);
                store.recordCandidate(candidate);
                store.recoverOrphan();
                assertFalse(active.isAlive());
                assertFalse(candidate.isAlive());
                assertFalse(Files.exists(temp.resolve("data/active.json")));
                assertFalse(Files.exists(temp.resolve("data/candidate.json")));
            } finally {
                active.destroyForcibly();
                candidate.destroyForcibly();
            }
        }
    }

    @Test void snapshotsClasspathAndLoadsPreviousReadyGenerationWithIntegrityChecks() throws Exception {
        Path classes = Files.createDirectories(temp.resolve("classes"));
        Path resource = classes.resolve("thing.txt");
        Path jar = temp.resolve("engine.jar");
        Files.writeString(resource, "first");
        Files.writeString(jar, "jar-first");
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        String classpath = classes + java.io.File.pathSeparator + jar;
        try (var lease = store.lock()) {
            assertThrows(java.io.IOException.class, store::lock);
            var first = store.create(classpath);
            store.markReady(first);
            Files.writeString(resource, "second");
            Files.writeString(jar, "jar-second");
            var second = store.create(classpath);
            assertEquals(1, first.number());
            assertEquals(2, second.number());
            var previous = store.previousReady();
            assertEquals(1, previous.number());
            assertThrows(java.io.IOException.class, () -> store.previousReadyBefore(1));
            String[] copied = previous.classpath().split(java.util.regex.Pattern.quote(java.io.File.pathSeparator));
            assertEquals("first", Files.readString(Path.of(copied[0]).resolve("thing.txt")));
            assertEquals("jar-first", Files.readString(Path.of(copied[1])));
            Files.writeString(Path.of(copied[0]).resolve("thing.txt"), "tampered");
            assertThrows(java.io.IOException.class, store::previousReady);
        }
    }

    @Test void rejectsClasspathContainingItsOwnSnapshotData() throws Exception {
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        try (var lease = store.lock()) {
            assertThrows(java.io.IOException.class, () -> store.create(temp.toString()));
            try (var paths = Files.list(temp.resolve("data/runtime/engine"))) {
                assertEquals(0, paths.count());
            }
        }
    }

    @Test void supervisorRunsSnapshotAndCanRestartPreviousReadyGeneration() throws Exception {
        String cp = SupervisorTest.testClasspath();
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        Path first = temp.resolve("first.txt");
        var supervisor = new Supervisor(SupervisorTest.class.getName(), cp, new int[]{}, 50, 100, 2, store, false);
        assertEquals(1, supervisor.run(List.of(first.toString(), "ready")));
        assertTrue(Files.isRegularFile(temp.resolve("data/runtime/engine/gen-000001/ready")));
        Path second = temp.resolve("second.txt");
        var failed = new Supervisor(SupervisorTest.class.getName(), cp, new int[]{}, 50, 100, 2, store, false);
        assertEquals(1, failed.run(List.of(second.toString(), "fail")));
        assertFalse(Files.exists(temp.resolve("data/runtime/engine/gen-000002/ready")));
        Path rollback = temp.resolve("rollback.txt");
        var previous = new Supervisor(SupervisorTest.class.getName(), cp, new int[]{}, 50, 100, 2, store, true);
        assertEquals(1, previous.run(List.of(rollback.toString(), "ready")));
        assertEquals(1, Files.readAllLines(rollback).size());
    }

    @Test void recoversOnlyMatchingOrphanProcess() throws Exception {
        String test = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        try (var lease = store.lock()) {
            Process process = new ProcessBuilder(javaExecutable, "-cp", test, getClass().getName()).start();
            try {
                store.recordProcess(process);
                Path active = temp.resolve("data/active.json");
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                var saved = mapper.readValue(active.toFile(), SupervisorGenerationStore.ActiveProcess.class);
                mapper.writeValue(active.toFile(), new SupervisorGenerationStore.ActiveProcess(saved.pid(), saved.start(), "incorrect"));
                assertThrows(java.io.IOException.class, store::recoverOrphan);
                assertTrue(process.isAlive());
                mapper.writeValue(active.toFile(), saved);
                store.recoverOrphan();
                assertFalse(process.isAlive());
                assertFalse(Files.exists(active));
            } finally {
                process.destroyForcibly();
            }
        }
    }

    @Test void restartRefusesSnapshotChangedAfterReadiness() throws Exception {
        var store = new SupervisorGenerationStore(temp.resolve("data"));
        Path marker = temp.resolve("tamper.txt");
        var supervisor = new Supervisor(SupervisorTest.class.getName(), SupervisorTest.testClasspath(), new int[]{0}, 50, 100, 2, store, false);
        assertThrows(java.io.IOException.class, () -> supervisor.run(List.of(marker.toString(), "tamper")));
        assertEquals(1, Files.readAllLines(marker).size());
    }
}
