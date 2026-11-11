package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.*;

class ExecutionAdminControllerTest {
    @Test
    void administratorMutationsAuthenticateOriginAndCsrfBeforeStrictParsing() {
        var database = new DatabaseTasks();
        try {
            var definitions = mock(ExecutionDefinitions.class);
            var admin = mock(AdminSecurity.class);
            var transport = mock(ApiTransport.class);
            var request =
                    MockServerHttpRequest.post(
                                    "/api/admin/console/integrations/execution-definitions")
                            .build();
            when(admin.authenticate(request, true))
                    .thenReturn(new AdminSecurity.Session("operator", "csrf", 1));
            var controller = new ExecutionAdminController(definitions, admin, database, transport);
            for (String body :
                    List.of("{\"mode\":\"SINGLE_AGENT\",\"mode\":\"WORKFLOW\"}", "{} {}", "null"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                controller
                                                        .publish(request, body)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(definitions);
            verify(transport, times(3)).require(request);
            verify(admin, times(3)).authenticate(request, true);
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            controller
                                                    .state(
                                                            request,
                                                            "published",
                                                            "1",
                                                            "{\"enabled\":\"true\"}")
                                                    .block(Duration.ofSeconds(3)))
                            .status);
            controller
                    .state(request, "published", "1", "{\"enabled\":false}")
                    .block(Duration.ofSeconds(3));
            verify(definitions).enable("published", "1", false, "operator");
        } finally {
            database.close();
        }
    }

    @Test
    void independentGrantRevisionAndActorReachTheDomainWithoutGrantCoercion() {
        var database = new DatabaseTasks();
        try {
            var definitions = mock(ExecutionDefinitions.class);
            var admin = mock(AdminSecurity.class);
            var request = MockServerHttpRequest.put("/").build();
            when(admin.authenticate(request, true))
                    .thenReturn(new AdminSecurity.Session("operator", "csrf", 1));
            var controller =
                    new ExecutionAdminController(
                            definitions, admin, database, mock(ApiTransport.class));
            for (String body :
                    List.of(
                            "{\"expectedRevision\":0,\"grants\":[1]}",
                            "{\"expectedRevision\":0,\"grants\":[\"a@1\",\"a@1\"]}",
                            "{\"expectedRevision\":0,\"grants\":[],\"clientId\":\"other\"}",
                            "{\"expectedRevision\":9007199254740992,\"grants\":[]}"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                controller
                                                        .saveGrants(request, "application", body)
                                                        .block(Duration.ofSeconds(3)))
                                .status);
            verifyNoInteractions(definitions);
            var saved = new ExecutionDefinitions.Grants("application", 2, Set.of("published@1"));
            when(definitions.saveGrants("application", 1, Set.of("published@1"), "operator"))
                    .thenReturn(saved);
            assertSame(
                    saved,
                    controller
                            .saveGrants(
                                    request,
                                    "application",
                                    "{\"expectedRevision\":1,\"grants\":[\"published@1\"]}")
                            .block(Duration.ofSeconds(3)));
            verify(definitions).saveGrants("application", 1, Set.of("published@1"), "operator");
        } finally {
            database.close();
        }
    }
}
