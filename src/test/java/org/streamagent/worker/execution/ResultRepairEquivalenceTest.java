package org.streamagent.worker.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;

class ResultRepairEquivalenceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void longEvidenceWithinCurrentTransportBoundIsReadableAndPreserved() throws Exception {
        String text = "e".repeat(20000);
        var original = read("{\"evidence\":\"" + text + "\"}");
        var schema =
                read("{\"type\":\"object\",\"properties\":{\"evidence\":{\"type\":\"string\"}}}");
        assertEquals(original, ResultRepairEquivalence.read(original.toString()));
        assertEquals(original, ResultRepairEquivalence.project(original, schema));
        assertNull(ResultRepairEquivalence.read("{\"evidence\":\"" + "中".repeat(23000) + "\"}"));
    }

    @Test
    void uniqueOuterObjectAllowsProseAndFencesButNeverSelectsBetweenAlternatives() {
        assertEquals(
                read("{\"answer\":{\"text\":\"brace } inside\"}}"),
                ResultRepairEquivalence.uniqueObject(
                        "Summary\n```json\n{\"answer\":{\"text\":\"brace } inside\"}}\n```"));
        assertNull(
                ResultRepairEquivalence.uniqueObject("{\"answer\":\"a\"} then {\"answer\":\"b\"}"));
        assertNull(ResultRepairEquivalence.uniqueObject("{\"answer\":\"a\",\"answer\":\"b\"}"));
        assertNull(
                ResultRepairEquivalence.uniqueObject(
                        "unfinished { followed by {\"answer\":\"a\"}"));
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void nestedProjectionPreservesArraysAndUsesOnlyPublishedDefaults() throws Exception {
        var schema =
                json.readTree(
                        """
                        {"type":"object","additionalProperties":false,"required":["items","status"],"properties":{
                          "status":{"type":"string","default":"unknown"},
                          "items":{"type":"array","items":{"type":"object","additionalProperties":false,
                            "required":["name","confirmed"],"properties":{"name":{"type":"string"},"confirmed":{"type":"boolean","default":false}}}}}}
                        """);
        var original =
                json.readTree(
                        "{\"items\":[{\"name\":\"first\",\"noise\":1},{\"name\":\"second\"}],\"extra\":true}");
        var projected = ResultRepairEquivalence.project(original, schema);
        assertEquals(
                json.readTree(
                        "{\"items\":[{\"name\":\"first\",\"confirmed\":false},{\"name\":\"second\",\"confirmed\":false}],\"status\":\"unknown\"}"),
                projected);
        assertTrue(original.has("extra"));
        assertFalse(original.has("status"));
        assertTrue(ResultRepairEquivalence.preserves(original, projected, schema));
        assertFalse(ResultRepairEquivalence.missingFacts(original, schema));
    }

    @Test
    void repeatedDefaultsCannotExpandBeyondTheBound() throws Exception {
        var schema =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"required\":[\"fact\"],\"properties\":{\"fact\":{\"default\":\""
                                + "x".repeat(24000)
                                + "\"}}}}}}");
        assertNull(
                ResultRepairEquivalence.project(json.readTree("{\"items\":[{},{},{}]}"), schema));
    }

    @Test
    void stringLimitsUseCodePointsAndNeverRequireChangingAllowedUnknownFields() throws Exception {
        var schema =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"maxLength\":1}}}");
        assertFalse(
                ResultRepairEquivalence.valueConstraint(
                        json.readTree("{\"answer\":\"\uD83D\uDE00\"}"), schema));
        assertTrue(
                ResultRepairEquivalence.valueConstraint(
                        json.readTree("{\"answer\":\"xx\"}"), schema));
        assertFalse(
                ResultRepairEquivalence.valueConstraint(
                        json.readTree("{\"unrestricted\":\"long text\"}"), schema));
    }

    @Test
    void unknownAllowedFieldsAreFactsAndCannotBeRemoved() throws Exception {
        var schema =
                json.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}}}");
        var original = json.readTree("{\"answer\":\"ok\",\"evidence\":\"retain\"}");
        assertEquals(original, ResultRepairEquivalence.project(original, schema));
        assertFalse(
                ResultRepairEquivalence.preserves(
                        original, json.readTree("{\"answer\":\"ok\"}"), schema));
    }

    @Test
    void missingRequiredFactsAreRejectedWhileExistingNullsAreNotCoerced() throws Exception {
        var schema =
                json.readTree(
                        "{\"type\":\"object\",\"required\":[\"answer\"],\"properties\":{\"answer\":{\"type\":\"string\",\"default\":\"unknown\"}}}");
        var original = json.readTree("{\"answer\":null}");
        assertEquals(original, ResultRepairEquivalence.project(original, schema));
        var missing =
                json.readTree(
                        "{\"type\":\"object\",\"required\":[\"fact\"],\"properties\":{\"fact\":{\"type\":\"string\"}}}");
        assertTrue(ResultRepairEquivalence.missingFacts(json.readTree("{}"), missing));
        assertEquals(
                json.readTree("{}"), ResultRepairEquivalence.project(json.readTree("{}"), missing));
    }
}
