package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

class ProcessorPublicationPreflightTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static Map<String, Integer> facts(ApiAgentTaskAccessTest.Fixture f) {
        var values = new LinkedHashMap<String, Integer>();
        for (String table :
                List.of(
                        "agent_api_capability",
                        "agent_api_client",
                        "agent_execution_grant",
                        "agent_api_task",
                        "agent_run",
                        "agent_session",
                        "agent_admin_audit"))
            values.put(
                    table,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        return values;
    }

    static ApiAccess.Definition publish(
            ApiAgentTaskAccessTest.Fixture f,
            ApiAccess.Capability value,
            int protocol,
            Long revision) {
        return protocol == 1
                ? f.access.register(value, "admin", revision)
                : f.access.registerAgentTask(
                        value, ApiAgentTaskAccessTest.policy(), "admin", revision);
    }

    static ApiAccess.Capability capability(int protocol, String version, JsonNode result) {
        return new ApiAccess.Capability(
                "preflight." + protocol,
                version,
                protocol == 1 ? "generate" : "reader",
                ApiAgentTaskAccessTest.INPUT,
                result,
                120);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bothProtocolsPreviewWithoutWritesAndRequireThePreviewedAgentRevisionAtPublication(
            String backend) throws Exception {
        for (int protocol : List.of(1, 2))
            try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
                var invoked = new AtomicInteger();
                var checked = new AtomicInteger();
                LifecycleProcessor.ContextContributor processor =
                        new LifecycleProcessor.ContextContributor() {
                            public Descriptor descriptor() {
                                return new Descriptor(
                                        "fixture.publication", "1", ProcessorPlan.Kind.CONTEXT);
                            }

                            public void validate(JsonNode config) {
                                if (!config.path("text").isTextual())
                                    throw new IllegalArgumentException("text required");
                            }

                            public void validatePublication(
                                    JsonNode config, ProcessorPublication publication) {
                                checked.incrementAndGet();
                            }

                            public List<String> contribute(
                                    ExecutionContext context, JsonNode config) {
                                invoked.incrementAndGet();
                                throw new AssertionError("publication must not execute processors");
                            }
                        };
                ReflectionTestUtils.setField(
                        f.agents,
                        "executionProcessors",
                        new ExecutionProcessors(List.of(processor), "fixture.publication@1"));
                var plan =
                        ProcessorPublicationTest.plan(
                                ProcessorPlan.Kind.CONTEXT,
                                "fixture.publication",
                                "1",
                                Map.of("text", "PRIVATE_PUBLICATION_CONFIG"));
                String agent = protocol == 1 ? "generate" : "reader";
                var source =
                        f.agents.update(
                                ProcessorPublicationTest.withPlan(f.agents.get(agent), plan),
                                "admin");
                var value = capability(protocol, "1", ApiAgentTaskAccessTest.OUTPUT);
                AgentTaskPolicy tools = protocol == 1 ? null : ApiAgentTaskAccessTest.policy();
                var before = facts(f);
                var preview = f.access.previewPublication(value, tools, source.revision());
                assertEquals(agent, preview.agentId());
                assertEquals(source.revision(), preview.agentRevision());
                assertEquals(protocol, preview.protocolVersion());
                assertEquals(plan.fingerprint(), preview.processorPlanSha256());
                assertEquals(1, preview.processorCount());
                assertEquals(before, facts(f));
                assertEquals(0, invoked.get());
                assertTrue(checked.get() > 0);
                assertFalse(
                        JSON.valueToTree(preview)
                                .toString()
                                .contains("PRIVATE_PUBLICATION_CONFIG"));
                var changed =
                        f.agents.update(
                                ProcessorManagementTest.change(
                                        source, "name", "Changed after preview"),
                                "admin");
                var afterEdit = facts(f);
                for (var operation :
                        List.<Runnable>of(
                                () ->
                                        f.access.previewPublication(
                                                value, tools, preview.agentRevision()),
                                () -> publish(f, value, protocol, preview.agentRevision()))) {
                    var failure = assertThrows(ApiProblem.class, operation::run);
                    assertEquals(409, failure.status);
                    assertEquals("AGENT_REVISION_CONFLICT", failure.code);
                    assertEquals(afterEdit, facts(f));
                }
                var published = publish(f, value, protocol, changed.revision());
                assertEquals(changed.revision(), published.agent().revision());
                assertEquals(plan, published.agent().processors());
                String stored =
                        f.base.db.queryForObject(
                                "SELECT definition_json FROM agent_api_capability WHERE"
                                        + " capability_id=? AND version='1'",
                                String.class,
                                value.id());
                assertFalse(stored.contains("expectedAgentRevision"));
                assertEquals(published, JSON.readValue(stored, ApiAccess.Definition.class));
                assertEquals(
                        "CAPABILITY_VERSION_EXISTS",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.access.previewPublication(
                                                        value, tools, changed.revision()))
                                .code);
                assertEquals(0, invoked.get());
                assertEquals(
                        0,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void missingLocalProcessorNeverSilentlyDropsThePlanAfterSuccessfulPreview(String backend)
            throws Exception {
        for (int protocol : List.of(1, 2))
            try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
                ReflectionTestUtils.setField(
                        f.agents, "executionProcessors", ProcessorPublicationTest.registry());
                var source =
                        f.agents.update(
                                ProcessorPublicationTest.withPlan(
                                        f.agents.get(protocol == 1 ? "generate" : "reader"),
                                        ProcessorPublicationTest.context("reference")),
                                "admin");
                var value = capability(protocol, "missing", ApiAgentTaskAccessTest.OUTPUT);
                AgentTaskPolicy tools = protocol == 1 ? null : ApiAgentTaskAccessTest.policy();
                f.access.previewPublication(value, tools, source.revision());
                ReflectionTestUtils.setField(
                        f.agents, "executionProcessors", new ExecutionProcessors(List.of(), ""));
                var before = facts(f);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> f.access.previewPublication(value, tools, source.revision()));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> publish(f, value, protocol, source.revision()));
                assertEquals(before, facts(f));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void definitiveResultConflictsRejectBothPreviewAndPublishWithoutDurableChanges(String backend)
            throws Exception {
        for (int protocol : List.of(1, 2))
            try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
                ReflectionTestUtils.setField(
                        f.agents, "executionProcessors", ProcessorPublicationTest.registry());
                var required =
                        ProcessorPublicationTest.plan(
                                ProcessorPlan.Kind.RESULT,
                                "result.required-fields",
                                "1",
                                Map.of("fields", List.of("approved")));
                var source =
                        f.agents.update(
                                ProcessorPublicationTest.withPlan(
                                        f.agents.get(protocol == 1 ? "generate" : "reader"),
                                        required),
                                "admin");
                var before = facts(f);
                AgentTaskPolicy tools = protocol == 1 ? null : ApiAgentTaskAccessTest.policy();
                for (var schema :
                        List.of(
                                JSON.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"additionalProperties\":false}"),
                                JSON.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"approved\":false}}"),
                                JSON.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"approved\":{\"type\":\"null\"}}}"),
                                JSON.readTree(
                                        "{\"type\":\"object\",\"allOf\":[{\"properties\":{\"approved\":{\"enum\":[null]}}}]}"))) {
                    var value = capability(protocol, "conflict", schema);
                    for (var operation :
                            List.<Runnable>of(
                                    () ->
                                            f.access.previewPublication(
                                                    value, tools, source.revision()),
                                    () -> publish(f, value, protocol, source.revision()))) {
                        var failure = assertThrows(ApiProblem.class, operation::run);
                        assertEquals(422, failure.status);
                        assertEquals("PROCESSOR_PUBLICATION_INCOMPATIBLE", failure.code);
                        assertEquals(before, facts(f));
                    }
                }
                for (var schema :
                        List.of(
                                JSON.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"approved\":{\"type\":\"boolean\"}},\"additionalProperties\":false}"),
                                JSON.readTree(
                                        "{\"type\":\"object\",\"patternProperties\":{\"^approv\":{\"type\":\"boolean\"}},\"additionalProperties\":false}"),
                                JSON.readTree(
                                        "{\"type\":\"object\",\"additionalProperties\":true}")))
                    assertDoesNotThrow(
                            () ->
                                    f.access.previewPublication(
                                            capability(protocol, "possible", schema),
                                            tools,
                                            source.revision()));
                assertEquals(before, facts(f));
                var tiny =
                        ProcessorPublicationTest.plan(
                                ProcessorPlan.Kind.MODEL,
                                "model.output-limit",
                                "1",
                                Map.of("max_characters", 1));
                var limited =
                        f.agents.update(ProcessorPublicationTest.withPlan(source, tiny), "admin");
                var value = capability(protocol, "tiny", ApiAgentTaskAccessTest.OUTPUT);
                var afterEdit = facts(f);
                var failure =
                        assertThrows(
                                ApiProblem.class,
                                () ->
                                        f.access.previewPublication(
                                                value, tools, limited.revision()));
                assertEquals(422, failure.status);
                assertEquals(
                        "PROCESSOR_PUBLICATION_INCOMPATIBLE",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> publish(f, value, protocol, limited.revision()))
                                .code);
                assertEquals(afterEdit, facts(f));
            }
    }
}
