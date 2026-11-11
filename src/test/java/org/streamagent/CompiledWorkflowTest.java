package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.access.ExecutionDefinitions.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Stream;

class CompiledWorkflowTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static JsonNode empty() {
        return JSON.createObjectNode();
    }

    static JsonNode objectSchema() {
        return JSON.createObjectNode().put("type", "object");
    }

    static WorkflowPlan.Node slot(
            String id,
            String child,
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
                new CapabilityRef(child, "1"),
                null,
                null);
    }

    static WorkflowPlan.Node leaf(
            String id,
            JsonNode input,
            List<String> dependencies,
            List<WorkflowPlan.Binding> bindings) {
        return new WorkflowPlan.Node(id, "generate.text", "1", input, dependencies, bindings);
    }

    static Publication workflow(
            String id,
            JsonNode input,
            JsonNode result,
            List<WorkflowPlan.Node> nodes,
            List<InputBinding> bindings,
            int parallel,
            long tokens,
            int seconds,
            int steps) {
        var template =
                new WorkflowPlan(nodes, nodes.getLast().id(), parallel, tokens, seconds, null);
        return new Publication(
                id,
                "1",
                Mode.WORKFLOW,
                input,
                result,
                new Limits(tokens, seconds, parallel, steps),
                null,
                new Workflow(template, bindings),
                null);
    }

    static final class Fixture extends ExecutionDefinitionsTest.Fixture {
        Fixture(String backend) throws Exception {
            super(backend);
        }

        JsonNode resultSchema() {
            return access.definition("generate.text", "1", true).capability().resultSchema();
        }

        Publication wrapper(String id, String child) {
            return CompiledWorkflowTest.workflow(
                    id,
                    objectSchema(),
                    resultSchema(),
                    List.of(
                            slot(
                                    "inner",
                                    child,
                                    JSON.createObjectNode().put("text", "nested"),
                                    List.of(),
                                    List.of())),
                    List.of(),
                    1,
                    64000,
                    120,
                    1);
        }

        Definition nested(String rootName) {
            var input =
                    JSON.valueToTree(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                            "text",
                                            Map.of("type", "string"),
                                            "fixed",
                                            Map.of("type", "string")),
                                    "required",
                                    List.of("text", "fixed"),
                                    "additionalProperties",
                                    false));
            var payload =
                    JSON.valueToTree(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("payload", input),
                                    "required",
                                    List.of("payload"),
                                    "additionalProperties",
                                    false));
            access.register(
                    new ApiAccess.Capability(
                            "payload", "1", "generate", payload, resultSchema(), 120),
                    "test");
            definitions.register(
                    new Publication(
                            "subsingle",
                            "1",
                            Mode.SINGLE_AGENT,
                            payload,
                            resultSchema(),
                            new Limits(64000, 120, 1, 1),
                            new Single(new CapabilityRef("payload", "1")),
                            null,
                            null));
            definitions.register(
                    CompiledWorkflowTest.workflow(
                            "subnested",
                            input,
                            resultSchema(),
                            List.of(slot("inner", "subsingle", empty(), List.of(), List.of())),
                            List.of(new InputBinding("inner", "payload", "")),
                            1,
                            64000,
                            120,
                            1));
            var nodes =
                    List.of(
                            leaf(
                                    "first",
                                    JSON.createObjectNode().put("text", "source"),
                                    List.of(),
                                    List.of()),
                            slot(
                                    "sub",
                                    "subnested",
                                    JSON.createObjectNode().put("fixed", "constant"),
                                    List.of(),
                                    List.of(new WorkflowPlan.Binding("text", "first", "/answer"))),
                            new WorkflowPlan.Node(
                                    "last",
                                    "generate.text",
                                    "1",
                                    empty(),
                                    List.of(),
                                    List.of(new WorkflowPlan.Binding("text", "sub", "/answer")),
                                    null,
                                    new WorkflowPlan.Condition(
                                            "/text",
                                            WorkflowPlan.Operator.EQ,
                                            JSON.getNodeFactory().textNode("run")),
                                    JSON.createObjectNode().put("answer", "fallback")));
            return definitions.register(
                    CompiledWorkflowTest.workflow(
                            rootName,
                            objectSchema(),
                            resultSchema(),
                            nodes,
                            List.of(),
                            1,
                            192000,
                            120,
                            3));
        }
    }

    record LegacyNode(
            String id,
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            List<String> dependsOn,
            List<WorkflowPlan.Binding> bindings) {}

    static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var out = JSON.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) out.set(name, canonical(value.get(name)));
            return out;
        }
        if (value.isArray()) {
            var out = JSON.createArrayNode();
            value.forEach(child -> out.add(canonical(child)));
            return out;
        }
        return value;
    }

    @Test
    void conditionsUseFixedScalarSemanticsWithoutCoercionAndDistinguishMissingFromNull() {
        var input =
                JSON.createObjectNode().put("n", 1).put("s", "1").put("b", false).putNull("null");
        assertTrue(
                new WorkflowPlan.Condition(
                                "/n",
                                WorkflowPlan.Operator.EQ,
                                JSON.getNodeFactory().numberNode(new BigDecimal("1.00")))
                        .test(input));
        assertFalse(
                new WorkflowPlan.Condition(
                                "/s", WorkflowPlan.Operator.EQ, JSON.getNodeFactory().numberNode(1))
                        .test(input));
        assertTrue(
                new WorkflowPlan.Condition(
                                "/b",
                                WorkflowPlan.Operator.NE,
                                JSON.getNodeFactory().booleanNode(true))
                        .test(input));
        assertTrue(
                new WorkflowPlan.Condition("/null", WorkflowPlan.Operator.EXISTS, null)
                        .test(input));
        assertTrue(
                new WorkflowPlan.Condition("/missing", WorkflowPlan.Operator.NOT_EXISTS, null)
                        .test(input));
        assertTrue(new WorkflowPlan.Condition("/null", WorkflowPlan.Operator.EQ, null).test(input));
        assertFalse(
                new WorkflowPlan.Condition(
                                "/missing",
                                WorkflowPlan.Operator.NE,
                                JSON.getNodeFactory().numberNode(1))
                        .test(input));
        for (var operator : List.of(WorkflowPlan.Operator.GT, WorkflowPlan.Operator.GTE))
            assertTrue(
                    new WorkflowPlan.Condition("/n", operator, JSON.getNodeFactory().numberNode(0))
                            .test(input));
        for (var operator : List.of(WorkflowPlan.Operator.LT, WorkflowPlan.Operator.LTE))
            assertTrue(
                    new WorkflowPlan.Condition("/n", operator, JSON.getNodeFactory().numberNode(2))
                            .test(input));
        assertFalse(
                new WorkflowPlan.Condition(
                                "/s", WorkflowPlan.Operator.GT, JSON.getNodeFactory().numberNode(0))
                        .test(input));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Condition(
                                "/n",
                                WorkflowPlan.Operator.GT,
                                JSON.getNodeFactory().textNode("0")));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Condition(
                                "/n",
                                WorkflowPlan.Operator.EXISTS,
                                JSON.getNodeFactory().booleanNode(true)));
        assertThrows(
                ApiProblem.class,
                () -> new WorkflowPlan.Condition("/~invalid", WorkflowPlan.Operator.EXISTS, null));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan.Condition(
                                "", WorkflowPlan.Operator.EQ, JSON.createArrayNode()));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void nestedWholeSlotInputCombinesConstantsResultsAndPointersWithoutExtraExecutableNodes(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var published = f.nested("root");
            assertEquals(
                    published,
                    JSON.readValue(JSON.writeValueAsString(published), Definition.class));
            var compiled = published.compiled();
            assertNotNull(compiled);
            assertEquals(3, compiled.flatPlan().nodes().size());
            assertEquals(2, compiled.contexts().size());
            assertEquals(2, compiled.frozenSubflows().size());
            var byPath = new HashMap<String, WorkflowPlan.Node>();
            for (var node : compiled.flatPlan().nodes())
                byPath.put(compiled.sourcePath(node.id()), node);
            assertEquals(Set.of("first", "sub/inner/result", "last"), byPath.keySet());
            String first = byPath.get("first").id(),
                    nested = byPath.get("sub/inner/result").id(),
                    last = byPath.get("last").id();
            assertEquals(
                    JSON.createObjectNode().put("text", "source"),
                    compiled.resolveInput(first, empty(), Map.of()));
            assertEquals(
                    JSON.readTree("{\"payload\":{\"fixed\":\"constant\",\"text\":\"upstream\"}}"),
                    compiled.resolveInput(
                            nested,
                            empty(),
                            Map.of(first, JSON.createObjectNode().put("answer", "upstream"))));
            var finalInput =
                    compiled.resolveInput(
                            last,
                            empty(),
                            Map.of(nested, JSON.createObjectNode().put("answer", "skip")));
            assertEquals(JSON.createObjectNode().put("text", "skip"), finalInput);
            assertFalse(byPath.get("last").shouldRun(finalInput));
            assertEquals(
                    Set.of(first),
                    compiled.flatPlan().dependencies(byPath.get("sub/inner/result")));
            assertEquals(Set.of(nested), compiled.flatPlan().dependencies(byPath.get("last")));
            assertThrows(ApiProblem.class, () -> compiled.resolveInput(nested, empty(), Map.of()));
            assertEquals(published, f.definitions.definition("root", "1", true));
            assertEquals(
                    published,
                    JSON.readValue(JSON.writeValueAsString(published), Definition.class));
            var again = f.definitions.prepare(published.publication());
            assertEquals(published.definitionHash(), again.definitionHash());
            assertEquals(compiled, again.compiled());
            assertTrue(
                    compiled.flatPlan().nodes().stream()
                            .allMatch(node -> node.id().length() <= 32 && node.subflow() == null));
            assertEquals("fallback", byPath.get("last").skippedResult().path("answer").asText());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void authorityIncludesEveryFrozenSubflowAndLeafAndRevocationDoesNotMutateSnapshots(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var definition = f.nested("root");
            String original = JSON.writeValueAsString(definition);
            f.leafGrants(Set.of("generate.text@1", "payload@1"));
            f.grant("root@1");
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.grant("root@1", "subnested@1", "subsingle@1");
            assertDoesNotThrow(() -> f.definitions.requireActive(f.current(), definition));
            f.definitions.enable("subsingle", "1", false);
            assertEquals(
                    "EXECUTION_DEFINITION_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.definitions.enable("subsingle", "1", true);
            f.leafGrants(Set.of("generate.text@1"));
            assertEquals(
                    "CAPABILITY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            assertEquals(
                    original,
                    JSON.writeValueAsString(f.definitions.definition("root", "1", false)));
        }
    }

    @Test
    void oldWorkflowNodeBytesAndFrozenHashStayIdenticalAndLegacyParserRejectsExtensions()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var publication = f.workflow("old");
            var definition = f.definitions.prepare(publication);
            assertNull(definition.compiled());
            for (var node : publication.workflow().template().nodes())
                assertEquals(
                        JSON.valueToTree(
                                new LegacyNode(
                                        node.id(),
                                        node.capabilityId(),
                                        node.capabilityVersion(),
                                        node.input(),
                                        node.dependsOn(),
                                        node.bindings())),
                        JSON.valueToTree(node));
            var optionalNulls =
                    (ObjectNode)
                            JSON.valueToTree(publication.workflow().template().nodes().getFirst());
            optionalNulls.putNull("when").putNull("skippedResult").putNull("subflow");
            assertEquals(
                    publication.workflow().template().nodes().getFirst(),
                    JSON.treeToValue(optionalNulls, WorkflowPlan.Node.class));
            var hash = JSON.createObjectNode();
            hash.set("publication", JSON.valueToTree(publication));
            hash.set("leaves", JSON.valueToTree(definition.leaves()));
            assertEquals(ApiAccess.hash(canonical(hash).toString()), definition.definitionHash());
            assertFalse(JSON.valueToTree(definition).has("compiled"));
            assertEquals(
                    definition,
                    JSON.readValue(JSON.writeValueAsString(definition), Definition.class));
            var legacy =
                    JSON.valueToTree(
                            Map.of(
                                    "nodes",
                                    List.of(ApiWorkflowsTest.node("one")),
                                    "result_node",
                                    "one",
                                    "max_tokens",
                                    64000));
            assertDoesNotThrow(() -> WorkflowPlan.parse(legacy));
            for (String extension : List.of("when", "subflow", "skippedResult", "skipped_result")) {
                var changed = legacy.deepCopy();
                ((ObjectNode) changed.path("nodes").get(0)).set(extension, empty());
                assertThrows(ApiProblem.class, () -> WorkflowPlan.parse(changed));
            }
        }
    }

    @Test
    void fallbackMustMatchThePublishedLeafSchemaAndSubflowSlotsCannotHaveConditions()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var condition =
                    new WorkflowPlan.Condition(
                            "/text",
                            WorkflowPlan.Operator.EQ,
                            JSON.getNodeFactory().textNode("execute"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new WorkflowPlan.Node(
                                    "slot",
                                    null,
                                    null,
                                    empty(),
                                    List.of(),
                                    List.of(),
                                    new CapabilityRef("child", "1"),
                                    condition,
                                    JSON.createObjectNode().put("answer", "skip")));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new WorkflowPlan.Node(
                                    "node",
                                    "generate.text",
                                    "1",
                                    empty(),
                                    List.of(),
                                    List.of(),
                                    null,
                                    condition,
                                    null));
            var node =
                    new WorkflowPlan.Node(
                            "node",
                            "generate.text",
                            "1",
                            JSON.createObjectNode().put("text", "skip"),
                            List.of(),
                            List.of(),
                            null,
                            condition,
                            JSON.createObjectNode().put("wrong", "result"));
            var invalid =
                    workflow(
                            "invalid",
                            objectSchema(),
                            f.resultSchema(),
                            List.of(node),
                            List.of(),
                            1,
                            64000,
                            120,
                            1);
            assertEquals(
                    "WORKFLOW_SKIPPED_RESULT_INVALID",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(invalid)).code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition WHERE"
                                    + " definition_id='invalid'",
                            Integer.class));
            var good =
                    new WorkflowPlan.Node(
                            "node",
                            "generate.text",
                            "1",
                            node.input(),
                            List.of(),
                            List.of(),
                            null,
                            condition,
                            JSON.createObjectNode().put("answer", "fallback"));
            var publication =
                    workflow(
                            "valid",
                            objectSchema(),
                            f.resultSchema(),
                            List.of(good),
                            List.of(),
                            1,
                            64000,
                            120,
                            1);
            assertEquals(publication, f.definitions.request(JSON.valueToTree(publication)));
            var frozen = f.definitions.register(publication);
            assertNotNull(frozen.compiled());
            assertEquals(frozen, JSON.readValue(JSON.writeValueAsString(frozen), Definition.class));
        }
    }

    @Test
    void expansionHonorsDepthLeafBudgetStepAndInheritedLimitsBeforePublication() throws Exception {
        try (var f = new Fixture("h2")) {
            f.definitions.register(f.single("base"));
            String previous = "base";
            for (int i = 1; i <= 3; i++) {
                String id = "depth" + i;
                f.definitions.register(f.wrapper(id, previous));
                previous = id;
            }
            assertEquals(
                    "SUBFLOW_DEPTH_LIMIT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.register(f.wrapper("too-deep", "depth3")))
                            .code);
            var nodes = new ArrayList<WorkflowPlan.Node>();
            for (int i = 0; i < 5; i++)
                nodes.add(
                        leaf(
                                "step" + i,
                                i == 0 ? JSON.createObjectNode().put("text", "start") : empty(),
                                List.of(),
                                i == 0
                                        ? List.of()
                                        : List.of(
                                                new WorkflowPlan.Binding(
                                                        "text", "step" + (i - 1), "/answer"))));
            f.definitions.register(
                    workflow(
                            "five",
                            objectSchema(),
                            f.resultSchema(),
                            nodes,
                            List.of(),
                            1,
                            320000,
                            120,
                            5));
            var both =
                    List.of(
                            slot("a", "five", empty(), List.of(), List.of()),
                            slot("b", "five", empty(), List.of("a"), List.of()));
            assertEquals(
                    "WORKFLOW_EXPANDED_NODE_LIMIT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.register(
                                                    workflow(
                                                            "too-many",
                                                            objectSchema(),
                                                            f.resultSchema(),
                                                            both,
                                                            List.of(),
                                                            1,
                                                            640000,
                                                            120,
                                                            10)))
                            .code);
            var one = List.of(slot("a", "five", empty(), List.of(), List.of()));
            assertEquals(
                    "WORKFLOW_EXPANDED_STEP_LIMIT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.register(
                                                    workflow(
                                                            "too-few-steps",
                                                            objectSchema(),
                                                            f.resultSchema(),
                                                            one,
                                                            List.of(),
                                                            1,
                                                            320000,
                                                            120,
                                                            4)))
                            .code);
            assertEquals(
                    "EXECUTION_TOKEN_BUDGET_TOO_SMALL",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.register(
                                                    workflow(
                                                            "too-few-tokens",
                                                            objectSchema(),
                                                            f.resultSchema(),
                                                            one,
                                                            List.of(),
                                                            1,
                                                            319999,
                                                            120,
                                                            5)))
                            .code);
            assertEquals(
                    "SUBFLOW_LIMITS_EXCEEDED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.register(
                                                    workflow(
                                                            "too-parallel",
                                                            objectSchema(),
                                                            f.resultSchema(),
                                                            one,
                                                            List.of(),
                                                            2,
                                                            320000,
                                                            120,
                                                            5)))
                            .code);
            assertEquals(
                    "SUBFLOW_LIMITS_EXCEEDED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.register(
                                                    workflow(
                                                            "too-slow",
                                                            objectSchema(),
                                                            f.resultSchema(),
                                                            one,
                                                            List.of(),
                                                            1,
                                                            320000,
                                                            121,
                                                            5)))
                            .code);
        }
    }

    @Test
    void staticConditionAndSubflowInputsAreValidatedWhileDynamicContextsRemainDeferred()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var condition = new WorkflowPlan.Condition("/text", WorkflowPlan.Operator.EXISTS, null);
            var node =
                    new WorkflowPlan.Node(
                            "result",
                            "generate.text",
                            "1",
                            empty(),
                            List.of(),
                            List.of(),
                            null,
                            condition,
                            JSON.createObjectNode().put("answer", "fallback"));
            var missing =
                    workflow(
                            "static-missing",
                            objectSchema(),
                            f.resultSchema(),
                            List.of(node),
                            List.of(),
                            1,
                            64000,
                            120,
                            1);
            assertEquals(
                    "INPUT_SCHEMA_INVALID",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(missing)).code);
            f.definitions.register(f.single("single"));
            var slot = slot("child", "single", empty(), List.of(), List.of());
            var invalid =
                    workflow(
                            "invalid-slot",
                            objectSchema(),
                            f.resultSchema(),
                            List.of(slot),
                            List.of(),
                            1,
                            64000,
                            120,
                            1);
            assertEquals(
                    "SUBFLOW_INPUT_SCHEMA_INVALID",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(invalid)).code);
            var dynamic =
                    workflow(
                            "dynamic-slot",
                            objectSchema(),
                            f.resultSchema(),
                            List.of(slot),
                            List.of(new InputBinding("child", "text", "/text")),
                            1,
                            64000,
                            120,
                            1);
            var definition = f.definitions.register(dynamic);
            assertNotNull(definition.compiled());
            var leaf = definition.compiled().flatPlan().nodes().getFirst();
            assertEquals(
                    JSON.createObjectNode().put("text", "actual"),
                    definition
                            .compiled()
                            .resolveInput(
                                    leaf.id(),
                                    JSON.createObjectNode().put("text", "actual"),
                                    Map.of()));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition WHERE definition_id IN"
                                    + " ('static-missing','invalid-slot')",
                            Integer.class));
        }
    }

    @Test
    void aLiteralLeafIsCheckedEvenWhenItsEnclosingContextDependsOnCallerInput() {
        var flat =
                new WorkflowPlan(
                        List.of(leaf("literal", empty(), List.of(), List.of())),
                        "literal",
                        1,
                        64000,
                        120,
                        null);
        var dynamic =
                new CompiledWorkflow.InputContext(
                        "context",
                        "root",
                        empty(),
                        List.of(),
                        List.of(new CompiledWorkflow.Parameter("text", "/caller")),
                        objectSchema());
        var literal =
                new CompiledWorkflow.InputContext(
                        "literal", "context", empty(), List.of(), List.of(), null);
        var compiled =
                new CompiledWorkflow(
                        flat,
                        List.of(dynamic),
                        List.of(
                                new CompiledWorkflow.LeafInput(
                                        "literal", "child/literal", literal, false)),
                        List.of());
        var schema =
                JSON.valueToTree(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("text", Map.of("type", "string")),
                                "required",
                                List.of("text")));
        assertEquals(
                "INPUT_SCHEMA_INVALID",
                assertThrows(
                                ApiProblem.class,
                                () -> compiled.validateStaticInputs(Map.of("literal", schema)))
                        .code);
    }
}
