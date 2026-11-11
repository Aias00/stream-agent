package org.streamagent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.api.*;

import java.util.*;

class RoutedIncidentHttpTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebFlux
    static class Config {}

    @Test
    void incidentsAreAuthenticatedStrictAndReadScoped() throws Exception {
        try (var f = new TaskRoutingTest.Fixture();
                var database = new TaskRoutingHttpTest.Database();
                var context = new AnnotationConfigApplicationContext()) {
            var incidents =
                    new RoutedIncidents(
                            f.base.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.base.db.getDataSource())),
                            f.access,
                            f.routing,
                            f.executions,
                            TaskRoutingTest.JSON);
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.routing.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(Config.class);
            context.registerBean(
                    RoutedIncidentController.class,
                    () ->
                            new RoutedIncidentController(
                                    database, f.access, new ApiTransport(false), incidents));
            context.registerBean(ApiProblems.class);
            context.refresh();
            var http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .baseUrl("https://example.test")
                            .build();
            var body =
                    Map.of(
                            "event_key",
                            "ci.run.1",
                            "task_type",
                            "ci.failure",
                            "code",
                            "CI_FAILED",
                            "evidence_ref",
                            "https://github.com/example/project/actions/runs/1");
            http.post()
                    .uri("/api/v3/incidents")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            http.post()
                    .uri("/api/v3/incidents")
                    .header("X-API-Key", f.credential.apiKey())
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("PENDING");
            http.post()
                    .uri("/api/v3/incidents")
                    .header("X-API-Key", f.credential.apiKey())
                    .bodyValue(Map.of("unknown", "x"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            http.get()
                    .uri("/api/v3/incidents")
                    .header("X-API-Key", f.credential.apiKey())
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(1);
        }
    }

    @Test
    void adminActionsRequireManagementAuthenticationAndMutationAuthorization() throws Exception {
        try (var f = new TaskRoutingTest.Fixture();
                var database = new TaskRoutingHttpTest.Database();
                var context = new AnnotationConfigApplicationContext()) {
            var incidents = RoutedIncidentsTest.service(f);
            String id =
                    (String)
                            incidents
                                    .report(f.caller, RoutedIncidentsTest.report("admin-http"))
                                    .get("incident_id");
            var admin = org.mockito.Mockito.mock(org.streamagent.domain.admin.AdminSecurity.class);
            org.mockito.Mockito.when(
                            admin.authenticate(
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.eq(false)))
                    .thenReturn(
                            new org.streamagent.domain.admin.AdminSecurity.Session(
                                    "operator", "csrf", Long.MAX_VALUE));
            org.mockito.Mockito.when(
                            admin.authenticate(
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.eq(true)))
                    .thenThrow(
                            new org.streamagent.domain.admin.AdminSecurity.Rejected(
                                    org.springframework.http.HttpStatus.FORBIDDEN,
                                    "CSRF_REJECTED"));
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.routing.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(Config.class);
            context.registerBean(
                    RoutedIncidentAdminController.class,
                    () ->
                            new RoutedIncidentAdminController(
                                    incidents, admin, new ApiTransport(false), database));
            context.registerBean(ApiProblems.class);
            context.refresh();
            var http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .baseUrl("https://example.test")
                            .build();
            String path = "/api/admin/console/integrations/clients/alpha/incidents/" + id;
            http.get()
                    .uri(path)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.manual.revision")
                    .isEqualTo(0);
            var body =
                    Map.of(
                            "revision",
                            0,
                            "action",
                            "CLAIM",
                            "note",
                            "Investigating",
                            "evidence_ref",
                            "");
            http.post()
                    .uri(path + "/actions")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            org.mockito.Mockito.when(
                            admin.authenticate(
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.eq(true)))
                    .thenReturn(
                            new org.streamagent.domain.admin.AdminSecurity.Session(
                                    "operator", "csrf", Long.MAX_VALUE));
            http.post()
                    .uri(path + "/actions")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.manual.assignee")
                    .isEqualTo("operator");
            http.get()
                    .uri(path.replace("/alpha/", "/other/"))
                    .exchange()
                    .expectStatus()
                    .isNotFound();
        }
    }
}
