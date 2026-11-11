package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.model.*;

import java.time.Duration;
import java.util.*;

/**
 * Publication, frozen execution selection, context assembly and actual provider request boundaries.
 */
class PublishedProtocolInstructionsTest {
    static final ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    static AgentConfiguration.Configuration prompt(
            AgentConfiguration.Configuration a, String prompt, int context) {
        return new AgentConfiguration.Configuration(
                a.id(),
                a.revision(),
                a.name(),
                prompt,
                a.enabled(),
                context,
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

    static ApiAccess.Capability capability(int protocol, int description) {
        ObjectNode schema = ApiAgentTaskAccessTest.OUTPUT.deepCopy();
        if (description > 0) schema.put("description", "s".repeat(description));
        return new ApiAccess.Capability(
                "bounded.prompt",
                "1",
                protocol == 1 ? "generate" : "reader",
                ApiAgentTaskAccessTest.INPUT,
                schema,
                120);
    }

    static AgentTaskPolicy policy(int protocol) {
        return protocol == 1 ? null : ApiAgentTaskAccessTest.policy();
    }

    static ApiAccess.Capability nestedCapability(int protocol) {
        var schema =
                ApiAgentTaskAccessTest.node(
                        """
                        {"type":"object","properties":{
                          "kind":{"const":"简历建议"},"score":{"type":"integer","minimum":0,"maximum":100},
                          "suggestions":{"type":"array","minItems":1,"maxItems":4,"items":{
                            "type":"object","properties":{
                              "category":{"enum":["内容","格式","技能","项目"]},
                              "issue":{"type":"string","minLength":1,"maxLength":50}},
                            "required":["category","issue"],"additionalProperties":false}}},
                         "required":["kind","score","suggestions"],"additionalProperties":false}
                        """);
        return new ApiAccess.Capability(
                "nested.result",
                "1",
                protocol == 1 ? "generate" : "reader",
                ApiAgentTaskAccessTest.INPUT,
                schema,
                120);
    }

    static ApiAccess.Definition publish(
            ApiAgentTaskAccessTest.Fixture f, ApiAccess.Capability c, int protocol) {
        return protocol == 1
                ? f.access.register(c, "admin")
                : f.access.registerAgentTask(c, policy(protocol), "admin");
    }

    static DurableStore.Run acceptedRun(
            ApiAgentTaskAccessTest.Fixture f, ApiAccess.Capability c, int protocol) {
        f.grants(Set.of(c.id() + "@" + c.version()));
        var task = f.submit(f.caller(), c.id(), c.version(), protocol);
        String id =
                f.base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                        String.class,
                        task.get("id"));
        return Objects.requireNonNull(f.base.store.claim(id, "protocol-instructions", 60000));
    }

    static ContextService context(ApiAgentTaskAccessTest.Fixture f, SimpleMeterRegistry meters) {
        var context =
                new ContextService(
                        null,
                        null,
                        f.base.store,
                        f.base.db,
                        new ExecutionTelemetry(Tracer.NOOP, meters),
                        false,
                        false,
                        16000,
                        JSON);
        ReflectionTestUtils.setField(context, "security", f.security);
        ReflectionTestUtils.setField(context, "modelMode", "compatible");
        return context;
    }

    @ParameterizedTest
    @CsvSource({"1,8000,0", "2,8000,0", "1,40,10000", "2,40,10000"})
    void legalBusinessPromptsAndLongSchemasReachTheModelWithoutRelaxingRuntimeBudgets(
            int protocol, int promptSize, int description) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2");
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var c = capability(protocol, description);
            String business = "p".repeat(promptSize);
            var changed = prompt(f.agents.get(c.agentId()), business, 16000);
            assertDoesNotThrow(() -> f.agents.validate(changed));
            f.agents.update(changed, "admin");
            assertDoesNotThrow(() -> f.access.previewPublication(c, policy(protocol), null));
            var published = publish(f, c, protocol);
            assertEquals(business, published.agent().systemPrompt());
            assertTrue(
                    published
                            .protocolInstructions()
                            .contains(JSON.writeValueAsString(c.resultSchema())));
            assertEquals(published, f.access.definition(c.id(), c.version(), true));
            var run = acceptedRun(f, c, protocol);
            f.agents.update(
                    prompt(f.agents.get(c.agentId()), "CHANGED_AFTER_PUBLICATION", 16000), "admin");
            var context = context(f, meters);
            var settings = upstream.settings();
            var models = new CompatibleModels(settings, JSON);
            var budgets = new ModelBudget(f.base.db, f.base.store, settings);
            ReflectionTestUtils.setField(budgets, "configuration", f.agents);
            try (var ignored = budgets.open(run)) {
                assertEquals(business, AgentConfiguration.current().systemPrompt());
                assertEquals(
                        published.protocolInstructions(),
                        ExecutionSelection.current().protocolInstructions());
                var messages = context.prepare(run, run.text(), "");
                assertEquals(
                        1,
                        messages.stream()
                                .filter(
                                        m ->
                                                m.role().equals("system")
                                                        && m.content().equals(business))
                                .count());
                assertEquals(
                        1,
                        messages.stream()
                                .filter(
                                        m ->
                                                m.role().equals("system")
                                                        && m.content()
                                                                .equals(
                                                                        published
                                                                                .protocolInstructions()))
                                .count());
                assertFalse(messages.toString().contains("CHANGED_AFTER_PUBLICATION"));
                assertEquals(
                        List.of("answer"),
                        models.chat(messages).collectList().block(Duration.ofSeconds(5)));
                assertEquals(1, upstream.requests.size());
                var sent = upstream.requests.getFirst().path("messages");
                assertEquals(
                        JSON.valueToTree(messages),
                        sent,
                        "the separate frozen instructions must reach the actual HTTP model"
                                + " request");
                var audit = JSON.valueToTree(context.audit(run.sessionId(), run.id()));
                assertEquals(
                        ContextBudget.requireContents(messages, 16000),
                        audit.path("context_characters").asInt());
                assertEquals(
                        TextTerms.hash(published.protocolInstructions()),
                        audit.path("provenance").path("protocol_instructions_sha256").asText());
                assertFalse(audit.toString().contains(published.protocolInstructions()));
                int estimate =
                        f.base.db.queryForObject(
                                "SELECT estimated_input_tokens FROM agent_model_usage WHERE"
                                        + " run_id=?",
                                Integer.class,
                                run.id());
                assertTrue(estimate >= JSON.writeValueAsBytes(sent).length);
                var lower = settingsCopy(upstream, estimate - 1);
                assertThrows(
                        ModelBudget.Exceeded.class,
                        () -> new CompatibleModels(lower, JSON).chat(messages));
                assertEquals(
                        1,
                        upstream.requests.size(),
                        "token rejection must happen before a second provider request");
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () -> context.prepare(run, "q".repeat(16000 - promptSize), ""),
                        "protocol context cannot bypass the original shared character budget");
            }
            assertNull(AgentConfiguration.current());
            assertNull(ExecutionSelection.current());
        } finally {
            meters.close();
        }
    }

    static ModelSettings settingsCopy(
            ContextBudgetIntegrationTest.Upstream upstream, int maxInput) {
        var settings = upstream.settings();
        settings.setMaxInputTokens(maxInput);
        return settings;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void nestedEnumAndConstArePreservedInTheActualProviderRequestAndRemainStrictAtCompletion(
            int protocol) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2");
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var c = nestedCapability(protocol);
            var published = publish(f, c, protocol);
            var run = acceptedRun(f, c, protocol);
            var budgets = new ModelBudget(f.base.db, f.base.store, upstream.settings());
            ReflectionTestUtils.setField(budgets, "configuration", f.agents);
            try (var ignored = budgets.open(run)) {
                var messages = context(f, meters).prepare(run, run.text(), "");
                assertEquals(
                        List.of("answer"),
                        new CompatibleModels(upstream.settings(), JSON)
                                .chat(messages)
                                .collectList()
                                .block(Duration.ofSeconds(5)));
            }
            assertEquals(1, upstream.requests.size());
            var request = upstream.requests.getFirst();
            assertFalse(
                    request.has("response_format"),
                    "this prompt-only change must not enable unsupported provider features");
            String sent = "";
            int copies = 0;
            for (var message : request.path("messages"))
                if (message.path("content").asText().equals(published.protocolInstructions())) {
                    sent = message.path("content").asText();
                    copies++;
                }
            assertEquals(1, copies);
            assertTrue(sent.contains("Enum/const values must match exactly"));
            assertTrue(sent.contains("never substitute synonyms or other business dimensions"));
            assertTrue(
                    sent.contains(
                            "required, additionalProperties, and numeric, string and array"
                                    + " bounds"));
            var sentSchema = JSON.readTree(sent.substring(sent.indexOf("schema: ") + 8));
            assertEquals(
                    c.resultSchema(),
                    sentSchema,
                    "all nested constraints must reach the HTTP provider without rewriting or"
                            + " flattening");
            assertEquals(
                    List.of("内容", "格式", "技能", "项目"),
                    JSON.convertValue(
                            sentSchema.at("/properties/suggestions/items/properties/category/enum"),
                            List.class));
            assertEquals("简历建议", sentSchema.at("/properties/kind/const").asText());

            var valid = JSON.createObjectNode().put("kind", "简历建议").put("score", 100);
            var suggestions = valid.putArray("suggestions");
            for (String category : List.of("内容", "格式", "技能", "项目"))
                suggestions.addObject().put("category", category).put("issue", "已观察到的问题");
            f.base.store.complete(run, valid.toString());
            String taskId =
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_api_task WHERE run_id=?",
                            String.class,
                            run.id());
            var caller = f.caller();
            assertEquals("COMPLETED", f.tasks.view(caller, taskId, protocol).get("status"));
            assertEquals(valid, f.tasks.result(caller, taskId, protocol).get("data"));

            var invalid = new LinkedHashMap<String, ObjectNode>();
            for (String category : List.of("结构", "表达")) {
                ObjectNode candidate = valid.deepCopy();
                ((ObjectNode) candidate.path("suggestions").get(0)).put("category", category);
                invalid.put(category, candidate);
            }
            invalid.put("const synonym", valid.deepCopy().put("kind", "简历改进建议"));
            ObjectNode missing = valid.deepCopy();
            ((ObjectNode) missing.path("suggestions").get(0)).remove("issue");
            invalid.put("required", missing);
            ObjectNode extra = valid.deepCopy();
            ((ObjectNode) extra.path("suggestions").get(0)).put("extra", "not allowed");
            invalid.put("additionalProperties", extra);
            invalid.put("numeric bound", valid.deepCopy().put("score", 101));
            ObjectNode empty = valid.deepCopy();
            ((ObjectNode) empty.path("suggestions").get(0)).put("issue", "");
            invalid.put("string bound", empty);
            ObjectNode noItems = valid.deepCopy();
            noItems.putArray("suggestions");
            invalid.put("array bound", noItems);
            for (var candidate : invalid.entrySet()) {
                var task = f.submit(caller, c.id(), c.version(), protocol);
                String id = (String) task.get("id");
                String runId =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                id);
                f.base.store.complete(
                        Objects.requireNonNull(
                                f.base.store.claim(runId, "schema-validation", 60000)),
                        candidate.getValue().toString());
                var failed = f.tasks.view(caller, id, protocol);
                assertEquals("FAILED", failed.get("status"), candidate.getKey());
                assertEquals("RESULT_SCHEMA_INVALID", failed.get("error"), candidate.getKey());
                assertNull(
                        f.base.db.queryForObject(
                                "SELECT result_json FROM agent_api_task WHERE task_id=?",
                                String.class,
                                id));
                assertThrows(
                        ApiProblem.class,
                        () -> f.tasks.result(caller, id, protocol),
                        candidate.getKey());
            }
            assertEquals(
                    1,
                    upstream.requests.size(),
                    "validation must not trigger automatic model retries");
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"1,12000,4500", "2,12000,4500", "1,64000,7200", "2,64000,7200"})
    void preflightAndPublicationRejectFixedContextOverflowWithSpecificCodeAndNoWrites(
            int protocol, int agentContext, int description) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var c = capability(protocol, description);
            var changed = prompt(f.agents.get(c.agentId()), "p".repeat(8000), agentContext);
            assertDoesNotThrow(() -> f.agents.validate(changed));
            f.agents.update(changed, "admin");
            int before =
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability", Integer.class);
            var preview =
                    assertThrows(
                            ApiProblem.class,
                            () -> f.access.previewPublication(c, policy(protocol), null));
            assertEquals(422, preview.status);
            assertEquals("PUBLICATION_CONTEXT_EXCEEDED", preview.code);
            var failure = assertThrows(ApiProblem.class, () -> publish(f, c, protocol));
            assertEquals(422, failure.status);
            assertEquals(preview.code, failure.code);
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability", Integer.class));
        }
    }

    @ParameterizedTest
    @CsvSource({"1,true", "1,false", "2,true", "2,false"})
    void historicalJsonRetainsBytesHashesAndUsesItsFrozenInstructionsExactlyOnce(
            int protocol, boolean embedded) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var current =
                    protocol == 1 ? f.access.definition("generate.text", "1", true) : f.definition;
            String oldInstructions =
                    (protocol == 1
                                    ? "Return exactly one JSON object, without Markdown, matching"
                                            + " this result schema: "
                                    : "Use only the authorized read-only tools when needed. In the"
                                            + " final response after tool calls, return exactly one"
                                            + " JSON object, without Markdown, matching this result"
                                            + " schema: ")
                            + JSON.writeValueAsString(current.capability().resultSchema());
            String oldPrompt =
                    current.agent().systemPrompt() + (embedded ? "\n" + oldInstructions : "");
            var old =
                    new ApiAccess.Definition(
                            current.capability(),
                            prompt(current.agent(), oldPrompt, 16000),
                            current.schemaHash(),
                            current.modelBinding(),
                            current.executionProfile(),
                            current.agentTaskPolicy(),
                            embedded ? null : oldInstructions);
            String legacy = JSON.writeValueAsString(old);
            assertEquals(!embedded, legacy.contains("protocolInstructions"));
            assertFalse(legacy.contains("Enum/const"));
            var restored = JSON.readValue(legacy, ApiAccess.Definition.class);
            assertEquals(embedded ? null : oldInstructions, restored.protocolInstructions());
            assertEquals(legacy, JSON.writeValueAsString(restored));
            assertEquals(ApiAccess.hash(legacy), ApiAccess.hash(JSON.writeValueAsString(restored)));
            f.base.db.update(
                    "UPDATE agent_api_capability SET definition_json=? WHERE capability_id=? AND"
                            + " version=?",
                    legacy,
                    current.capability().id(),
                    current.capability().version());
            var run = acceptedRun(f, current.capability(), protocol);
            var context = context(f, meters);
            try (var scope = f.agents.openForSession(run.sessionId())) {
                assertEquals(
                        embedded ? null : oldInstructions,
                        ExecutionSelection.current().protocolInstructions());
                var messages = context.prepare(run, run.text(), "");
                assertEquals(
                        1, messages.stream().filter(m -> m.content().equals(oldPrompt)).count());
                assertEquals(
                        1,
                        messages.stream()
                                .filter(
                                        m ->
                                                m.content()
                                                                .contains(
                                                                        "Return exactly one JSON"
                                                                                + " object")
                                                        || m.content()
                                                                .contains(
                                                                        "return exactly one JSON"
                                                                                + " object"))
                                .count());
                assertFalse(
                        messages.toString().contains("Enum/const"),
                        "new guidance must never rewrite a frozen historical definition");
                var provenance =
                        JSON.valueToTree(context.audit(run.sessionId(), run.id()))
                                .path("provenance");
                if (embedded) assertFalse(provenance.has("protocol_instructions_sha256"));
                else
                    assertEquals(
                            TextTerms.hash(oldInstructions),
                            provenance.path("protocol_instructions_sha256").asText());
            }
            assertEquals(
                    legacy,
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_api_capability WHERE capability_id=?"
                                    + " AND version=?",
                            String.class,
                            current.capability().id(),
                            current.capability().version()));
            assertEquals(
                    legacy,
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_api_task WHERE run_id=?",
                            String.class,
                            run.id()));
        } finally {
            meters.close();
        }
    }

    @Test
    void allThreeExecutionModesCopyFrozenInstructionsAndIncludeThemInTheDefinitionHash()
            throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            for (var publication : List.of(f.single("one"), f.workflow("flow"), f.multi("team"))) {
                var definition = f.definitions.register(publication);
                var loaded =
                        f.definitions.definition(publication.id(), publication.version(), true);
                assertEquals(definition.definitionHash(), loaded.definitionHash());
                for (var leaf : loaded.leaves()) {
                    var source = f.access.definition(leaf.ref().id(), leaf.ref().version(), true);
                    assertNotNull(source.protocolInstructions());
                    assertEquals(
                            source.protocolInstructions(),
                            leaf.definition().protocolInstructions());
                    assertEquals(
                            source.protocolInstructions(),
                            loaded.leaf(leaf.ref()).protocolInstructions());
                }
                assertEquals(
                        loaded,
                        JSON.readValue(
                                JSON.writeValueAsString(loaded),
                                ExecutionDefinitions.Definition.class));
                ObjectNode forged = JSON.valueToTree(loaded);
                ((ObjectNode) forged.path("leaves").get(0).path("definition"))
                        .put("protocolInstructions", "forged instructions");
                assertThrows(
                        com.fasterxml.jackson.core.JsonProcessingException.class,
                        () -> JSON.treeToValue(forged, ExecutionDefinitions.Definition.class));
            }
        }
    }

    @Test
    void publicConfigurationCannotInjectInternalInstructionsAndSnapshotTextRemainsBounded()
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var c = capability(1, 0);
            ObjectNode request = JSON.valueToTree(c);
            request.put("protocolInstructions", "FORGED_INTERNAL_INSTRUCTIONS");
            var tolerant = JSON.copy().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
            var publicRequest = tolerant.treeToValue(request, ApiAccess.Capability.class);
            var published = f.access.register(publicRequest, "admin");
            assertFalse(published.protocolInstructions().contains("FORGED_INTERNAL_INSTRUCTIONS"));
            ObjectNode agentRequest = JSON.valueToTree(f.agents.get("generate"));
            agentRequest.put("protocolInstructions", "FORGED_INTERNAL_INSTRUCTIONS");
            assertEquals(
                    f.agents.get("generate"),
                    tolerant.treeToValue(agentRequest, AgentConfiguration.Configuration.class));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new ApiAccess.Definition(
                                    c,
                                    published.agent(),
                                    published.schemaHash(),
                                    null,
                                    null,
                                    null,
                                    "x"
                                            .repeat(
                                                    ExecutionSelection
                                                                    .MAX_PROTOCOL_INSTRUCTIONS_CHARACTERS
                                                            + 1)));
            assertThrows(
                    IllegalArgumentException.class, () -> new ExecutionSelection(null, null, " "));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> prompt(published.agent(), "p".repeat(8001), 16000),
                    "editable business prompts retain their existing limit");
        }
    }
}
