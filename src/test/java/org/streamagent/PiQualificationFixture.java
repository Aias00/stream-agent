package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Harness-only: the existing RunWorker, HTTP API, fake upstream and real Pi transport. */
class PiQualificationFixture extends PiHttpIntegrationTest {
    @Autowired JdbcTemplate db;

    String status(Client client, String task) throws Exception {
        return JSON.readTree(send(client, "GET", "/api/v2/tasks/" + task, null, null).body())
                .path("status")
                .asText();
    }

    void terminal(Client client, String task, String expected, String checkpoint) {
        terminal(client, task, expected, checkpoint, Duration.ofSeconds(30));
    }

    void terminal(Client client, String task, String expected, String checkpoint, Duration completionBudget) {
        org.awaitility.Awaitility.await()
                .atMost(completionBudget)
                .until(
                        () -> {
                            var snapshot = JSON.readTree(send(client, "GET", "/api/v2/tasks/" + task, null, null).body());
                            String observed = snapshot.path("status").asText();
                            if (!expected.equals(observed)
                                    && Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED")
                                            .contains(observed)) {
                                var row = db.queryForMap(
                                        "SELECT t.run_id,t.definition_json,r.output_text FROM agent_api_task t"
                                                + " JOIN agent_run r ON r.run_id=t.run_id WHERE t.task_id=?", task);
                                var definition = access.decode((String) row.get("definition_json"),
                                        org.streamagent.domain.access.ApiAccess.Definition.class);
                                throw new PiQualificationFailure(checkpoint, task, expected,
                                        observed, snapshot.path("error").asText(""), (String) row.get("run_id"))
                                        .result((String) row.get("output_text"), definition.capability().resultSchema());
                            }
                            return expected.equals(observed);
                        });
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .until(
                        () ->
                                db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_sandbox_execution e"
                                                    + " JOIN agent_api_task t ON t.run_id=e.run_id"
                                                    + " WHERE t.task_id=? AND e.status<>'CLEANED'",
                                                Integer.class,
                                                task)
                                        == 0);
        assertTrue(
                db.queryForObject(
                                "SELECT COUNT(*) FROM agent_sandbox_execution e JOIN agent_api_task"
                                    + " t ON t.run_id=e.run_id WHERE t.task_id=?",
                                Integer.class,
                                task)
                        > 0);
    }

    @Test
    void concurrentScopesDeadlineAndBurstUseActualWorkerAndPi() throws Exception {
        assertNotNull(System.getenv("PI_TEST_DB_URL"));
        assertTrue(Boolean.getBoolean("agent.execution.pi.container-execution-enabled"));
        var first = client();
        var second = client();
        waiting = new CountDownLatch(2);
        long started = System.nanoTime();
        String one = submit(first, "pi-qualification-one", "wait-cancel");
        String two = submit(second, "pi-qualification-two", "wait-cancel");
        assertTrue(waiting.await(30, TimeUnit.SECONDS), "two actual upstream calls must overlap");
        long cold = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var physical =
                db.queryForList(
                        "SELECT e.container_id,e.run_id,e.execution_id FROM agent_sandbox_execution"
                            + " e JOIN agent_api_task t ON t.run_id=e.run_id WHERE t.task_id IN"
                            + " (?,?) AND e.status='RUNNING'",
                        one,
                        two);
        assertEquals(2, physical.size());
        assertNotEquals(physical.get(0).get("container_id"), physical.get(1).get("container_id"));
        for (String suffix : List.of("", "/result", "/events")) {
            assertTrue(
                    Set.of(403, 404)
                            .contains(
                                    send(second, "GET", "/api/v2/tasks/" + one + suffix, null, null)
                                            .statusCode()));
            assertTrue(
                    Set.of(403, 404)
                            .contains(
                                    send(first, "GET", "/api/v2/tasks/" + two + suffix, null, null)
                                            .statusCode()));
        }
        assertTrue(
                Set.of(403, 404)
                        .contains(
                                send(
                                                second,
                                                "POST",
                                                "/api/v2/tasks/" + one + "/cancel",
                                                "cross-cancel",
                                                Map.of("expected_revision", 0))
                                        .statusCode()));
        assertEquals("RUNNING", status(first, one));
        // Keep both real containers alive for the bounded host resource sampler.
        Thread.sleep(5000);
        for (var pair : List.of(Map.entry(first, one), Map.entry(second, two))) {
            long revision =
                    JSON.readTree(
                                    send(
                                                    pair.getKey(),
                                                    "GET",
                                                    "/api/v2/tasks/" + pair.getValue(),
                                                    null,
                                                    null)
                                            .body())
                            .path("revision")
                            .asLong();
            assertTrue(
                    Set.of(200, 202)
                            .contains(
                                    send(
                                                    pair.getKey(),
                                                    "POST",
                                                    "/api/v2/tasks/" + pair.getValue() + "/cancel",
                                                    "own-cancel",
                                                    Map.of("expected_revision", revision))
                                            .statusCode()));
            terminal(pair.getKey(), pair.getValue(), "CANCELLED",
                    pair.getValue().equals(one) ? "cancel-first" : "cancel-second");
        }
        waiting = new CountDownLatch(1);
        var deadline =
                send(
                        first,
                        "POST",
                        "/api/v2/tasks",
                        "pi-qualification-deadline",
                        Map.of(
                                "capability_id",
                                first.capability(),
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", "wait-cancel"),
                                "deadline_seconds",
                                8));
        assertEquals(202, deadline.statusCode());
        String expired = JSON.readTree(deadline.body()).path("id").asText();
        assertTrue(waiting.await(6, TimeUnit.SECONDS), "deadline must reach actual Pi");
        terminal(first, expired, "EXPIRED", "deadline");
        String burst = submit(first, "pi-qualification-burst", "qualification-burst");
        // Each delta crosses RunWorker and durable MySQL output transactions.
        // Observe the existing 90-second generation bound; a 30-second polling
        // timeout would impose an unrequested throughput SLA on this fixture.
        // Wrong terminal states fail immediately, and cleanup keeps its 10s bound.
        terminal(first, burst, "COMPLETED", "burst", Duration.ofSeconds(90));
        var result = send(first, "GET", "/api/v2/tasks/" + burst + "/result", null, null);
        assertEquals(200, result.statusCode());
        assertEquals(
                "x".repeat(2048),
                JSON.readTree(result.body()).path("data").path("answer").asText());
        Files.writeString(
                Path.of(System.getenv("PI_TEST_WORKING_ROOT"), "qualification-metrics.json"),
                JSON.writeValueAsString(
                        Map.of(
                                "cold_two_tasks_to_upstream_ms",
                                cold,
                                "overlapping_tasks",
                                2,
                                "scope_denials",
                                7,
                                "burst_characters",
                                2048,
                                "deadline_cleaned",
                                true,
                                "containers",
                                physical)));
    }
}
