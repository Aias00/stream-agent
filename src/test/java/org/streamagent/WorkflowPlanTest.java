package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.*;

import java.util.*;

class WorkflowPlanTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode node(String id) {
        return JSON.createObjectNode()
                .put("id", id)
                .put("capability_id", "nutrition.lookup")
                .put("capability_version", "1")
                .set("input", JSON.createObjectNode());
    }

    private static ObjectNode plan() {
        var plan = JSON.createObjectNode().put("result_node", "summary").put("max_tokens", 64000);
        var nodes = plan.putArray("nodes");
        nodes.add(node("lookup"));
        var summary = node("summary");
        summary.putArray("bindings")
                .addObject()
                .put("input_key", "nutrition")
                .put("from_node", "lookup")
                .put("result_pointer", "/items/0");
        nodes.add(summary);
        return plan;
    }

    private static ObjectNode nth(ObjectNode plan, int index) {
        return (ObjectNode) plan.path("nodes").get(index);
    }

    private static void invalid(JsonNode body) {
        var error = assertThrows(ApiProblem.class, () -> WorkflowPlan.parse(body));
        assertEquals(400, error.status);
        assertEquals("INVALID_WORKFLOW", error.code);
        assertEquals("INVALID_WORKFLOW", error.getMessage());
    }

    @Test
    void parsesDefaultsAndTreatsBindingsAsDependencies() {
        var parsed = WorkflowPlan.parse(plan());
        assertEquals(2, parsed.nodes().size());
        assertEquals("summary", parsed.resultNode());
        assertEquals(2, parsed.maxParallel());
        assertEquals(120, parsed.deadlineSeconds());
        assertEquals(64000, parsed.maxTokens());
        assertEquals(Set.of("lookup"), parsed.dependencies(parsed.nodes().get(1)));
        assertTrue(parsed.businessReference().isEmpty());
        var raw = plan();
        ((ObjectNode) nth(raw, 1).path("bindings").get(0)).remove("result_pointer");
        assertEquals(
                "", WorkflowPlan.parse(raw).nodes().get(1).bindings().getFirst().resultPointer());
    }

    @Test
    void rejectsCyclesUnknownDependenciesSelfReferencesAndUnusedNodes() {
        var cycle = plan();
        nth(cycle, 0).putArray("depends_on").add("summary");
        invalid(cycle);
        var unknown = plan();
        nth(unknown, 0).putArray("depends_on").add("missing");
        invalid(unknown);
        var self = plan();
        nth(self, 0).putArray("depends_on").add("lookup");
        invalid(self);
        var selfBinding = plan();
        ((ObjectNode) nth(selfBinding, 1).path("bindings").get(0)).put("from_node", "summary");
        invalid(selfBinding);
        var unused = plan();
        ((ArrayNode) unused.path("nodes")).add(node("unused"));
        invalid(unused);
        var unrelatedCycle = plan();
        var a = node("a");
        a.putArray("depends_on").add("b");
        var b = node("b");
        b.putArray("depends_on").add("a");
        ((ArrayNode) unrelatedCycle.path("nodes")).add(a).add(b);
        invalid(unrelatedCycle);
        var noResult = plan().put("result_node", "missing");
        invalid(noResult);
    }

    @Test
    void validatesBoundedFanInAndRejectsRepeatedIdsOrDependencies() {
        var eight =
                JSON.createObjectNode()
                        .put("result_node", "summary")
                        .put("max_tokens", 10000000)
                        .put("max_parallel", 4)
                        .put("deadline_seconds", 300);
        var nodes = eight.putArray("nodes");
        var summary = node("summary");
        var dependencies = summary.putArray("depends_on");
        for (int i = 0; i < 7; i++) {
            nodes.add(node("source" + i));
            dependencies.add("source" + i);
        }
        nodes.add(summary);
        assertEquals(8, WorkflowPlan.parse(eight).nodes().size());
        nodes.add(node("extra"));
        invalid(eight);
        var duplicate = plan();
        ((ArrayNode) duplicate.path("nodes")).add(node("lookup"));
        invalid(duplicate);
        var duplicateDependency = plan();
        nth(duplicateDependency, 1).putArray("depends_on").add("lookup").add("lookup");
        invalid(duplicateDependency);
        var empty = plan();
        empty.putArray("nodes");
        invalid(empty);
    }

    @Test
    void bindingsCannotOverwriteStaticFieldsEvenNullOrRepeatTheirTarget() {
        var collision = plan();
        ((ObjectNode) nth(collision, 1).path("input")).putNull("nutrition");
        invalid(collision);
        var duplicate = plan();
        ((ArrayNode) nth(duplicate, 1).path("bindings"))
                .addObject()
                .put("input_key", "nutrition")
                .put("from_node", "lookup");
        invalid(duplicate);
        var unknown = plan();
        ((ObjectNode) nth(unknown, 1).path("bindings").get(0)).put("from_node", "other");
        invalid(unknown);
    }

    @Test
    void limitsEachNodeToSixteenBindingsBeforeDispatch() {
        var body = plan();
        var bindings = nth(body, 1).putArray("bindings");
        for (int i = 0; i < 16; i++)
            bindings.addObject().put("input_key", "key" + i).put("from_node", "lookup");
        assertEquals(16, WorkflowPlan.parse(body).nodes().get(1).bindings().size());
        bindings.addObject().put("input_key", "overflow").put("from_node", "lookup");
        invalid(body);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "#",
                "#/items",
                "https://example.test/data",
                "items/0",
                "/~",
                "/~2",
                "/x~q/y"
            })
    void rejectsNonLocalOrMalformedJsonPointers(String pointer) {
        var body = plan();
        ((ObjectNode) nth(body, 1).path("bindings").get(0)).put("result_pointer", pointer);
        invalid(body);
    }

    @Test
    void acceptsRfc6901EscapesAndBoundsPointerLength() {
        for (String pointer : List.of("", "/", "/a~1b/~0key", "/items/0", "/a%20b")) {
            var body = plan();
            ((ObjectNode) nth(body, 1).path("bindings").get(0)).put("result_pointer", pointer);
            assertEquals(
                    pointer,
                    WorkflowPlan.parse(body).nodes().get(1).bindings().getFirst().resultPointer());
        }
        var body = plan();
        ((ObjectNode) nth(body, 1).path("bindings").get(0))
                .put("result_pointer", "/" + "a".repeat(256));
        invalid(body);
    }

    @Test
    void rejectsUnknownFieldsAndWrongJsonTypesAtEveryBoundary() {
        var extra = plan().put("tools", "PRIVATE");
        invalid(extra);
        var nodeExtra = plan();
        nth(nodeExtra, 0).put("agent_id", "other");
        invalid(nodeExtra);
        var bindingExtra = plan();
        ((ObjectNode) nth(bindingExtra, 1).path("bindings").get(0))
                .put("url", "https://example.test");
        invalid(bindingExtra);
        for (String field : List.of("nodes", "result_node", "max_tokens")) {
            var missing = plan();
            missing.remove(field);
            invalid(missing);
        }
        for (String field : List.of("max_parallel", "max_tokens", "deadline_seconds")) {
            invalid(plan().put(field, "2"));
            invalid(plan().put(field, 1.5));
            invalid(plan().putNull(field));
            invalid(plan().put(field, Long.MAX_VALUE));
            invalid(plan().put(field, 0));
        }
        invalid(plan().put("max_parallel", 5));
        invalid(plan().put("max_tokens", 10000001));
        invalid(plan().put("deadline_seconds", 301));
        invalid(plan().set("business_reference", JSON.createArrayNode()));
        for (String field : List.of("depends_on", "bindings", "input")) {
            var body = plan();
            nth(body, 0).putNull(field);
            invalid(body);
        }
        var inputArray = plan();
        nth(inputArray, 0).putArray("input");
        invalid(inputArray);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Lookup", "_lookup", "1lookup", "with space", "x/y", ""})
    void nodeNamesAreCanonicalAndCaseSensitive(String name) {
        var body = plan();
        nth(body, 0).put("id", name);
        invalid(body);
    }

    @Test
    void rejectsOversizedStaticInputsAndBusinessReferencesBeforeDispatch() {
        var tooLong = plan();
        ((ObjectNode) nth(tooLong, 0).path("input")).put("text", "a".repeat(4000));
        invalid(tooLong);
        var deep = plan();
        var value = (ObjectNode) nth(deep, 0).path("input");
        for (int i = 0; i < 25; i++) value = value.putObject("nested");
        invalid(deep);
        var reference = plan();
        reference.putObject("business_reference").put("bad key", "value");
        invalid(reference);
        reference = plan();
        reference.putObject("business_reference").put("key", 4);
        invalid(reference);
        reference = plan();
        reference.putObject("business_reference").put("key", "a".repeat(257));
        invalid(reference);
        reference = plan();
        var fields = reference.putObject("business_reference");
        for (int i = 0; i < 9; i++) fields.put("k" + i, "value");
        invalid(reference);
        reference = plan();
        reference
                .putObject("business_reference")
                .put("one", "汉".repeat(256))
                .put("two", "汉".repeat(256));
        invalid(reference);
        var nonJson = plan();
        ((ObjectNode) nth(nonJson, 0).path("input")).put("number", Double.NaN);
        invalid(nonJson);
    }

    @Test
    void boundsTheWholePlanIncludingManySmallBindings() {
        var body = JSON.createObjectNode().put("result_node", "n7").put("max_tokens", 1000000);
        var nodes = body.putArray("nodes");
        var stored = new ArrayList<WorkflowPlan.Node>();
        for (int i = 0; i < 8; i++) {
            var value = node("n" + i);
            var input = (ObjectNode) value.path("input");
            input.put("text", "a".repeat(3950));
            var fields = value.putArray("bindings");
            var bindings = new ArrayList<WorkflowPlan.Binding>();
            if (i > 0)
                for (int b = 0; b < 16; b++) {
                    String pointer = "/" + "a".repeat(255);
                    fields.addObject()
                            .put("input_key", "key" + b)
                            .put("from_node", "n" + (i - 1))
                            .put("result_pointer", pointer);
                    bindings.add(new WorkflowPlan.Binding("key" + b, "n" + (i - 1), pointer));
                }
            nodes.add(value);
            stored.add(
                    new WorkflowPlan.Node(
                            "n" + i, "nutrition.lookup", "1", input, List.of(), bindings));
        }
        assertTrue(body.toString().length() > 65536);
        invalid(body);
        assertEquals(
                "INVALID_WORKFLOW",
                assertThrows(
                                ApiProblem.class,
                                () ->
                                        new WorkflowPlan(
                                                stored,
                                                "n7",
                                                2,
                                                1000000,
                                                120,
                                                JSON.createObjectNode()))
                        .code);
    }

    @Test
    void fingerprintNormalizesGraphOrderingAndDefaultsButPreservesBusinessArrayOrder() {
        var first = plan();
        ((ObjectNode) nth(first, 0).path("input")).put("z", 1).putArray("a").add(1).add(2);
        var other = first.deepCopy();
        other.put("max_parallel", 2).put("deadline_seconds", 120).putObject("business_reference");
        nth(other, 1).putArray("depends_on").add("lookup");
        ((ObjectNode) nth(other, 0).path("input")).remove("z");
        ((ObjectNode) nth(other, 0).path("input")).put("z", 1);
        var nodes = (ArrayNode) other.path("nodes");
        var lookup = nodes.remove(0);
        nodes.add(lookup);
        assertEquals(
                WorkflowPlan.parse(first).fingerprint(JSON),
                WorkflowPlan.parse(other).fingerprint(JSON));
        ((ObjectNode) nth(other, 1).path("input")).putArray("a").add(2).add(1);
        assertNotEquals(
                WorkflowPlan.parse(first).fingerprint(JSON),
                WorkflowPlan.parse(other).fingerprint(JSON));
        var changed = first.deepCopy().put("max_tokens", 64001);
        assertNotEquals(
                WorkflowPlan.parse(first).fingerprint(JSON),
                WorkflowPlan.parse(changed).fingerprint(JSON));
    }

    @Test
    void storedCamelCaseRecordsRoundTripAndRemainDefensiveAgainstMutation() throws Exception {
        var body = plan();
        body.putObject("business_reference").put("menu", "weekly");
        ((ObjectNode) nth(body, 0).path("input")).put("text", "original");
        var original = WorkflowPlan.parse(body);
        String fingerprint = original.fingerprint(JSON);
        ((ObjectNode) nth(body, 0).path("input")).put("text", "changed");
        ((ObjectNode) original.nodes().getFirst().input()).put("text", "changed");
        ((ObjectNode) original.businessReference()).put("menu", "changed");
        assertEquals(fingerprint, original.fingerprint(JSON));
        assertThrows(UnsupportedOperationException.class, () -> original.nodes().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> original.dependencies(original.nodes().get(1)).clear());
        String encoded = JSON.writeValueAsString(original);
        assertTrue(encoded.contains("capabilityId"));
        var restored = JSON.readValue(encoded, WorkflowPlan.class);
        assertEquals(original, restored);
        assertEquals(fingerprint, restored.fingerprint(JSON));
        var corrupted = JSON.readTree(encoded);
        ((ObjectNode) corrupted).put("maxTokens", 0);
        assertThrows(
                com.fasterxml.jackson.core.JsonProcessingException.class,
                () -> JSON.treeToValue(corrupted, WorkflowPlan.class));
    }
}
