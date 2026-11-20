package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.worker.engine.EngineContainerLifecycle;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Real containers, isolated client failures; never stops or changes the real Docker daemon. */
@EnabledIfEnvironmentVariable(named = "PI_TEST_CONTAINER", matches = "sha256:[a-f0-9]{64}")
class EngineContainerFailureTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"unavailable", "mismatch"})
    void unsuccessfulCleanupRemainsPendingAndBackoffRecovers(String failure) throws Exception {
        Path marker = root.resolve("fault");
        Path wrapper = root.resolve("docker-client.sh");
        String condition = "if [ -e '" + marker.toString().replace("'", "'\\''") + "' ]; then\n";
        String action =
                failure.equals("unavailable")
                        ? "exit 125\n"
                        : "if [ \"$1\" = info ]; then printf 'different-daemon\\n'; exit 0; fi\n";
        Files.writeString(wrapper, "#!/bin/sh\n" + condition + action + "fi\nexec docker \"$@\"\n");
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
        try (var f =
                new DurableStoreTest.Fixture(
                        System.getenv("MYSQL_TEST_URL") == null
                                ? "h2"
                                : System.getenv("MYSQL_TEST_URL"))) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "failure fixture"))
                                    .runId(),
                            "fault-owner",
                            60000);
            var journal = new SandboxExecutions(f.db, f.store);
            try (var lifecycle =
                    new EngineContainerLifecycle(
                            wrapper.toString(),
                            System.getenv("PI_TEST_CONTAINER"),
                            f.store,
                            journal)) {
                var attempt =
                        lifecycle.start(run, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
                String container = journal.find(attempt.id()).containerId();
                try {
                    Files.writeString(marker, "fault");
                    attempt.close();
                    assertEquals("CLEANUP_PENDING", journal.find(attempt.id()).status());
                    assertEquals(
                            failure.equals("unavailable")
                                    ? "backend_unavailable"
                                    : "backend_mismatch",
                            f.db.queryForObject(
                                    "SELECT cleanup_error FROM agent_sandbox_execution WHERE"
                                            + " execution_id=?",
                                    String.class,
                                    attempt.id()));
                    assertEquals(
                            container,
                            new EngineContainerRecoveryTest()
                                    .docker("inspect", "--format", "{{.Id}}", container));
                    long due =
                            f.db.queryForObject(
                                    "SELECT next_cleanup_at FROM agent_sandbox_execution WHERE"
                                            + " execution_id=?",
                                    Long.class,
                                    attempt.id());
                    assertTrue(due > f.store.now());
                    Files.delete(marker);
                    lifecycle.recover();
                    assertEquals(
                            "CLEANUP_PENDING",
                            journal.find(attempt.id()).status(),
                            "retry backoff must not be bypassed");
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(12))
                            .until(
                                    () -> {
                                        lifecycle.recover();
                                        return "CLEANED"
                                                .equals(journal.find(attempt.id()).status());
                                    });
                    assertTrue(
                            f.store.active(run),
                            "cleanup request, not lease expiry, triggers recovery");
                    assertEquals(
                            "",
                            new EngineContainerRecoveryTest()
                                    .docker("ps", "-aq", "--filter", "id=" + container));
                } finally {
                    Files.deleteIfExists(marker);
                    new ProcessBuilder("docker", "rm", "-f", container)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start()
                            .waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }
}
