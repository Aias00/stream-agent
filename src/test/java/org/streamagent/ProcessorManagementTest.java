package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.tools.ToolSettings;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

class ProcessorManagementTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static AgentConfiguration.Configuration enabled(
            AgentConfiguration.Configuration a, boolean enabled) {
        return new AgentConfiguration.Configuration(
                a.id(),
                a.revision(),
                a.name(),
                a.systemPrompt(),
                enabled,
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
                a.processors());
    }

    static AgentConfiguration.Configuration change(
            AgentConfiguration.Configuration a, String field, Object value) {
        var json = JSON.valueToTree(a);
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).set(field, JSON.valueToTree(value));
        return JSON.convertValue(json, AgentConfiguration.Configuration.class);
    }

    static int count(ApiAgentTaskAccessTest.Fixture f, String table) {
        return f.base.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    void directoryListsOnlyEnabledMetadataAndLegacyExtensionsMayOmitSchemas() {
        var executed = new AtomicInteger();
        var validated = new AtomicInteger();
        LifecycleProcessor.ContextContributor external =
                new LifecycleProcessor.ContextContributor() {
                    public Descriptor descriptor() {
                        return new Descriptor("fixture.reference", "1", ProcessorPlan.Kind.CONTEXT);
                    }

                    public void validate(JsonNode config) {
                        validated.incrementAndGet();
                    }

                    public List<String> contribute(ExecutionContext context, JsonNode config) {
                        executed.incrementAndGet();
                        return List.of("private execution data");
                    }
                };
        var registry =
                new ExecutionProcessors(List.of(external), "context.static@1,fixture.reference@1");
        var items = registry.catalog();
        assertEquals(
                List.of("context.static", "fixture.reference"),
                items.stream().map(ExecutionProcessors.CatalogEntry::id).toList());
        assertEquals(ProcessorPlan.Kind.CONTEXT, items.getFirst().kind());
        assertFalse(items.getFirst().description().isBlank());
        var schema = items.getFirst().configSchema();
        assertEquals("object", schema.path("type").asText());
        assertFalse(schema.path("additionalProperties").asBoolean(true));
        assertEquals(4000, schema.path("properties").path("text").path("maxLength").asInt());
        ((com.fasterxml.jackson.databind.node.ObjectNode) schema).put("type", "number");
        assertEquals("object", registry.catalog().getFirst().configSchema().path("type").asText());
        assertNull(items.get(1).configSchema());
        assertEquals("", items.get(1).description());
        assertEquals(0, validated.get());
        assertEquals(0, executed.get());
        assertFalse(JSON.valueToTree(items).toString().contains("private execution data"));
        assertTrue(new ExecutionProcessors(List.of(), "").catalog().isEmpty());
    }

    @Test
    void builtinSchemasDescribeTheActualBoundedConfigFields() {
        var entries =
                new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED).catalog();
        var byId = new HashMap<String, ExecutionProcessors.CatalogEntry>();
        entries.forEach(entry -> byId.put(entry.id(), entry));
        var model = byId.get("model.output-limit").configSchema();
        assertEquals(
                "integer", model.path("properties").path("max_characters").path("type").asText());
        assertEquals(1, model.path("properties").path("max_characters").path("minimum").asInt());
        assertEquals(
                16000, model.path("properties").path("max_characters").path("maximum").asInt());
        for (String id : List.of("tool.deny", "result.required-fields")) {
            String field = id.equals("tool.deny") ? "tools" : "fields";
            var schema = byId.get(id).configSchema();
            var value = schema.path("properties").path(field);
            assertEquals(field, schema.path("required").get(0).asText());
            assertTrue(value.path("uniqueItems").asBoolean());
            assertEquals(id.equals("tool.deny") ? 64 : 32, value.path("maxItems").asInt());
            assertEquals("string", value.path("items").path("type").asText());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void preflightHasNoPersistedOrExecutionSideEffectsAndIsNotASavePermit(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            var executions = new AtomicInteger();
            LifecycleProcessor.ContextContributor external =
                    new LifecycleProcessor.ContextContributor() {
                        public Descriptor descriptor() {
                            return new Descriptor(
                                    "fixture.preview", "1", ProcessorPlan.Kind.CONTEXT);
                        }

                        public void validate(JsonNode config) {
                            if (!config.path("text").isTextual())
                                throw new IllegalArgumentException("text required");
                        }

                        public List<String> contribute(ExecutionContext context, JsonNode config) {
                            executions.incrementAndGet();
                            throw new AssertionError("validation must not execute a processor");
                        }
                    };
            var registry = new ExecutionProcessors(List.of(external), "fixture.preview@1");
            ReflectionTestUtils.setField(f.agents, "executionProcessors", registry);
            var plan =
                    ProcessorPublicationTest.plan(
                            ProcessorPlan.Kind.CONTEXT,
                            "fixture.preview",
                            "1",
                            Map.of("text", "private preview"));
            var draft =
                    ProcessorPublicationTest.withPlan(
                            ApiAgentTaskAccessTest.agent("preview", List.of(), 0), plan);
            int agents = count(f, "agent_runtime_config"), audit = count(f, "agent_admin_audit");
            var result = f.agents.validate(draft);
            assertEquals("preview", result.agentId());
            assertEquals(0, result.revision());
            assertEquals(plan.fingerprint(), result.processorPlanSha256());
            assertEquals(1, result.processorCount());
            assertEquals(agents, count(f, "agent_runtime_config"));
            assertEquals(audit, count(f, "agent_admin_audit"));
            assertEquals(0, count(f, "agent_run"));
            assertEquals(0, count(f, "agent_session"));
            assertEquals(0, executions.get());
            ReflectionTestUtils.setField(
                    f.agents, "executionProcessors", new ExecutionProcessors(List.of(), ""));
            assertThrows(IllegalArgumentException.class, () -> f.agents.create(draft, "admin"));
            assertEquals(agents, count(f, "agent_runtime_config"));
            ReflectionTestUtils.setField(f.agents, "executionProcessors", registry);
            var saved = f.agents.create(draft, "admin");
            assertEquals(1, f.agents.validate(saved).revision());
            f.agents.update(change(saved, "name", "Concurrent edit"), "admin");
            assertThrows(
                    AgentConfiguration.Conflict.class,
                    () -> f.agents.update(saved, "stale-preview"));
            assertEquals(0, executions.get());
            var plain =
                    f.agents.validate(
                            ProcessorPublicationTest.withPlan(
                                    ApiAgentTaskAccessTest.agent("plain", List.of(), 0), null));
            assertNull(plain.processorPlanSha256());
            assertEquals(0, plain.processorCount());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void exactDisableRemainsPossibleAfterLocalProcessorAndToolRemoval(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            ReflectionTestUtils.setField(
                    f.agents, "executionProcessors", ProcessorPublicationTest.registry());
            var plan = ProcessorPublicationTest.context("Original policy.");
            var current =
                    f.agents.create(
                            ProcessorPublicationTest.withPlan(
                                    ApiAgentTaskAccessTest.agent(
                                            "revocable", List.of("lookup_public"), 0),
                                    plan),
                            "admin");
            ReflectionTestUtils.setField(
                    f.agents, "executionProcessors", new ExecutionProcessors(List.of(), ""));
            ReflectionTestUtils.setField(
                    f.agents,
                    "tools",
                    new ToolSettings(
                            true, false, List.of("lookup_other"), 2, 3, 20000, 8000, 24000, ""));
            var disable = enabled(current, false);
            for (var edited :
                    List.of(
                            change(disable, "name", "Altered name"),
                            change(disable, "systemPrompt", "Altered policy"),
                            change(disable, "maxRunTokens", 64001),
                            change(disable, "allowedTools", List.of("lookup_other")),
                            ProcessorPublicationTest.withPlan(disable, null))) {
                assertThrows(IllegalArgumentException.class, () -> f.agents.validate(edited));
                assertThrows(
                        IllegalArgumentException.class, () -> f.agents.update(edited, "admin"));
                assertEquals(current, f.agents.get(current.id()));
            }
            var validation = f.agents.validate(change(disable, "updatedAt", 0));
            assertEquals(1, validation.processorCount());
            assertEquals(plan.fingerprint(), validation.processorPlanSha256());
            var saved = f.agents.update(disable, "admin");
            assertFalse(saved.enabled());
            assertEquals(current.revision() + 1, saved.revision());
            assertEquals(plan, saved.processors());
            assertThrows(
                    AgentConfiguration.Conflict.class,
                    () -> f.agents.update(disable, "stale-admin"));
            assertThrows(
                    IllegalArgumentException.class, () -> f.agents.validate(enabled(saved, true)));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.agents.update(enabled(saved, true), "admin"));
            assertEquals(saved, f.agents.get(saved.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disablePreviewMustBeRecheckedAgainstTheLockedCurrentRevision(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            ReflectionTestUtils.setField(
                    f.agents, "executionProcessors", ProcessorPublicationTest.registry());
            var current =
                    f.agents.create(
                            ProcessorPublicationTest.withPlan(
                                    ApiAgentTaskAccessTest.agent("revision", List.of(), 0),
                                    ProcessorPublicationTest.context("original")),
                            "admin");
            var disable = enabled(current, false);
            f.agents.validate(disable);
            var changed =
                    f.agents.update(
                            change(current, "systemPrompt", "Changed after preview"), "admin");
            ReflectionTestUtils.setField(f.agents, "executionProcessors", null);
            assertThrows(AgentConfiguration.Conflict.class, () -> f.agents.validate(disable));
            assertThrows(
                    AgentConfiguration.Conflict.class, () -> f.agents.update(disable, "admin"));
            assertEquals(changed, f.agents.get(changed.id()));
            assertFalse(f.agents.update(enabled(changed, false), "admin").enabled());
        }
    }
}
