package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.gateway.http.DatabaseTasks;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

class ExecutionApiControllerTest {
    static final class Fixture implements AutoCloseable {
        final DatabaseTasks database = new DatabaseTasks();
        final ApiAccess access = mock(ApiAccess.class);
        final ExecutionDefinitions definitions = mock(ExecutionDefinitions.class);
        final ExecutionTasks tasks = mock(ExecutionTasks.class);
        final ApiTransport transport = mock(ApiTransport.class);
        final ApiAccess.Principal principal =
                new ApiAccess.Principal(
                        "application",
                        "key",
                        Set.of("tasks:create", "tasks:read", "tasks:cancel", "capabilities:read"));
        final ExecutionApiController controller =
                new ExecutionApiController(database, access, definitions, tasks, transport);

        Fixture() {
            when(transport.authenticate(any(), eq(access), anyString())).thenCallRealMethod();
            when(access.authenticate(eq("private-key"), anyString(), eq(""), eq("")))
                    .thenReturn(principal);
            when(tasks.submit(eq(principal), eq("command"), any(), anyString()))
                    .thenReturn(Map.of("id", "execution"));
        }

        MockServerHttpRequest request() {
            return MockServerHttpRequest.post("/api/v3/tasks")
                    .header("X-API-Key", "private-key")
                    .header("Idempotency-Key", "command")
                    .build();
        }

        public void close() {
            database.close();
        }
    }

    @Test
    void strictJsonRejectsDuplicateTrailingDeepAndNonObjectBodies() {
        try (var f = new Fixture()) {
            for (String body :
                    List.of(
                            "{\"input\":{},\"input\":{}}",
                            "{} {}",
                            "[]",
                            "{broken",
                            "{\"nested\":" + "[".repeat(25) + "0" + "]".repeat(25) + "}"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .submit(f.request(), body)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(f.tasks);
        }
    }

    @Test
    void byteBoundaryAndCapturedTraceCrossTheVirtualDatabaseThread() {
        try (var f = new Fixture()) {
            String prefix = "{\"input\":\"", suffix = "\"}";
            int remaining = 65536 - prefix.length() - suffix.length();
            String body = prefix + "€".repeat(remaining / 3) + "a".repeat(remaining % 3) + suffix;
            assertEquals(65536, body.getBytes(StandardCharsets.UTF_8).length);
            String parent = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
            var request =
                    MockServerHttpRequest.post("/api/v3/tasks")
                            .header("X-API-Key", "private-key")
                            .header("Idempotency-Key", "command")
                            .header("traceparent", parent)
                            .build();
            when(f.tasks.submit(eq(f.principal), eq("command"), any(), eq(parent)))
                    .thenAnswer(
                            call -> {
                                assertTrue(Thread.currentThread().isVirtual());
                                return Map.of("id", "execution");
                            });
            var accepted = f.controller.submit(request, body).block(Duration.ofSeconds(3));
            assertNotNull(accepted);
            assertEquals(202, accepted.getStatusCode().value());
            assertEquals("/api/v3/tasks/execution", accepted.getHeaders().getLocation().toString());
            verify(f.tasks).submit(eq(f.principal), eq("command"), any(), eq(parent));
            clearInvocations(f.tasks);
            assertEquals(
                    413,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.controller
                                                    .submit(f.request(), body + " ")
                                                    .block(Duration.ofSeconds(3)))
                            .status);
            verifyNoInteractions(f.tasks);
        }
    }

    @Test
    void scopeAndPrincipalArePassedToEveryOperationAndCatalogIsClientSpecific() {
        try (var f = new Fixture()) {
            var client = mock(ApiAccess.Client.class);
            when(f.access.client("application")).thenReturn(client);
            var page =
                    new CatalogPage<Map<String, Object>>(List.of(Map.of("id", "published")), null);
            when(f.definitions.publicPage(client, 17, "cursor")).thenReturn(page);
            assertSame(
                    page,
                    f.controller
                            .capabilities(f.request(), 17, "cursor")
                            .block(Duration.ofSeconds(3)));
            verify(f.access).authenticate("private-key", "capabilities:read", "", "");
            when(f.tasks.view(f.principal, "first")).thenReturn(Map.of("id", "first"));
            when(f.tasks.result(f.principal, "second")).thenReturn(Map.of("data", Map.of()));
            f.controller.task(f.request(), "first").block(Duration.ofSeconds(3));
            f.controller.result(f.request(), "second").block(Duration.ofSeconds(3));
            verify(f.tasks).view(f.principal, "first");
            verify(f.tasks).result(f.principal, "second");
            verify(f.access, times(2)).authenticate("private-key", "tasks:read", "", "");
        }
    }

    @Test
    void cancelAcceptsOnlySafeRevisionAndRejectsAmbiguousCredentials() {
        try (var f = new Fixture()) {
            for (String body :
                    List.of(
                            "{}",
                            "{\"expected_revision\":-1}",
                            "{\"expected_revision\":1.5}",
                            "{\"expected_revision\":\"1\"}",
                            "{\"expected_revision\":9007199254740992}",
                            "{\"expected_revision\":0,\"mode\":\"WORKFLOW\"}"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .cancel(f.request(), "task", body)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(f.tasks);
            when(f.tasks.cancel(f.principal, "task", 0, "command"))
                    .thenReturn(Map.of("command_id", "accepted"));
            assertEquals(
                    "accepted",
                    f.controller
                            .cancel(f.request(), "task", "{\"expected_revision\":0}")
                            .block(Duration.ofSeconds(3))
                            .get("command_id"));
            verify(f.access, atLeastOnce()).authenticate("private-key", "tasks:cancel", "", "");
            clearInvocations(f.tasks);
            for (var request :
                    List.of(
                            MockServerHttpRequest.post("/")
                                    .header("X-API-Key", "private-key", "another")
                                    .build(),
                            MockServerHttpRequest.post("/")
                                    .header("X-API-Key", "private-key")
                                    .header("Authorization", "Bearer other")
                                    .build()))
                assertEquals(
                        401,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .submit(request, "{}")
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(f.tasks);
        }
    }

    @Test
    void unifiedControllersDoNotDependOnLegacyWorkflowOrAgentTaskFlags() {
        for (var type : List.of(ExecutionApiController.class, ExecutionAdminController.class)) {
            var condition = type.getAnnotation(ConditionalOnProperty.class);
            assertEquals(
                    Set.of("agent.api.enabled", "agent.api.executions-enabled"),
                    Set.of(condition.name()));
            assertEquals("true", condition.havingValue());
            assertFalse(condition.matchIfMissing());
        }
    }
}
