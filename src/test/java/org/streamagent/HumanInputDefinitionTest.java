package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;
import org.streamagent.domain.access.ExecutionDefinitions.*;

import java.util.*;

class HumanInputDefinitionTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static JsonNode object() {
        return JSON.createObjectNode();
    }

    static JsonNode objectSchema() {
        return JSON.createObjectNode().put("type", "object");
    }

    static JsonNode answerSchema() {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("approved", Map.of("type", "boolean")),
                        "required",
                        List.of("approved"),
                        "additionalProperties",
                        false));
    }

    static WorkflowPlan.Node task(
            String id,
            JsonNode input,
            List<String> dependencies,
            List<WorkflowPlan.Binding> bindings) {
        return new WorkflowPlan.Node(id, "generate.text", "1", input, dependencies, bindings);
    }

    static WorkflowPlan.Node human(
            String id,
            int seconds,
            JsonNode input,
            List<String> dependencies,
            List<WorkflowPlan.Binding> bindings) {
        return new WorkflowPlan.Node(
                id,
                null,
                null,
                input,
                dependencies,
                bindings,
                null,
                null,
                null,
                new WorkflowPlan.HumanInput("Confirm candidate", answerSchema(), seconds));
    }

    static Publication workflow(
            String id,
            List<WorkflowPlan.Node> nodes,
            List<InputBinding> inputs,
            JsonNode result,
            long tokens,
            Integer wait) {
        var plan = new WorkflowPlan(nodes, nodes.getLast().id(), 1, tokens, 120, null);
        return new Publication(
                id,
                "1",
                Mode.WORKFLOW,
                objectSchema(),
                result,
                new Limits(tokens, 120, 1, nodes.size(), wait),
                null,
                new Workflow(plan, inputs),
                null);
    }

    static List<WorkflowPlan.Node> reviewNodes(int seconds) {
        return List.of(
                task(
                        "generate",
                        JSON.createObjectNode().put("text", "draft"),
                        List.of(),
                        List.of()),
                human(
                        "review",
                        seconds,
                        JSON.createObjectNode().put("notice", "Review this value"),
                        List.of(),
                        List.of(new WorkflowPlan.Binding("candidate", "generate", "/answer"))));
    }

    static WorkflowPlan.Node path(Definition d, String path) {
        return d.compiled().flatPlan().nodes().stream()
                .filter(n -> path.equals(d.compiled().sourcePath(n.id())))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void explicitHumanContractIsBoundedImmutableAndExclusive() throws Exception {
        var schema = (ObjectNode) answerSchema();
        var human = new WorkflowPlan.HumanInput("Review", schema, 60);
        schema.put("title", "changed");
        assertFalse(human.responseSchema().has("title"));
        ((ObjectNode) human.responseSchema()).put("title", "changed-again");
        assertFalse(human.responseSchema().has("title"));
        for (String title : List.of("", " ", "x".repeat(257)))
            assertThrows(
                    ApiProblem.class, () -> new WorkflowPlan.HumanInput(title, answerSchema(), 60));
        for (int timeout : List.of(0, -1, 86401))
            assertThrows(
                    ApiProblem.class,
                    () -> new WorkflowPlan.HumanInput("Review", answerSchema(), timeout));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.HumanInput(
                                "Review", JSON.createObjectNode().put("type", "array"), 60));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.HumanInput(
                                "Review",
                                JSON.createObjectNode()
                                        .put("type", "object")
                                        .put("$ref", "https://example.invalid/schema"),
                                60));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Node(
                                "review",
                                "generate.text",
                                "1",
                                object(),
                                List.of(),
                                List.of(),
                                null,
                                null,
                                null,
                                human));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Node(
                                "review",
                                null,
                                null,
                                object(),
                                List.of(),
                                List.of(),
                                new CapabilityRef("child", "1"),
                                null,
                                null,
                                human));
        var condition =
                new WorkflowPlan.Condition(
                        "/approved",
                        WorkflowPlan.Operator.EQ,
                        JSON.getNodeFactory().booleanNode(true));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Node(
                                "review",
                                null,
                                null,
                                object(),
                                List.of(),
                                List.of(),
                                null,
                                condition,
                                JSON.createObjectNode().put("approved", false),
                                human));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Node(
                                "review",
                                null,
                                null,
                                JSON.createObjectNode().put("text", "x".repeat(4000)),
                                List.of(),
                                List.of(),
                                null,
                                null,
                                null,
                                human));
        for (Integer wait : List.of(0, -1, 604801))
            assertThrows(ApiProblem.class, () -> new Limits(64000, 120, 1, 2, wait));
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var single = f.single("single");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Publication(
                                    single.id(),
                                    single.version(),
                                    single.mode(),
                                    single.inputSchema(),
                                    single.resultSchema(),
                                    new Limits(64000, 120, 1, 1, 60),
                                    single.single(),
                                    null,
                                    null));
        }
    }

    record LegacyLimits(long maxTokens, int deadlineSeconds, int maxParallel, int maxSteps) {}

    @Test
    void optionalFieldsDoNotChangeLegacyBytesHashesOrParserBoundaries() throws Exception {
        var limits = new Limits(64000, 120, 1, 1);
        assertEquals(
                JSON.valueToTree(new LegacyLimits(64000, 120, 1, 1)), JSON.valueToTree(limits));
        var raw = (ObjectNode) JSON.valueToTree(limits);
        raw.putNull("maxWaitSeconds");
        assertEquals(limits, JSON.treeToValue(raw, Limits.class));
        var node =
                task("result", JSON.createObjectNode().put("text", "hello"), List.of(), List.of());
        assertFalse(JSON.valueToTree(node).has("humanInput"));
        var rawNode = (ObjectNode) JSON.valueToTree(node);
        rawNode.putNull("humanInput");
        assertEquals(node, JSON.treeToValue(rawNode, WorkflowPlan.Node.class));
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var old = f.definitions.prepare(f.workflow("legacy"));
            assertNull(old.compiled());
            var hash = JSON.createObjectNode();
            hash.set("publication", JSON.valueToTree(old.publication()));
            hash.set("leaves", JSON.valueToTree(old.leaves()));
            assertEquals(
                    ApiAccess.hash(CompiledWorkflowTest.canonical(hash).toString()),
                    old.definitionHash());
            assertEquals(old, JSON.readValue(JSON.writeValueAsString(old), Definition.class));
            var v2 =
                    JSON.valueToTree(
                            Map.of(
                                    "nodes",
                                    List.of(ApiWorkflowsTest.node("one")),
                                    "result_node",
                                    "one",
                                    "max_tokens",
                                    64000));
            for (String field : List.of("humanInput", "human_input")) {
                var changed = v2.deepCopy();
                ((ObjectNode) changed.path("nodes").get(0))
                        .set(
                                field,
                                JSON.valueToTree(
                                        new WorkflowPlan.HumanInput("Review", answerSchema(), 60)));
                assertThrows(ApiProblem.class, () -> WorkflowPlan.parse(changed));
            }
        }
    }

    @Test
    void humanResultFreezesSchemaAndComposesRootAndUpstreamInputsWithoutCapability()
            throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var publication =
                    workflow(
                            "review",
                            reviewNodes(60),
                            List.of(new InputBinding("review", "requester_note", "/note")),
                            answerSchema(),
                            64000,
                            60);
            var definition = f.definitions.register(publication);
            assertNotNull(definition.compiled());
            assertEquals(1, definition.leaves().size());
            assertEquals(2, definition.compiled().flatPlan().nodes().size());
            var generate = path(definition, "generate");
            var review = path(definition, "review");
            assertNotNull(review.humanInput());
            assertNull(review.capabilityId());
            assertNull(review.subflow());
            var input =
                    definition
                            .compiled()
                            .resolveInput(
                                    review.id(),
                                    JSON.createObjectNode().put("note", "caller note"),
                                    Map.of(
                                            generate.id(),
                                            JSON.createObjectNode()
                                                    .put("answer", "generated candidate")));
            assertEquals(
                    JSON.readTree(
                            "{\"notice\":\"Review this value\",\"requester_note\":\"caller"
                                    + " note\",\"candidate\":\"generated candidate\"}"),
                    input);
            assertEquals(answerSchema(), review.humanInput().responseSchema());
            assertEquals(review.id(), definition.compiled().flatPlan().resultNode());
            assertEquals(definition, f.definitions.definition("review", "1", true));
            assertEquals(
                    definition,
                    JSON.readValue(JSON.writeValueAsString(definition), Definition.class));
            assertEquals(
                    definition.definitionHash(),
                    f.definitions.prepare(publication).definitionHash());
            f.grant("review@1");
            assertDoesNotThrow(() -> f.definitions.requireAuthorized(f.current(), "review", "1"));
            var described = f.definitions.describe(definition);
            assertEquals(60, ((Limits) described.get("limits")).maxWaitSeconds());
        }
    }

    @Test
    void humanInputCanFeedTaskAndStaticTaskValidationStillRuns() throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var response =
                    JSON.valueToTree(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("text", Map.of("type", "string")),
                                    "required",
                                    List.of("text"),
                                    "additionalProperties",
                                    false));
            var review =
                    new WorkflowPlan.Node(
                            "review",
                            null,
                            null,
                            JSON.createObjectNode().put("candidate", "value"),
                            List.of(),
                            List.of(),
                            null,
                            null,
                            null,
                            new WorkflowPlan.HumanInput("Edit text", response, 30));
            var finalTask =
                    task(
                            "result",
                            object(),
                            List.of(),
                            List.of(new WorkflowPlan.Binding("text", "review", "/text")));
            var definition =
                    f.definitions.register(
                            workflow(
                                    "reply-first",
                                    List.of(review, finalTask),
                                    List.of(),
                                    f.single("unused").resultSchema(),
                                    64000,
                                    30));
            assertEquals(
                    JSON.createObjectNode().put("text", "edited"),
                    definition
                            .compiled()
                            .resolveInput(
                                    path(definition, "result").id(),
                                    object(),
                                    Map.of(
                                            path(definition, "review").id(),
                                            JSON.createObjectNode().put("text", "edited"))));
            var invalid =
                    workflow(
                            "invalid-static",
                            List.of(
                                    task("generate", object(), List.of(), List.of()),
                                    human("review", 30, object(), List.of("generate"), List.of())),
                            List.of(),
                            answerSchema(),
                            64000,
                            30);
            assertEquals(
                    "INPUT_SCHEMA_INVALID",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(invalid)).code);
            var dynamic =
                    workflow(
                            "valid-dynamic",
                            invalid.workflow().template().nodes(),
                            List.of(new InputBinding("generate", "text", "/query")),
                            answerSchema(),
                            64000,
                            30);
            assertDoesNotThrow(() -> f.definitions.prepare(dynamic));
        }
    }

    @Test
    void nestedHumanNodesCountTowardRootWaitAndStepBudgetsAndFreezeTransitiveAuthority()
            throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            f.definitions.register(
                    workflow("child", reviewNodes(60), List.of(), answerSchema(), 64000, 60));
            var first =
                    new WorkflowPlan.Node(
                            "first",
                            null,
                            null,
                            object(),
                            List.of(),
                            List.of(),
                            new CapabilityRef("child", "1"),
                            null,
                            null);
            var second =
                    new WorkflowPlan.Node(
                            "second",
                            null,
                            null,
                            object(),
                            List.of("first"),
                            List.of(),
                            new CapabilityRef("child", "1"),
                            null,
                            null);
            var template = new WorkflowPlan(List.of(first, second), "second", 1, 128000, 120, null);
            var publication =
                    new Publication(
                            "parent",
                            "1",
                            Mode.WORKFLOW,
                            objectSchema(),
                            answerSchema(),
                            new Limits(128000, 120, 1, 4, 120),
                            null,
                            new Workflow(template, List.of()),
                            null);
            var root = f.definitions.register(publication);
            assertEquals(4, root.compiled().flatPlan().nodes().size());
            assertEquals(
                    2,
                    root.compiled().flatPlan().nodes().stream()
                            .filter(n -> n.humanInput() != null)
                            .count());
            assertEquals(1, root.leaves().size());
            assertEquals(1, root.compiled().frozenSubflows().size());
            assertNotNull(path(root, "second/review").humanInput());
            f.grant("parent@1");
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), root))
                            .code);
            f.grant("parent@1", "child@1");
            assertDoesNotThrow(() -> f.definitions.requireActive(f.current(), root));
            var small =
                    new Publication(
                            "insufficient-wait",
                            "1",
                            Mode.WORKFLOW,
                            objectSchema(),
                            answerSchema(),
                            new Limits(128000, 120, 1, 4, 119),
                            null,
                            publication.workflow(),
                            null);
            assertEquals(
                    "WORKFLOW_WAIT_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(small)).code);
            var steps =
                    new Publication(
                            "insufficient-steps",
                            "1",
                            Mode.WORKFLOW,
                            objectSchema(),
                            answerSchema(),
                            new Limits(128000, 120, 1, 3, 120),
                            null,
                            publication.workflow(),
                            null);
            assertEquals(
                    "WORKFLOW_EXPANDED_STEP_LIMIT",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(steps)).code);
            f.definitions.enable("child", "1", false);
            assertEquals(
                    "EXECUTION_DEFINITION_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), root))
                            .code);
        }
    }

    @Test
    void publicationRequiresTaskWaitBudgetAndExactFinalResponseSchema() throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var noTask =
                    workflow(
                            "only-human",
                            List.of(human("review", 60, object(), List.of(), List.of())),
                            List.of(),
                            answerSchema(),
                            64000,
                            60);
            assertEquals(
                    "WORKFLOW_TASK_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(noTask)).code);
            var absent =
                    workflow("no-wait", reviewNodes(60), List.of(), answerSchema(), 64000, null);
            assertEquals(
                    "WORKFLOW_WAIT_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(absent)).code);
            var shortWait =
                    workflow("short-wait", reviewNodes(60), List.of(), answerSchema(), 64000, 59);
            assertEquals(
                    "WORKFLOW_WAIT_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(shortWait)).code);
            var wrongResult =
                    workflow(
                            "wrong-result",
                            reviewNodes(60),
                            List.of(),
                            f.single("unused").resultSchema(),
                            64000,
                            60);
            assertEquals(
                    "EXECUTION_SCHEMA_MISMATCH",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(wrongResult)).code);
            var token =
                    workflow("short-token", reviewNodes(60), List.of(), answerSchema(), 63999, 60);
            assertEquals(
                    "EXECUTION_TOKEN_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.definitions.prepare(token)).code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition", Integer.class));
        }
    }

    @Test
    void strictPublicationParserRejectsCoercionAndUnknownHumanFields() throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var publication =
                    workflow("review", reviewNodes(60), List.of(), answerSchema(), 64000, 60);
            var body = JSON.valueToTree(publication);
            assertEquals(publication, f.definitions.request(body));
            for (String field : List.of("script", "assignee", "approved")) {
                var invalid = body.deepCopy();
                ((ObjectNode)
                                invalid.path("workflow")
                                        .path("template")
                                        .path("nodes")
                                        .get(1)
                                        .path("humanInput"))
                        .put(field, "unexpected");
                assertThrows(ApiProblem.class, () -> f.definitions.request(invalid));
            }
            var badTimeout = body.deepCopy();
            ((ObjectNode)
                            badTimeout
                                    .path("workflow")
                                    .path("template")
                                    .path("nodes")
                                    .get(1)
                                    .path("humanInput"))
                    .put("timeoutSeconds", "60");
            assertThrows(ApiProblem.class, () -> f.definitions.request(badTimeout));
            var badWait = body.deepCopy();
            ((ObjectNode) badWait.path("limits")).put("maxWaitSeconds", 60.1);
            assertThrows(ApiProblem.class, () -> f.definitions.request(badWait));
        }
    }
}
