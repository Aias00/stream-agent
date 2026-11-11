package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.ApiProblem;

import java.util.*;

class ApiTaskExecutionReportTest {
    @Test
    void protocolTwoUsesItsOwnOwnershipAndProtocolBoundary() throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var caller = f.caller();
            String id = (String) f.submit(caller, "read.public", "2", 2).get("id");
            var report = f.tasks.execution(caller, id, 2);
            assertEquals("QUEUED", report.get("status"));
            assertEquals("read.public", report.get("capability_id"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.execution(caller, id, 1)).status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage", Integer.class));
        }
    }

    @Test
    void executionReportIsScopedReadOnlyAndDoesNotInventMissingBoundaries() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            f.client("beta");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create", "space:a", "alice");
            String id = (String) f.tasks.submit(caller, "execution-report", f.request()).get("id");
            var report = f.tasks.execution(caller, id, 1);
            assertEquals("QUEUED", report.get("status"));
            var timing = (Map<?, ?>) report.get("timing");
            assertNull(timing.get("latest_claim_queue_ms"));
            assertNull(timing.get("server_total_ms"));
            assertNull(timing.get("client_ttft_ms"));
            assertTrue(((List<?>) report.get("attempts")).isEmpty());
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.execution(
                                                    f.access.authenticate(
                                                            f.key("beta").apiKey(), "tasks:read"),
                                                    id,
                                                    1))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.execution(
                                                    f.access.authenticate(
                                                            key.apiKey(),
                                                            "tasks:read",
                                                            "space:b",
                                                            "alice"),
                                                    id,
                                                    1))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.execution(
                                                    f.access.authenticate(
                                                            key.apiKey(),
                                                            "tasks:read",
                                                            "space:a",
                                                            "bob"),
                                                    id,
                                                    1))
                            .status);
            assertThrows(ApiProblem.class, () -> f.tasks.execution(caller, id, 2));
            assertEquals("QUEUED", f.tasks.view(caller, id).get("status"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage", Integer.class));
        }
    }

    @Test
    void allCallUsageIsCountedEvenWhenDetailsAreBoundedAndRunCompletionIsNotValidation()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(caller, "bounded-report", f.request()).get("id");
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
            var claimed = f.base.store.claim(run, "report-fixture", 60000);
            assertNotNull(claimed);
            for (int i = 0; i < 101; i++)
                f.base.db.update(
                        "INSERT INTO"
                            + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,actual_input_tokens,actual_output_tokens,created_at)"
                            + " VALUES(?,?,?,?,?,0,0,?,?,?)",
                        UUID.randomUUID().toString(),
                        run,
                        claimed.sessionId(),
                        claimed.epoch(),
                        "CHAT",
                        i == 0 ? null : 5L,
                        i == 0 ? null : 7L,
                        f.base.store.now());
            f.base.store.complete(claimed, "not valid JSON; private result must not be exposed");
            var report = f.tasks.execution(caller, id, 1);
            assertEquals("COMPLETED", report.get("run_status"));
            assertEquals("FAILED", report.get("status"));
            assertEquals("RESULT_SCHEMA_INVALID", report.get("error"));
            assertEquals(100, ((List<?>) report.get("model_calls")).size());
            assertEquals(true, report.get("model_calls_truncated"));
            var usage = (Map<?, ?>) report.get("usage");
            assertEquals(101L, ((Number) usage.get("model_calls")).longValue());
            assertEquals(1200L, usage.get("known_total_tokens"));
            assertEquals(false, usage.get("complete"));
            assertNull(usage.get("total_tokens"));
            assertEquals(1, ((List<?>) report.get("attempts")).size());
            assertNotNull(((Map<?, ?>) report.get("timing")).get("server_total_ms"));
            assertFalse(report.toString().contains("private result"));
            f.base.db.update("UPDATE agent_run SET finished_at=0 WHERE run_id=?", run);
            assertNull(
                    ((Map<?, ?>) f.tasks.execution(caller, id, 1).get("timing"))
                            .get("server_elapsed_ms"),
                    "Missing legacy finish time must not grow indefinitely after termination");
        }
    }
}
