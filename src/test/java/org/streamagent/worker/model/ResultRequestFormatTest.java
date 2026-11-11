package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;

import java.util.*;

class ResultRequestFormatTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void optInAppliesOnlyToResultTurnsAndScopeIsCleared() throws Exception {
        var settings = new ModelSettings();
        settings.setStructuredOutput("json_schema");
        var schema =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        json.readTree(
                                "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        try (var scope = ResultOutput.open(schema)) {
            schema.put("private", "changed");
            var body = new HashMap<String, Object>();
            ResultRequestFormat.apply(body, settings, false);
            assertFalse(body.containsKey("response_format"));
            ResultRequestFormat.apply(body, settings, true);
            var format = json.valueToTree(body.get("response_format"));
            assertTrue(format.path("json_schema").path("strict").asBoolean());
            assertFalse(format.toString().contains("private"));
        }
        assertNull(ResultOutput.schema());
    }

    @Test
    void unsupportedProvidersAndSchemasFailExplicitlyRatherThanPretendingStrictness()
            throws Exception {
        var settings = new ModelSettings();
        settings.setStructuredOutput("json_schema");
        try (var scope =
                ResultOutput.open(
                        json.readTree(
                                "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}}}"))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ResultRequestFormat.apply(new HashMap<>(), settings, true));
        }
        settings.setStructuredOutput("json_object");
        settings.setProtocol("anthropic");
        assertThrows(IllegalArgumentException.class, settings::validateStreaming);
    }

    @Test
    void defaultDoesNotChangeOrdinaryChatAndNamedRoutesInheritExplicitMode() {
        var deployment = new ModelSettings();
        deployment.setMode("compatible");
        deployment.setStructuredOutput("json_object");
        var route = new ModelSettings.Route();
        route.setBaseUrl("https://fixture.invalid/v1");
        route.setStructuredOutput("prompt");
        deployment.getRoutes().put("fixture", route);
        assertEquals(
                "prompt",
                deployment
                        .forBinding(
                                new ExecutionSelection.ModelBinding(
                                        "binding", 1, "test", true, "fixture", "test"))
                        .getStructuredOutput());
        assertEquals(
                "json_object",
                deployment
                        .forBinding(
                                new ExecutionSelection.ModelBinding(
                                        "binding", 1, "test", true, "default", "test"))
                        .getStructuredOutput());
        var body = new HashMap<String, Object>();
        ResultRequestFormat.apply(body, deployment, true);
        assertTrue(body.isEmpty());
    }
}
