package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.*;

class AdminExecutionTrialsControllerTest {
    static final String KEY = "11111111-1111-4111-8111-111111111111",
            TASK = "22222222-2222-4222-8222-222222222222";
    static final String PATH =
            "/api/admin/console/integrations/clients/application/execution-trials";
    static final String BODY =
            "{\"capability_id\":\"published\",\"capability_version\":\"1\",\"input\":{\"text\":\"PRIVATE_INPUT\"}}";

    static class Fixture implements AutoCloseable {
        final DatabaseTasks database = new DatabaseTasks();
        final AdminExecutionTrials trials = mock(AdminExecutionTrials.class);
        final ExecutionTasks tasks = mock(ExecutionTasks.class);
        final AdminSecurity admin = mock(AdminSecurity.class);
        final ApiTransport transport = mock(ApiTransport.class);
        final AdminExecutionTrialsController controller =
                new AdminExecutionTrialsController(trials, tasks, admin, database, transport);

        Fixture() {
            when(admin.authenticate(any(), anyBoolean()))
                    .thenReturn(new AdminSecurity.Session("actor", "csrf", Long.MAX_VALUE));
        }

        MockServerHttpRequest request() {
            return MockServerHttpRequest.post(PATH)
                    .queryParam("key_id", KEY)
                    .header("Idempotency-Key", "command")
                    .build();
        }

        public void close() {
            database.close();
        }
    }

    @Test
    void submitKeepsTheAdminIdentityAndHttpTraceAcrossTheDatabaseBoundary() throws Exception {
        try (var f = new Fixture()) {
            var input = new ObjectMapper().readTree("{\"text\":\"PRIVATE_INPUT\"}");
            var requestBody = new ExecutionTasks.Request("published", "1", input, null);
            when(f.tasks.request(any())).thenReturn(requestBody);
            String parent = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
            when(f.trials.submit(
                            eq("application"),
                            eq(KEY),
                            eq("command"),
                            eq(requestBody),
                            eq(parent),
                            eq("actor")))
                    .thenAnswer(
                            call -> {
                                assertTrue(Thread.currentThread().isVirtual());
                                return Map.of("id", TASK);
                            });
            var request =
                    MockServerHttpRequest.post(PATH)
                            .queryParam("key_id", KEY)
                            .header("Idempotency-Key", "command")
                            .header("traceparent", parent)
                            .build();
            var response =
                    f.controller.submit(request, "application", BODY).block(Duration.ofSeconds(3));
            assertNotNull(response);
            assertEquals(202, response.getStatusCode().value());
            assertEquals(
                    PATH + "/" + TASK + "?key_id=" + KEY,
                    response.getHeaders().getLocation().toString());
            verify(f.admin).authenticate(request, true);
            verify(f.transport).require(request);
            verify(f.trials).submit("application", KEY, "command", requestBody, parent, "actor");
        }
    }

    @Test
    void readsRequireTheManagementSessionAndPassTheSelectedClientAndKey() {
        try (var f = new Fixture()) {
            var request = f.request();
            var page = new CatalogPage<Map<String, Object>>(List.of(), null);
            when(f.trials.capabilities("application", KEY, 11, "cap-page")).thenReturn(page);
            when(f.trials.recent("application", KEY, 7, "trial-page")).thenReturn(page);
            when(f.trials.view("application", KEY, TASK)).thenReturn(Map.of("id", TASK));
            when(f.trials.result("application", KEY, TASK)).thenReturn(Map.of("data", Map.of()));
            assertSame(
                    page,
                    f.controller
                            .capabilities(request, "application", 11, "cap-page")
                            .block(Duration.ofSeconds(3)));
            assertSame(
                    page,
                    f.controller
                            .recent(request, "application", 7, "trial-page")
                            .block(Duration.ofSeconds(3)));
            f.controller.view(request, "application", TASK).block(Duration.ofSeconds(3));
            f.controller.result(request, "application", TASK).block(Duration.ofSeconds(3));
            verify(f.admin, times(4)).authenticate(request, false);
            verify(f.trials).view("application", KEY, TASK);
            verify(f.trials).result("application", KEY, TASK);
        }
    }

