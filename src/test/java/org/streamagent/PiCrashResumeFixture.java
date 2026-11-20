package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.access.ApiAccess;

import java.nio.file.*;
import java.time.Duration;
import java.util.Set;

/** Harness-only: restart the actual Spring Worker against persisted Task/Run state. */
class PiCrashResumeFixture extends PiHttpIntegrationTest {
    @Autowired JdbcTemplate db;

    @Test
    void automaticallyResumesModelOnlyTaskAfterWorkerLoss() throws Exception {
        var state =
                JSON.readTree(
                        Files.readString(
                                Path.of(
                                        System.getenv("PI_TEST_WORKING_ROOT"),
                                        "crash-ready.json")));
        assertEquals("MODEL_RETRYABLE", state.path("recovery_mode").asText());
        String task = state.path("task_id").asText();
        String run = state.path("run_id").asText();
        String app = state.path("client_id").asText();
        var issued =
                access.issue(
                        app,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "fixture");
        var client = new Client(app, issued.apiKey());
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .until(
                        () -> {
                            String status =
                                    JSON.readTree(
                                                    send(
                                                                    client,
                                                                    "GET",
                                                                    "/api/v2/tasks/" + task,
                                                                    null,
                                                                    null)
                                                            .body())
                                            .path("status")
                                            .asText();
                            return Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED")
                                    .contains(status);
                        });
        var response = send(client, "GET", "/api/v2/tasks/" + task + "/result", null, null);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(
                "http pi ok", JSON.readTree(response.body()).path("data").path("answer").asText());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE task_id=?",
                        Integer.class,
                        task));
        assertTrue(
                db.queryForObject(
                                "SELECT execution_epoch FROM agent_run WHERE run_id=?",
                                Long.class,
                                run)
                        > state.path("epoch").asLong());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                        Integer.class,
                        run));
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                        Integer.class,
                        run));
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?", Integer.class, run));
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_sandbox_execution WHERE run_id=? AND"
                                + " status='CLEANED'",
                        Integer.class,
                        run));
        System.out.println(
                "LINUX_PI_TASK_RESUMED same_task=true epoch_advanced=true attempts_preserved=2");
    }
}
