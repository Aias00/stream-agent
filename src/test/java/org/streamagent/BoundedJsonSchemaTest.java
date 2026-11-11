package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.file.Files;
import java.nio.file.Path;

class BoundedJsonSchemaTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"type\":\"object\",\"required\":\"answer\"}",
                "{\"type\":\"object\",\"required\":[1]}",
                "{\"type\":\"object\",\"required\":[\"answer\",\"answer\"]}",
                "{\"type\":\"object\",\"properties\":[]}",
                "{\"type\":\"object\",\"properties\":{\"answer\":42}}",
                "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"unknown\"}}}",
                "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\",\"minimum\":\"zero\"}}}",
                "{\"type\":\"object\",\"items\":42}",
                "{\"type\":\"object\",\"additionalProperties\":42}",
                "{\"type\":\"object\",\"if\":[]}",
                "{\"type\":\"object\",\"oneOf\":{}}",
                "{\"type\":\"object\",\"$defs\":{\"nested\":{\"required\":\"answer\"}}}"
            })
    void rejectsMalformedSchemasBeforeTheyCanBePublished(String definition) throws Exception {
        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new BoundedJsonSchema(JSON.readTree(definition)));
        assertEquals("invalid JSON schema", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[", "(?=answer)", "(?<=answer)"})
    void rejectsInvalidOrUnsupportedRegexDuringConstruction(String pattern) {
        var definition = JSON.createObjectNode();
        definition.put("type", "object");
        definition
                .putObject("properties")
                .putObject("answer")
                .put("type", "string")
                .put("pattern", pattern);
        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> new BoundedJsonSchema(definition));
        assertEquals("invalid JSON schema", failure.getMessage());
        assertNull(
                failure.getCause(),
                "Do not expose schema fragments or loader details through API errors");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$ref", "$dynamicRef", "$recursiveRef"})
    void schemaReferencesRemainForbiddenEvenThoughTheBundledMetaSchemaUsesReferences(
            String keyword) {
        var definition = JSON.createObjectNode();
        definition.put("type", "object");
        definition
                .putObject("properties")
                .putObject("answer")
                .put(keyword, "https://example.invalid/private-schema");
        var failure =
                assertThrows(
                        IllegalArgumentException.class, () -> new BoundedJsonSchema(definition));
        assertEquals("schema references unsupported", failure.getMessage());
    }

    @Test
    void preservesConditionalValidationAndSafeRe2Patterns() throws Exception {
        var definition =
                JSON.readTree(
                        """
                        {"type":"object","properties":{"kind":{"enum":["measured","free"]},"count":{"type":"integer","minimum":0},"code":{"type":"string","pattern":"^[A-Z]{2}[0-9]{2}$"}},
                         "required":["kind","code"],"additionalProperties":false,
                         "if":{"properties":{"kind":{"const":"measured"}}},"then":{"required":["count"]},"else":{"not":{"required":["count"]}}}
                        """);
        var schema = new BoundedJsonSchema(definition);
        assertEquals(
                2,
                schema.parse("{\"kind\":\"measured\",\"code\":\"AB12\",\"count\":2}", 1000)
                        .path("count")
                        .asInt());
        assertDoesNotThrow(() -> schema.parse("{\"kind\":\"free\",\"code\":\"CD34\"}", 1000));
        assertThrows(
                IllegalArgumentException.class,
                () -> schema.parse("{\"kind\":\"measured\",\"code\":\"AB12\"}", 1000));
        assertThrows(
                IllegalArgumentException.class,
                () -> schema.parse("{\"kind\":\"free\",\"code\":\"CD34\",\"count\":2}", 1000));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        schema.parse(
                                "{\"kind\":\"measured\",\"code\":\"invalid\",\"count\":2}", 1000));
    }

    @Test
    void violationFeedbackIncludesSchemaOwnedFieldsButNeverCandidateValues() throws Exception {
        var schema =
                new BoundedJsonSchema(
                        JSON.readTree(
                                "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"]}"));
        var errors = schema.violations("{\"answer\":42,\"private_user_input\":\"secret\"}", 1000);
        assertTrue(errors.containsKey("$.answer:type"));
        assertFalse(errors.toString().contains("secret"));
        assertFalse(errors.toString().contains("private_user_input"));
    }

    @Test
    void repeatedArrayErrorsCannotExpandRepairFeedbackWithoutBound() throws Exception {
        var schema =
                new BoundedJsonSchema(
                        JSON.readTree(
                                "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}}"));
        var object = JSON.createObjectNode();
        var items = object.putArray("items");
        for (int i = 0; i < 100; i++) items.add(i);
        var errors = schema.violations(object.toString(), 65536);
        assertTrue(errors.size() <= 33);
        assertEquals(100, errors.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void prReviewFewShotExamplesSatisfyThePublishedSchema() throws Exception {
        var capability =
                JSON.readTree(
                        Files.readString(Path.of("examples/repo-triage/capability-v11.json")));
        var schema = new BoundedJsonSchema(capability.path("resultSchema"));
        var examples =
                JSON.readTree(
                        Files.readString(
                                Path.of("examples/repo-triage/review-result-examples.json")));
        assertEquals(3, examples.size());
        for (var example : examples)
            assertDoesNotThrow(() -> schema.parse(example.path("result").toString(), 65536));
    }

    @Test
    void currentFoodSchemasStillCompileAndValidateTheirReferenceInput() throws Exception {
        var capability =
                JSON.readTree(
                        Files.readString(Path.of("examples/api/food-recipe-capability-v2.json")));
        var input = new BoundedJsonSchema(capability.path("inputSchema"));
        assertDoesNotThrow(() -> new BoundedJsonSchema(capability.path("resultSchema")));
        assertDoesNotThrow(
                () ->
                        input.parse(
                                Files.readString(Path.of("examples/api/food-input.json")), 16000));
    }

    @Test
    void defaultOrExplicitSupportedDialectHasNoNetworkDependency() throws Exception {
        var definition =
                JSON.readTree(
                        "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"required\":[\"answer\"],\"properties\":{\"answer\":{\"type\":\"string\"}}}");
        var schema = new BoundedJsonSchema(definition);
        assertThrows(IllegalArgumentException.class, () -> schema.parse("{}", 1000));
        assertEquals("ok", schema.parse("{\"answer\":\"ok\"}", 1000).path("answer").asText());
    }
}
