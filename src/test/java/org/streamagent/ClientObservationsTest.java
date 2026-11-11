package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiProblem;

import java.util.*;

class ClientObservationsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    static Map<String, Object> data(String id) {
        var map = new LinkedHashMap<String, Object>();
        map.put("observation_id", id);
        map.put("basis", "request");
        map.put("mode", "initial");
        map.put("source", "typescript-sdk");
        map.put("outcome", "completed");
        map.put("first_content_ms", 120);
        map.put("terminal_received_ms", 300);
        map.put("business_commit_ms", 350);
        map.put("elapsed_ms", 350);
        return map;
    }

    @Test
    void authorizedReplayIsIdempotentAndNeverLabelsMetricsWithIdentity() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            f.client("beta");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            var creator = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(creator, "client-timing", f.request()).get("id");
            var meters = new SimpleMeterRegistry();
            ReflectionTestUtils.setField(f.tasks, "observationMeters", meters);
            var body = data(UUID.randomUUID().toString());
            var bytes = JSON.writeValueAsBytes(body);
            var first = f.tasks.clientObservation(caller, task, 1, bytes);
            assertEquals(first, f.tasks.clientObservation(caller, task, 1, bytes));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.clientObservation(other, task, 1, bytes))
                            .status);
            body.put("first_content_ms", 130);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.clientObservation(
                                                    caller, task, 1, JSON.writeValueAsBytes(body)))
                            .status);
            assertEquals(1, meters.get("agent.client.observations").counter().count());
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_client_observation", Integer.class));
            assertTrue(
                    meters.getMeters().stream()
                            .allMatch(
                                    m ->
                                            m.getId().getTags().stream()
                                                    .noneMatch(t -> t.getKey().contains("id"))));
            assertEquals("QUEUED", f.tasks.view(caller, task).get("status"));
            meters.close();
        }
    }

    @Test
    void invalidClockContentAndExpiredWindowsAreRejected() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task = (String) f.tasks.submit(caller, "invalid-timing", f.request()).get("id");
            var body = data(UUID.randomUUID().toString());
            body.put("first_content_ms", 400);
            var tooLate = body;
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.clientObservation(
                                                    caller,
                                                    task,
                                                    1,
                                                    JSON.writeValueAsBytes(tooLate)))
                            .status);
            body = data(UUID.randomUUID().toString());
            body.put("user_id", "private");
            var withContent = body;
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.clientObservation(
                                                    caller,
                                                    task,
                                                    1,
                                                    JSON.writeValueAsBytes(withContent)))
                            .status);
            f.base.db.update("UPDATE agent_api_task SET created_at=1 WHERE task_id=?", task);
            var expired = data(UUID.randomUUID().toString());
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.clientObservation(
                                                    caller,
                                                    task,
                                                    1,
                                                    JSON.writeValueAsBytes(expired)))
                            .status);
        }
    }
}
