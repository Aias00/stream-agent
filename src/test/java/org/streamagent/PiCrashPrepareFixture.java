package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Harness-only fixture: deliberately waits for external SIGKILL, never runs in normal test
 * discovery.
 */
class PiCrashPrepareFixture extends PiHttpIntegrationTest {
    @Autowired JdbcTemplate db;

    @Test
    void leaveInFlightModelForExternalCrash() throws Exception {
        assertNotNull(System.getenv("PI_TEST_DB_URL"), "crash acceptance requires isolated MySQL");
        var client = client();
        waiting = new CountDownLatch(1);
        String task = submit(client, "crash-input", "wait-cancel");
        assertTrue(waiting.await(15, TimeUnit.SECONDS));
        var row =
                db.queryForMap(
                        "SELECT"
                            + " e.execution_id,e.container_id,e.run_id,e.execution_epoch,r.recovery_mode"
                            + " FROM agent_sandbox_execution e JOIN agent_run r ON"
                            + " r.run_id=e.run_id JOIN agent_api_task t ON t.run_id=e.run_id WHERE"
                            + " t.task_id=? AND e.status='RUNNING'",
                        task);
        var state =
                Map.of(
                        "execution_id",
                        row.get("execution_id"),
                        "container_id",
                        row.get("container_id"),
                        "run_id",
                        row.get("run_id"),
                        "task_id",
                        task,
                        "client_id",
                        client.capability(),
                        "epoch",
                        row.get("execution_epoch"),
                        "recovery_mode",
                        row.get("recovery_mode"));
        Path file = Path.of(System.getenv("PI_TEST_WORKING_ROOT"), "crash-ready.json");
        // The host polls for existence. Publish only a complete private document,
        // so it cannot observe the create/write window and fail before injection.
        Path pending = file.resolveSibling("crash-ready.pending");
        Files.writeString(pending, JSON.writeValueAsString(state));
        Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"));
        Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE);
        System.out.println("CRASH_PREPARE_READY");
        new CountDownLatch(1).await();
    }
}
