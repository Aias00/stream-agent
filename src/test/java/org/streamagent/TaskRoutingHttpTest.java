package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.function.BodyInserters;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.*;

class TaskRoutingHttpTest {
    static final class Database extends DatabaseTasks implements AutoCloseable {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebFlux
    static class Configuration {}

    @Test
    void publicRoutingEnforcesAuthenticationStrictJsonIdempotencyAndReadScopes() throws Exception {
        try (var f = new TaskRoutingTest.Fixture();
                var db = new Database();
                var context = new AnnotationConfigApplicationContext()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            context.register(Configuration.class);
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.routing.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.registerBean(
                    TaskRoutingController.class,
                    () ->
                            new TaskRoutingController(
                                    db, f.access, new ApiTransport(false), f.routing));
            context.registerBean(ApiProblems.class);
            context.refresh();
            var http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .baseUrl("https://example.test")
                            .responseTimeout(Duration.ofSeconds(5))
                            .build();
            String key = f.credential.apiKey();
            var input = Map.of("task_type", "answer", "text", "hello");
            http.post()
                    .uri("/api/v3/routes/preview")
                    .bodyValue(input)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            http.post()
                    .uri("/api/v3/routes/preview")
                    .header("X-API-Key", key)
                    .bodyValue(input)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store")
                    .expectBody()
                    .jsonPath("$.decision.outcome")
                    .isEqualTo("SELECTED");
            assertEquals(0, f.count("agent_route_decision"));
            http.post()
                    .uri("/api/v3/routes/dispatch")
                    .header("X-API-Key", key)
                    .bodyValue(input)
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            var accepted =
                    http.post()
                            .uri("/api/v3/routes/dispatch")
                            .header("X-API-Key", key)
                            .header("Idempotency-Key", "http")
                            .bodyValue(input)
                            .exchange()
                            .expectStatus()
                            .isAccepted()
                            .expectBody()
                            .returnResult();
            var response = TaskRoutingTest.JSON.readTree(accepted.getResponseBody());
            String id = response.path("id").asText();
            assertFalse(id.isBlank());
            assertTrue(response.has("task_id"));
            http.post()
                    .uri("/api/v3/routes/dispatch")
                    .header("X-API-Key", key)
                    .header("Idempotency-Key", "http")
                    .bodyValue(input)
                    .exchange()
                    .expectStatus()
                    .isAccepted()
                    .expectBody()
                    .jsonPath("$.id")
                    .isEqualTo(id);
            http.get()
                    .uri("/api/v3/routes/decisions/" + id)
                    .header("X-API-Key", key)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.id")
                    .isEqualTo(id);
            String createOnly =
                    f.access
                            .issue(
                                    "alpha",
                                    new ApiAccess.KeyRequest(
                                            Set.of("tasks:create"),
                                            System.currentTimeMillis() + 3600000),
                                    "fixture")
                            .apiKey();
            http.post()
                    .uri("/api/v3/routes/dispatch")
                    .header("X-API-Key", createOnly)
                    .header("Idempotency-Key", "create-only")
                    .bodyValue(input)
                    .exchange()
                    .expectStatus()
                    .isAccepted();
            http.get()
                    .uri("/api/v3/routes/decisions/" + id)
                    .header("X-API-Key", createOnly)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            http.post()
                    .uri("/api/v3/routes/preview")
                    .header("X-API-Key", key)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(BodyInserters.fromValue("{\"text\":\"one\",\"text\":\"two\"}"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            http.post()
                    .uri("/api/v3/routes/preview")
                    .header("X-API-Key", key)
                    .bodyValue(Map.of("text", "x", "source", "trusted-github"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            http.post()
                    .uri("/api/v3/routes/dispatch")
                    .header("X-API-Key", key)
                    .header("Idempotency-Key", "clarify")
                    .bodyValue(Map.of("text", "unrecognized"))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.decision.outcome")
                    .isEqualTo("NO_MATCH")
                    .jsonPath("$.task_id")
                    .doesNotExist();
            assertEquals(2, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void featureIsAbsentByDefault() {
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(
                    TaskRoutingController.class,
                    TaskRoutingAdminController.class,
                    TaskRouting.class);
            context.refresh();
            assertTrue(context.getBeansOfType(TaskRoutingController.class).isEmpty());
            assertTrue(context.getBeansOfType(TaskRouting.class).isEmpty());
        }
    }
}
