package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

class ProcessorPublicationContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutionProcessors registry =
            new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);

    private ProcessorPublication contract(String schema) throws Exception {
        var definition = json.readTree(schema);
        new BoundedJsonSchema(definition);
        return new ProcessorPublication(definition, Set.of(), AgentRuntime.NATIVE_DESCRIPTOR);
    }

    private ProcessorPlan fields(String field) throws Exception {
        return new ProcessorPlan(
                List.of(
                        new ProcessorPlan.Binding(
                                ProcessorPlan.Kind.RESULT,
                                "result.required-fields",
                                "1",
                                json.valueToTree(Map.of("fields", List.of(field))))));
    }

    @Test
    void rejectsOnlyProvenContradictionsInRequiredTopLevelFields() throws Exception {
        var plan = fields("answer");
        for (var schema :
                List.of(
                        "{\"type\":\"object\",\"additionalProperties\":false}",
                        "{\"type\":\"object\",\"properties\":{\"other\":{}},\"additionalProperties\":false}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":false}}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"null\"}}}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":[\"null\"]}}}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"const\":null}}}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"enum\":[null]}}}",
                        "{\"type\":\"object\",\"patternProperties\":{\"^answer$\":false}}",
                        "{\"type\":\"object\",\"allOf\":[{\"additionalProperties\":false}]}",
                        "{\"type\":\"object\",\"additionalProperties\":{\"type\":\"null\"}}")) {
            var contract = contract(schema);
            assertTrue(contract.forbidsNonNullResultField("answer"), schema);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> registry.validatePublication(plan, contract),
                    schema);
        }
    }

    @Test
    void patternsOptionalFieldsAndOpenSchemasAreNotRejectedAsMissing() throws Exception {
        for (var schema :
                List.of(
                        "{\"type\":\"object\"}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{}},\"additionalProperties\":false}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":[\"string\",\"null\"]}}}",
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"enum\":[null,42]}}}",
                        "{\"type\":\"object\",\"patternProperties\":{\"^ans\":{\"type\":\"string\"}},\"additionalProperties\":false}",
                        "{\"type\":\"object\",\"anyOf\":[{\"properties\":{\"answer\":{\"type\":\"string\"}}},{\"properties\":{\"answer\":{\"type\":\"number\"}}}]}")) {
            var contract = contract(schema);
            assertFalse(contract.forbidsNonNullResultField("answer"), schema);
            assertDoesNotThrow(
                    () -> registry.validatePublication(fields("answer"), contract), schema);
        }
        var literal =
                contract(
                        "{\"type\":\"object\",\"properties\":{\"answer.part\":{}},\"additionalProperties\":false}");
        registry.validatePublication(fields("answer.part"), literal);
        assertTrue(
                literal.forbidsNonNullResultField("answer"),
                "dotted names are literal keys, not paths");
    }

    @Test
    void structuralRuntimeAndSmallestJsonBudgetsAreValidatedWithoutRunningAHook() throws Exception {
        var output = contract("{\"type\":\"object\"}");
        var plan =
                new ProcessorPlan(
                        List.of(
                                new ProcessorPlan.Binding(
                                        ProcessorPlan.Kind.MODEL,
                                        "model.output-limit",
                                        "1",
                                        json.valueToTree(Map.of("max_characters", 1)))));
        registry.validate(plan); // A native plain-text Agent can produce one character.
        assertThrows(
                IllegalArgumentException.class, () -> registry.validatePublication(plan, output));
        for (var capabilities :
                List.of(
                        new AgentRuntime.Capabilities(true, false, true, true, false, false, false),
                        new AgentRuntime.Capabilities(
                                true, true, false, true, false, false, false))) {
            var unsupported =
                    new ProcessorPublication(
                            output.resultSchema(),
                            Set.of(),
                            new AgentRuntime.Descriptor("fixture", "1", Set.of(), capabilities));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> registry.validatePublication(null, unsupported));
        }
        var noTools =
                new AgentRuntime.Descriptor(
                        "fixture",
                        "1",
                        Set.of(),
                        new AgentRuntime.Capabilities(
                                true, true, true, false, false, false, false));
        assertDoesNotThrow(
                () ->
                        new ProcessorPublication(output.resultSchema(), Set.of(), noTools)
                                .requireRuntime());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ProcessorPublication(
                                        output.resultSchema(), Set.of("clock_now"), noTools)
                                .requireRuntime());
    }
}
