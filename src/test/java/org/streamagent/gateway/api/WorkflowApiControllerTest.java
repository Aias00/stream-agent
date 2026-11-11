package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

class WorkflowApiControllerTest {
    static final class Fixture implements AutoCloseable {
        final DatabaseTasks database = new DatabaseTasks();
        final ApiAccess access = mock(ApiAccess.class);
        final ApiWorkflows workflows = mock(ApiWorkflows.class);
        final ApiTransport transport = mock(ApiTransport.class);
        final ApiAccess.Principal caller =
                new ApiAccess.Principal(
                        "application", "key", Set.of("tasks:create", "tasks:read", "tasks:cancel"));
        final WorkflowApiController controller =
                new WorkflowApiController(database, access, workflows, transport);

        Fixture() {
            when(transport.authenticate(any(), eq(access), anyString())).thenCallRealMethod();
            when(access.authenticate(eq("private-key"), anyString(), eq(""), eq("")))
                    .thenReturn(caller);
            when(workflows.submit(eq(caller), eq("command"), any(), anyString()))
                    .thenReturn(Map.of("id", "workflow"));
        }

        MockServerHttpRequest request() {
            return MockServerHttpRequest.post("/api/v2/workflows")
                    .header("X-API-Key", "private-key")
                    .header("Idempotency-Key", "command")
                    .build();
        }

        public void close() {
            database.close();
        }
    }

    @Test
    void strictJsonRejectsDuplicateTrailingDeepAndNonObjectBodiesBeforeAdmission() {
        try (var f = new Fixture()) {
            for (String body :
                    List.of(
                            "{\"nodes\":[],\"nodes\":[]}",
                            "{} {}",
                            "[]",
                            "{broken",
                            "{\"nested\":" + "[".repeat(25) + "0" + "]".repeat(25) + "}")) {
                var error =
                        assertThrows(
                                ApiProblem.class,
                                () ->
                                        f.controller
                                                .submit(f.request(), body)
                                                .block(Duration.ofSeconds(3)));
                assertEquals(400, error.status);
            }
            verifyNoInteractions(f.workflows);
        }
    }

    @Test
    void requestBudgetCountsUtf8BytesAndAllowsExactly64KiB() {
        try (var f = new Fixture()) {
            String prefix = "{\"input\":\"", suffix = "\"}";
            int remaining = 65536 - prefix.length() - suffix.length();
            String body = prefix + "€".repeat(remaining / 3) + "a".repeat(remaining % 3) + suffix;
            assertEquals(65536, body.getBytes(StandardCharsets.UTF_8).length);
            assertTrue(body.length() < 65536);
            var accepted = f.controller.submit(f.request(), body).block(Duration.ofSeconds(3));
            assertNotNull(accepted);
            assertEquals(202, accepted.getStatusCode().value());
            assertEquals(
                    "/api/v2/workflows/workflow", accepted.getHeaders().getLocation().toString());
            clearInvocations(f.workflows);
            var error =
                    assertThrows(
                            ApiProblem.class,
                            () ->
                                    f.controller
                                            .submit(f.request(), body + " ")
                                            .block(Duration.ofSeconds(3)));
            assertEquals(413, error.status);
            verifyNoInteractions(f.workflows);
        }
    }

    @Test
    void cancellationRequiresOnlyOneNonnegativeSafeIntegerRevision() {
        try (var f = new Fixture()) {
            for (String body :
                    List.of(
                            "{}",
                            "{\"expected_revision\":-1}",
                            "{\"expected_revision\":1.5}",
                            "{\"expected_revision\":\"1\"}",
                            "{\"expected_revision\":9007199254740992}",
                            "{\"expected_revision\":0,\"extra\":true}",
                            "{\"expected_revision\":0,\"expected_revision\":0}")) {
                var error =
                        assertThrows(
                                ApiProblem.class,
                                () ->
                                        f.controller
                                                .cancel(f.request(), "workflow", body)
                                                .block(Duration.ofSeconds(3)));
                assertEquals(400, error.status);
            }
            verifyNoInteractions(f.workflows);
            when(f.workflows.cancel(f.caller, "workflow", 0, "command"))
                    .thenReturn(Map.of("command_id", "accepted"));
            assertEquals(
                    "accepted",
                    f.controller
                            .cancel(f.request(), "workflow", "{\"expected_revision\":0}")
                            .block(Duration.ofSeconds(3))
                            .get("command_id"));
            verify(f.access, atLeastOnce()).authenticate("private-key", "tasks:cancel", "", "");
        }
    }
}
