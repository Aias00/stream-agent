package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.worker.tools.DockerSandbox;
import org.streamagent.worker.tools.SandboxSettings;

import java.util.*;
import java.util.concurrent.TimeUnit;

/** Real Docker acceptance, opt-in and limited to an explicitly supplied local immutable image. */
@EnabledIfEnvironmentVariable(named = "PI_TEST_CONTAINER", matches = "sha256:[a-f0-9]{64}")
class EngineContainerRecoveryTest {
    String docker(String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        var process =
                new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Docker acceptance command timed out");
        }
        String output =
                new String(
                                process.getInputStream().readNBytes(8192),
                                java.nio.charset.StandardCharsets.UTF_8)
                        .strip();
        assertEquals(0, process.exitValue(), "Docker acceptance command failed");
        return output;
    }

    @Test
    void managedOfflinePiStartsAndCloseRemovesTheContainer() throws Exception {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(20),
                () -> {
                    String image = System.getenv("PI_TEST_CONTAINER");
                    try (var f = new DurableStoreTest.Fixture("h2")) {
                        var binding = DurableStoreTest.bind(f.store);
                        var accepted =
                                f.store.accept(
                                        binding, DurableStoreTest.command(1, "managed-engine"));
                        var run = f.store.claim(accepted.runId(), "engine-owner", 60000);
                        var journal = new SandboxExecutions(f.db, f.store);
                        try (var lifecycle =
                                new org.streamagent.worker.engine.EngineContainerLifecycle(
                                        "docker", image, f.store, journal)) {
                            var attempt =
                                    lifecycle.start(
                                            run, System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
                            try {
                                attempt.process()
                                        .getOutputStream()
                                        .write(
                                                "{\"id\":\"probe\",\"type\":\"get_state\"}\n"
                                                        .getBytes(
                                                                java.nio.charset.StandardCharsets
                                                                        .UTF_8));
                                attempt.process().getOutputStream().flush();
                                var reader =
                                        new java.io.BufferedReader(
                                                new java.io.InputStreamReader(
                                                        attempt.process().getInputStream(),
                                                        java.nio.charset.StandardCharsets.UTF_8));
                                String line;
                                boolean received = false;
                                while ((line = reader.readLine()) != null) {
                                    var record =
                                            new com.fasterxml.jackson.databind.ObjectMapper()
                                                    .readTree(line);
                                    if ("probe".equals(record.path("id").asText())) {
                                        assertTrue(record.path("success").asBoolean());
                                        received = true;
                                        break;
                                    }
                                }
                                assertTrue(received);
                                lifecycle.recover();
                                assertEquals("RUNNING", journal.find(attempt.id()).status());
                            } finally {
                                attempt.close();
                            }
                            assertEquals("CLEANED", journal.find(attempt.id()).status());
                            assertEquals(
                                    "",
                                    docker(
                                            "ps",
                                            "-aq",
                                            "--filter",
                                            "name=^/"
                                                    + journal.find(attempt.id()).containerName()
                                                    + "$"));
                        }
                    }
                });
    }

    @Test
    void deadlineRemovesContainerEvenWhileRunLeaseIsLive() throws Exception {
        String image = System.getenv("PI_TEST_CONTAINER");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var accepted = f.store.accept(binding, DurableStoreTest.command(1, "deadline-engine"));
            var run = f.store.claim(accepted.runId(), "engine-owner", 60000);
            var journal = new SandboxExecutions(f.db, f.store);
            try (var lifecycle =
                    new org.streamagent.worker.engine.EngineContainerLifecycle(
                            "docker", image, f.store, journal)) {
                var attempt = lifecycle.start(run, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
                try {
                    org.awaitility.Awaitility.await()
                            .atMost(java.time.Duration.ofSeconds(10))
                            .until(() -> "CLEANED".equals(journal.find(attempt.id()).status()));
                    assertTrue(f.store.active(run));
                    assertEquals(
                            "",
                            docker(
                                    "ps",
                                    "-aq",
                                    "--filter",
                                    "name=^/" + journal.find(attempt.id()).containerName() + "$"));
                } finally {
                    attempt.close();
                }
            }
        }
    }

    @Test
    void lostWorkerContainerIsRecoveredByExistingPhysicalCleanup() throws Exception {
        String image = System.getenv("PI_TEST_CONTAINER");
        String backend = docker("info", "--format", "{{.ID}}");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var accepted = f.store.accept(binding, DurableStoreTest.command(1, "engine-container"));
            var run = f.store.claim(accepted.runId(), "lost-engine-worker", 60000);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution =
                    journal.beginEngine(
                            run, backend, System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
            try {
                String id =
                        docker(
                                "run",
                                "-d",
                                "--pull=never",
                                "--name",
                                execution.containerName(),
                                "--network",
                                "none",
                                "--read-only",
                                "--user",
                                "10001:10001",
                                "--cap-drop",
                                "ALL",
                                "--security-opt",
                                "no-new-privileges:true",
                                "--pids-limit",
                                "32",
                                "--memory",
                                "512m",
                                "--memory-swap",
                                "512m",
                                "--cpus",
                                "1",
                                "--label",
                                "stream-agent.execution=" + execution.id(),
                                "--label",
                                "stream-agent.backend=" + TextTerms.hash(backend),
                                "--entrypoint",
                                "node",
                                image,
                                "-e",
                                "setInterval(() => {}, 1000)");
                journal.observed(execution.id(), id);
                journal.running(execution.id());
                var sandbox =
                        new DockerSandbox(
                                new SandboxSettings(true, "docker", image, "", 3000, 8192, 1),
                                ignored -> {},
                                journal,
                                () -> backend);
                assertFalse(sandbox.reconcile(execution), "live owner must be protected");
                f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
                assertTrue(sandbox.reconcile(journal.find(execution.id())));
                assertEquals("CLEANED", journal.find(execution.id()).status());
                assertEquals(
                        "",
                        docker(
                                "ps",
                                "-aq",
                                "--filter",
                                "name=^/" + execution.containerName() + "$"));
            } finally {
                new ProcessBuilder("docker", "rm", "-f", execution.containerName())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                        .waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