    @Test
    void administratorRejectionStopsAllTrialAccessBeforeParsingOrDomainCalls() {
        try (var f = new Fixture()) {
            var denied =
                    new AdminSecurity.Rejected(
                            org.springframework.http.HttpStatus.FORBIDDEN, "invalid_admin_csrf");
            when(f.admin.authenticate(any(), eq(true))).thenThrow(denied);
            assertSame(
                    denied,
                    assertThrows(
                            AdminSecurity.Rejected.class,
                            () ->
                                    f.controller
                                            .submit(f.request(), "application", BODY)
                                            .block(Duration.ofSeconds(3))));
            assertSame(
                    denied,
                    assertThrows(
                            AdminSecurity.Rejected.class,
                            () ->
                                    f.controller
                                            .cancel(
                                                    f.request(),
                                                    "application",
                                                    TASK,
                                                    "{\"expected_revision\":1}")
                                            .block(Duration.ofSeconds(3))));
            verifyNoInteractions(f.tasks, f.trials);
        }
    }

    @Test
    void strictJsonAndCredentialSelectionRejectAmbiguity() {
        try (var f = new Fixture()) {
            for (String raw : List.of("[]", "{} {}", "{\"input\":{},\"input\":{}}", "{bad"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .submit(f.request(), "application", raw)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            var tooLarge = "{\"input\":\"" + "€".repeat(22000) + "\"}";
            assertEquals(
                    413,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.controller
                                                    .submit(f.request(), "application", tooLarge)
                                                    .block(Duration.ofSeconds(3)))
                            .status);
            for (var request :
                    List.of(
                            MockServerHttpRequest.post(PATH).build(),
                            MockServerHttpRequest.post(PATH)
                                    .queryParam("key_id", "not-an-id")
                                    .build(),
                            MockServerHttpRequest.post(PATH).queryParam("key_id", KEY, KEY).build(),
                            MockServerHttpRequest.post(PATH)
                                    .queryParam("key_id", KEY)
                                    .header("Idempotency-Key", "a", "b")
                                    .build()))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .submit(request, "application", BODY)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            for (String header : List.of("Authorization", "X-API-Key")) {
                var request =
                        MockServerHttpRequest.get(PATH)
                                .queryParam("key_id", KEY)
                                .header(header, "PRIVATE_CREDENTIAL")
                                .build();
                assertEquals(
                        "AMBIGUOUS_AUTHENTICATION",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .view(request, "application", TASK)
                                                        .block(Duration.ofSeconds(3)))
                                .code);
            }
            verifyNoInteractions(f.tasks, f.trials);
        }
    }

    @Test
    void cancellationRetainsStrictRevisionAndItsIndependentCommandKey() {
        try (var f = new Fixture()) {
            for (String body :
                    List.of(
                            "{}",
                            "{\"expected_revision\":-1}",
                            "{\"expected_revision\":1.5}",
                            "{\"expected_revision\":\"1\"}",
                            "{\"expected_revision\":9007199254740992}",
                            "{\"expected_revision\":1,\"force\":true}"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.controller
                                                        .cancel(
                                                                f.request(),
                                                                "application",
                                                                TASK,
                                                                body)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(f.trials);
            when(f.trials.cancel("application", KEY, TASK, 12, "command", "actor"))
                    .thenReturn(Map.of("command_id", "receipt"));
            assertEquals(
                    "receipt",
                    f.controller
                            .cancel(f.request(), "application", TASK, "{\"expected_revision\":12}")
                            .block(Duration.ofSeconds(3))
                            .get("command_id"));
            verify(f.trials).cancel("application", KEY, TASK, 12, "command", "actor");
        }
    }

    @Test
    void trialsShareTheUnifiedFeatureFlagAndGlobalProblemMapper() {
        var condition =
                AdminExecutionTrialsController.class.getAnnotation(ConditionalOnProperty.class);
        assertEquals(
                Set.of("agent.api.enabled", "agent.api.executions-enabled"),
                Set.of(condition.name()));
        assertEquals("true", condition.havingValue());
        assertTrue(
                List.of(
                                ApiProblems.class
                                        .getAnnotation(
                                                org.springframework.web.bind.annotation
                                                        .RestControllerAdvice.class)
                                        .assignableTypes())
                        .contains(AdminExecutionTrialsController.class));
    }
}
