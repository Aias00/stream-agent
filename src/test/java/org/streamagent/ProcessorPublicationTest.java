package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.ExecutionProcessors;
import org.streamagent.domain.execution.ProcessorPlan;

import java.util.*;
import java.util.stream.Stream;

class ProcessorPublicationTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static ExecutionProcessors registry() {
        return new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);
    }

    static ProcessorPlan context(String text) {
        return plan(ProcessorPlan.Kind.CONTEXT, "context.static", "1", Map.of("text", text));
    }

    static ProcessorPlan plan(
            ProcessorPlan.Kind kind, String id, String version, Map<String, Object> config) {
        return new ProcessorPlan(
                List.of(new ProcessorPlan.Binding(kind, id, version, JSON.valueToTree(config))));
    }

    static AgentConfiguration.Configuration withPlan(
            AgentConfiguration.Configuration a, ProcessorPlan plan) {
        return new AgentConfiguration.Configuration(
                a.id(),
                a.revision(),
                a.name(),
                a.systemPrompt(),
                a.enabled(),
                a.contextMaxCharacters(),
                a.historyTurns(),
                a.ragTopK(),
                a.maxInputTokens(),
                a.maxOutputTokens(),
                a.maxRunTokens(),
                a.allowedTools(),
                a.maxToolCalls(),
                a.maxToolRetries(),
                a.updatedAt(),
                plan);
    }

    @Test
    void absentPlanPreservesLegacyAgentBytesAndHashes() throws Exception {
        String legacy =
                "{\"id\":\"legacy\",\"revision\":0,\"name\":\"Legacy\",\"systemPrompt\":\"Return"
                    + " JSON.\",\"enabled\":true,\"contextMaxCharacters\":16000,\"historyTurns\":0,\"ragTopK\":1,\"maxInputTokens\":16000,\"maxOutputTokens\":2048,\"maxRunTokens\":64000,\"allowedTools\":[],\"maxToolCalls\":4,\"maxToolRetries\":0,\"updatedAt\":0}";
        var restored = JSON.readValue(legacy, AgentConfiguration.Configuration.class);
        var constructed =
                new AgentConfiguration.Configuration(
                        "legacy",
                        0,
                        "Legacy",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        4,
                        0,
                        0);
        assertNull(restored.processors());
        assertEquals(restored, constructed);
        String encoded = JSON.writeValueAsString(restored);
        assertEquals(legacy, encoded);
        assertEquals(ApiAccess.hash(legacy), ApiAccess.hash(encoded));
        var definition =
                new ApiAccess.Definition(
                        new ApiAccess.Capability(
                                "legacy",
                                "1",
                                "legacy",
                                ApiAgentTaskAccessTest.INPUT,
                                ApiAgentTaskAccessTest.OUTPUT,
                                120),
                        restored,
                        "schema");
        assertFalse(JSON.writeValueAsString(definition).contains("processors"));
        assertEquals(
                "8fa21055bf979cdb647384cd6843c49243148cfde64a5af520c75a7739e50c75",
                ApiAgentTaskAccessTest.policy().fingerprint());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void adminPlanUpdatesPreserveRevisionChecksAndRejectUnavailableBindings(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            ReflectionTestUtils.setField(f.agents, "executionProcessors", registry());
            var first = context("First reference.");
            var second = context("Second reference.");
            var created =
                    f.agents.create(
                            withPlan(
                                    ApiAgentTaskAccessTest.agent("processed", List.of(), 0), first),
                            "admin");
            assertEquals(1, created.revision());
            assertEquals(first, f.agents.get("processed").processors());
            var saved = f.agents.update(withPlan(created, second), "admin");
            assertEquals(2, saved.revision());
            assertEquals(second, saved.processors());
            assertEquals(saved, f.agents.get("processed"));
            assertThrows(
                    AgentConfiguration.Conflict.class,
                    () -> f.agents.update(withPlan(created, first), "stale-admin"));
            for (var invalid :
                    List.of(
                            plan(ProcessorPlan.Kind.CONTEXT, "missing", "1", Map.of()),
                            plan(
                                    ProcessorPlan.Kind.CONTEXT,
                                    "context.static",
                                    "99",
                                    Map.of("text", "reference")),
                            plan(
                                    ProcessorPlan.Kind.MODEL,
                                    "context.static",
                                    "1",
                                    Map.of("text", "reference")),
                            plan(
                                    ProcessorPlan.Kind.CONTEXT,
                                    "context.static",
                                    "1",
                                    Map.of("text", "reference", "unexpected", true)),
                            plan(
                                    ProcessorPlan.Kind.MODEL,
                                    "model.output-limit",
                                    "1",
                                    Map.of("max_characters", 0)))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> f.agents.update(withPlan(saved, invalid), "admin"));
                assertEquals(saved, f.agents.get("processed"));
            }
            ReflectionTestUtils.setField(f.agents, "executionProcessors", null);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.agents.update(withPlan(saved, second), "admin"),
                    "an absent registry cannot silently accept a plan");
            assertDoesNotThrow(
                    () -> f.agents.update(withPlan(saved, null), "admin"),
                    "legacy configurations require no extension registry");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bothPublicationProtocolsFreezePlansAndRevalidateLocalRegistrationOnlyAtPublication(
            String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            ReflectionTestUtils.setField(f.agents, "executionProcessors", registry());
            var publishedPlan = context("Published reference.");
            f.agents.update(withPlan(f.agents.get("generate"), publishedPlan), "admin");
            f.agents.update(withPlan(f.agents.get("reader"), publishedPlan), "admin");
            var generated =
                    new ApiAccess.Capability(
                            "processed.generate",
                            "1",
                            "generate",
                            ApiAgentTaskAccessTest.INPUT,
                            ApiAgentTaskAccessTest.OUTPUT,
                            120);
            var reader =
                    new ApiAccess.Capability(
                            "processed.read",
                            "1",
                            "reader",
                            ApiAgentTaskAccessTest.INPUT,
                            ApiAgentTaskAccessTest.OUTPUT,
                            120);
            var v1 = f.access.register(generated, "admin");
            var v2 = f.access.registerAgentTask(reader, ApiAgentTaskAccessTest.policy(), "admin");
            assertEquals(publishedPlan, v1.agent().processors());
            assertEquals(publishedPlan, v2.agent().processors());
            f.grants(
                    Set.of(
                            "generate.text@1",
                            "read.public@2",
                            "processed.generate@1",
                            "processed.read@1"));
            var caller = f.caller();
            String v1Session = f.session(f.submit(caller, "processed.generate", "1", 1)),
                    v2Session = f.session(f.submit(caller, "processed.read", "1", 2));
            var changed = context("Changed after publication.");
            f.agents.update(withPlan(f.agents.get("generate"), changed), "admin");
            f.agents.update(withPlan(f.agents.get("reader"), changed), "admin");
            assertEquals(publishedPlan, f.access.published(v1Session).agent().processors());
            assertEquals(publishedPlan, f.access.published(v2Session).agent().processors());
            assertEquals(
                    publishedPlan.fingerprint(),
                    f.access
                            .definition("processed.read", "1", true)
                            .agent()
                            .processors()
                            .fingerprint());
            ReflectionTestUtils.setField(
                    f.agents, "executionProcessors", new ExecutionProcessors(List.of(), ""));
            assertDoesNotThrow(() -> f.security.identity(v1Session));
            assertDoesNotThrow(() -> f.security.identity(v2Session));
            assertDoesNotThrow(
                    () -> f.access.requireGrant(f.access.client("alpha"), "processed.read", "1"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.access.register(
                                    new ApiAccess.Capability(
                                            "processed.generate",
                                            "2",
                                            "generate",
                                            generated.inputSchema(),
                                            generated.resultSchema(),
                                            120),
                                    "admin"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.access.registerAgentTask(
                                    new ApiAccess.Capability(
                                            "processed.read",
                                            "2",
                                            "reader",
                                            reader.inputSchema(),
                                            reader.resultSchema(),
                                            120),
                                    ApiAgentTaskAccessTest.policy(),
                                    "admin"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability WHERE capability_id IN"
                                    + " ('processed.generate','processed.read') AND version='2'",
                            Integer.class));
        }
    }
}
