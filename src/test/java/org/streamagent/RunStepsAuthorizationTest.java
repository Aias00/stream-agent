package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.gateway.context.ContextController;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

class RunStepsAuthorizationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @TestConfiguration
    @EnableWebFlux
    static class WebConfiguration {}

    static final class Harness implements AutoCloseable {
        final DurableStoreTest.Fixture fixture;
        final DatabaseTasks tasks = new DatabaseTasks();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final WebTestClient http;

        Harness(String backend) {
            fixture = new DurableStoreTest.Fixture(backend);
            var security =
                    new SessionSecurity(
                            fixture.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            ReflectionTestUtils.setField(fixture.store, "security", security);
            var transaction =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    fixture.db.getDataSource()));
            var governance =
                    new org.streamagent.domain.security.TenantGovernance(
                            fixture.db, transaction, true, 100, 100000, 200000);
            ReflectionTestUtils.setField(fixture.store, "governance", governance);
            context.registerBean(
                    org.streamagent.domain.security.TenantGovernance.class, () -> governance);
            var controller =
                    new ContextController(
                            fixture.store,
                            tasks,
                            null,
                            null,
                            null,
                            null,
                            new TaskMetrics(fixture.db, meters));
            context.registerBean(SessionSecurity.class, () -> security);
            context.registerBean(ContextController.class, () -> controller);
            context.register(WebConfiguration.class);
            context.refresh();
            http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .responseTimeout(Duration.ofSeconds(5))
                            .build();
        }

        DurableStore.Credentials session(Set<String> permissions) {
            return fixture.store.create(
                    UUID.randomUUID().toString(),
                    new SessionSecurity.Identity(
                            "steps-tenant",
                            "alice",
                            permissions,
                            Map.of(),
                            System.currentTimeMillis() + 60000));
        }

        DurableStore.Run run(DurableStore.Credentials credentials) {
            var binding =
                    fixture.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            return fixture.store.claim(
                    fixture.store
                            .accept(binding, DurableStoreTest.command(1, "private step input"))
                            .runId(),
                    "steps-worker",
                    60000);
        }

        WebTestClient.ResponseSpec get(
                DurableStore.Credentials credentials, String session, String run) {
            return http.get()
                    .uri("/api/sessions/" + session + "/runs/" + run + "/steps")
                    .header("Authorization", "Bearer " + credentials.resume_token())
                    .header("X-Client-Stream", credentials.client_stream_id())
                    .exchange();
        }

        @Override
        public void close() {
            context.close();
            tasks.close();
            meters.close();
            fixture.close();
        }
    }

    static JsonNode body(WebTestClient.ResponseSpec response) {
        return Objects.requireNonNull(
                response.expectStatus()
                        .isOk()
                        .expectBody(JsonNode.class)
                        .returnResult()
                        .getResponseBody());
    }

    static JsonNode step(JsonNode rows, String key) {
        for (var row : rows) if (key.equals(row.path("step_key").asText())) return row;
        fail("Missing persisted step " + key);
        return null;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void returnsPersistedStepLifecycleWithoutChangingRowsOrExposingRunInternals(String backend) {
        try (var h = new Harness(backend)) {
            var credentials = h.session(Set.of("runs:read", "runs:execute"));
            var run = h.run(credentials);
            h.fixture.store.step(run, "RAG", "RUNNING");
            h.fixture.store.step(run, "RAG", "COMPLETED");
            h.fixture.store.step(run, "LLM", "RUNNING");
            var persisted =
                    h.fixture.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? ORDER BY step_key", run.id());
            var rows = body(h.get(credentials, credentials.session_id(), run.id()));
            assertTrue(rows.isArray());
            assertEquals(2, rows.size());
            for (var row : rows) {
                var fields = new HashSet<String>();
                row.fieldNames().forEachRemaining(fields::add);
                assertEquals(
                        Set.of("step_key", "status", "started_at", "finished_at", "updated_at"),
                        fields);
                assertTrue(row.path("started_at").asLong() > 0);
                assertTrue(row.path("updated_at").asLong() >= row.path("started_at").asLong());
            }
            var rag = step(rows, "RAG");
            assertEquals("COMPLETED", rag.path("status").asText());
            assertTrue(rag.path("finished_at").asLong() >= rag.path("started_at").asLong());
            var llm = step(rows, "LLM");
            assertEquals("RUNNING", llm.path("status").asText());
            assertEquals(0, llm.path("finished_at").asLong());
            assertEquals(
                    persisted,
                    h.fixture.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? ORDER BY step_key", run.id()));
            h.fixture.store.step(run, "LLM", "FAILED");
            var failed = step(body(h.get(credentials, credentials.session_id(), run.id())), "LLM");
            assertEquals("FAILED", failed.path("status").asText());
            assertTrue(failed.path("finished_at").asLong() >= failed.path("started_at").asLong());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cannotReadAnotherSessionsRunEvenWithTheSameTenantUserAndReadScope(String backend) {
        try (var h = new Harness(backend)) {
            var owner = h.session(Set.of("runs:read", "runs:execute"));
            var other = h.session(Set.of("runs:read", "runs:execute"));
            var run = h.run(owner);
            h.fixture.store.step(run, "LLM", "RUNNING");
            assertEquals(1, body(h.get(owner, owner.session_id(), run.id())).size());
            assertTrue(body(h.get(other, other.session_id(), run.id())).isEmpty());
            h.get(other, owner.session_id(), run.id()).expectStatus().isUnauthorized();
            var otherRun = h.run(other);
            h.fixture.store.step(otherRun, "RAG", "COMPLETED");
            assertTrue(body(h.get(owner, owner.session_id(), otherRun.id())).isEmpty());
            assertTrue(
                    body(h.get(owner, owner.session_id(), UUID.randomUUID().toString())).isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void optionalRunProjectionsRemainAuthorizedWhenTheirComponentsAreAbsent(String backend) {
        try (var h = new Harness(backend)) {
            var owner = h.session(Set.of("runs:read", "runs:execute"));
            var run = h.run(owner);
            var denied = h.session(Set.of("knowledge:read"));
            for (String section : List.of("routing", "preflight")) {
                h.http.get()
                        .uri(
                                "/api/sessions/"
                                        + owner.session_id()
                                        + "/runs/"
                                        + run.id()
                                        + "/"
                                        + section)
                        .header("Authorization", "Bearer " + owner.resume_token())
                        .header("X-Client-Stream", owner.client_stream_id())
                        .exchange()
                        .expectStatus()
                        .isNotFound();
                h.http.get()
                        .uri(
                                "/api/sessions/"
                                        + denied.session_id()
                                        + "/runs/"
                                        + run.id()
                                        + "/"
                                        + section)
                        .header("Authorization", "Bearer " + denied.resume_token())
                        .header("X-Client-Stream", denied.client_stream_id())
                        .exchange()
                        .expectStatus()
                        .isForbidden();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void requiresReadPermissionValidCapabilityAndMatchingClientStream(String backend) {
        try (var h = new Harness(backend)) {
            var owner = h.session(Set.of("runs:read", "runs:execute"));
            var run = h.run(owner);
            h.fixture.store.step(run, "LLM", "RUNNING");
            var denied = h.session(Set.of("knowledge:read"));
            h.get(denied, denied.session_id(), run.id()).expectStatus().isForbidden();
            h.get(
                            new DurableStore.Credentials(
                                    owner.session_id(), "invalid-token", owner.client_stream_id()),
                            owner.session_id(),
                            run.id())
                    .expectStatus()
                    .isUnauthorized();
            h.get(
                            new DurableStore.Credentials(
                                    owner.session_id(),
                                    owner.resume_token(),
                                    "another-client-stream"),
                            owner.session_id(),
                            run.id())
                    .expectStatus()
                    .isUnauthorized();
            h.fixture.db.update(
                    "UPDATE agent_session SET identity_expires_at=0 WHERE session_id=?",
                    owner.session_id());
            h.get(owner, owner.session_id(), run.id()).expectStatus().isUnauthorized();
        }
    }
}
