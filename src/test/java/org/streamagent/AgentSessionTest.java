package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.admin.AgentConfiguration.Configuration;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.http.SessionController;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.stream.Stream;

class AgentSessionTest {
    @ParameterizedTest
    @MethodSource("databases")
    void disabledOnlyChoiceIsNotAnAuthenticationFailure(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var tasks = new ClosingTasks()) {
            var s = new UserAccessPolicyTest.Setup(f);
            var agents = config(f);
            var alpha = create(agents, "alpha");
            s.policy.update(
                    "tenant",
                    "alice",
                    Set.of("runs:read", "runs:execute"),
                    Set.of("alpha"),
                    0,
                    "admin");
            var identity = s.identity("tenant", "alice");
            f.store.create("before_pause", identity);
            agents.update(disabled(alpha), "admin");
            assertEquals(
                    "agent_disabled",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.create("after_pause", identity))
                            .code);
            var controller = new SessionController(f.store, tasks);
            var security =
                    org.mockito.Mockito.mock(org.streamagent.domain.security.SessionSecurity.class);
            org.mockito.Mockito.when(security.verify("valid")).thenReturn(identity);
            ReflectionTestUtils.setField(controller, "security", security);
            var error =
                    assertThrows(
                            org.springframework.web.server.ResponseStatusException.class,
                            () ->
                                    controller
                                            .create(Map.of("client_stream_id", "new"), "valid")
                                            .block());
            assertEquals(409, error.getStatusCode().value());
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            var forbidden =
                    assertThrows(
                            org.springframework.web.server.ResponseStatusException.class,
                            () ->
                                    controller
                                            .create(
                                                    Map.of(
                                                            "client_stream_id",
                                                            "new",
                                                            "agent_id",
                                                            "default"),
                                                    "valid")
                                            .block());
            assertEquals(403, forbidden.getStatusCode().value());
        }
    }

    static final class ClosingTasks extends DatabaseTasks implements AutoCloseable {}

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static AgentConfiguration config(DurableStoreTest.Fixture f) {
        var config =
                AgentRuntimeConfigurationTest.service(
                        f, new ModelSettings(), AgentRuntimeConfigurationTest.tools());
        ReflectionTestUtils.setField(f.store, "agents", config);
        return config;
    }

    static Configuration create(AgentConfiguration config, String id) {
        return config.create(
                new Configuration(
                        id,
                        0,
                        id,
                        "PRIVATE_PROMPT",
                        true,
                        4000,
                        0,
                        1,
                        8000,
                        128,
                        16000,
                        List.of(),
                        1,
                        0,
                        0),
                "admin");
    }

    static Configuration disabled(Configuration c) {
        return new Configuration(
                c.id(),
                c.revision(),
                c.name(),
                c.systemPrompt(),
                false,
                c.contextMaxCharacters(),
                c.historyTurns(),
                c.ragTopK(),
                c.maxInputTokens(),
                c.maxOutputTokens(),
                c.maxRunTokens(),
                c.allowedTools(),
                c.maxToolCalls(),
                c.maxToolRetries(),
                c.updatedAt());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void initialSessionSelectsAnAllowedAgentAndExplicitSelectionNeverFallsBack(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserAccessPolicyTest.Setup(f);
            var agents = config(f);
            create(agents, "research");
            create(agents, "Research");
            s.policy.update(
                    "tenant",
                    "alice",
                    Set.of("runs:read", "runs:execute"),
                    Set.of("research"),
                    0,
                    "admin");
            var identity = s.identity("tenant", "alice");
            var c = f.store.create("auto", identity);
            assertEquals("research", c.agent_id());
            assertEquals(
                    "research",
                    f.db.queryForObject(
                            "SELECT agent_id FROM agent_session WHERE session_id=?",
                            String.class,
                            c.session_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.create("explicit_default", identity, "default"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.create("case_mismatch", identity, "Research"));
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            s.policy.update(
                    "tenant", "alice", Set.of("runs:read", "runs:execute"), Set.of(), 1, "admin");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.create("none_allowed", identity));
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void pausingBlocksOnlyNewAdmissionsAndKeepsDuplicateAcknowledgementsAndCancellation(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var agents = config(f);
            var alpha = create(agents, "alpha");
            var c = f.store.create("alpha_stream", null, "alpha");
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var command = DurableStoreTest.command(1, "accepted before pause");
            var accepted = f.store.accept(binding, command);
            var run = f.store.claim(accepted.runId(), "worker", 60000);
            agents.update(disabled(alpha), "admin");
            assertTrue(f.store.active(run));
            assertTrue(f.store.accept(binding, command).duplicate());
            var next = DurableStoreTest.command(2, "rejected after pause");
            assertEquals(
                    "agent_disabled",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.accept(binding, next))
                            .code);
            assertEquals(2, f.store.unacceptedSequence(binding, next));
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            var cancel =
                    new DurableStore.Command(
                            UUID.randomUUID().toString(), 2, "interrupt", "", run.id(), null);
            f.store.accept(binding, cancel);
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertEquals(
                    "agent_disabled",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.create("new_disabled", null, "alpha"))
                            .code);
            assertEquals("default", f.store.create("new_default").agent_id());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sessionCatalogueFiltersAccessAndNeverDisclosesRuntimeConfiguration(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var tasks = new ClosingTasks()) {
            var s = new UserAccessPolicyTest.Setup(f);
            var agents = config(f);
            create(agents, "alpha");
            var hidden = create(agents, "paused");
            agents.update(disabled(hidden), "admin");
            s.policy.update(
                    "tenant",
                    "alice",
                    Set.of("runs:read", "runs:execute"),
                    Set.of("alpha", "paused"),
                    0,
                    "admin");
            var c = f.store.create("catalogue", s.identity("tenant", "alice"));
            var controller = new SessionController(f.store, tasks);
            ReflectionTestUtils.setField(controller, "security", s.security);
            ReflectionTestUtils.setField(controller, "agents", agents);
            var result =
                    controller
                            .agents(
                                    c.session_id(),
                                    "Bearer " + c.resume_token(),
                                    c.client_stream_id())
                            .block();
            assertEquals(Map.of("items", List.of(Map.of("id", "alpha", "name", "alpha"))), result);
            assertFalse(
                    new ObjectMapper().valueToTree(result).toString().contains("PRIVATE_PROMPT"));
            assertThrows(
                    org.springframework.web.server.ResponseStatusException.class,
                    () ->
                            controller
                                    .agents(c.session_id(), "Bearer wrong", c.client_stream_id())
                                    .block());
        }
    }
}
