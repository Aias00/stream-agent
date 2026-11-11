package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * The planner exchanges bounded data, never executable plans, capability references or authority.
 */
public final class DynamicProtocol {
    private DynamicProtocol() {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode INPUT = inputDefinition(), DECISION = decisionDefinition();

    public static JsonNode inputSchema() {
        return INPUT.deepCopy();
    }

    public static JsonNode decisionSchema() {
        return DECISION.deepCopy();
    }

    private static Map<String, Object> object(Map<String, Object> properties, String... required) {
        return Map.of(
                "type",
                "object",
                "properties",
                properties,
                "required",
                List.of(required),
                "additionalProperties",
                false);
    }

    private static Map<String, Object> text(int maximum) {
        return Map.of("type", "string", "maxLength", maximum);
    }

    private static Map<String, Object> integer(int minimum, int maximum) {
        return Map.of("type", "integer", "minimum", minimum, "maximum", maximum);
    }

    private static JsonNode inputDefinition() {
        var member =
                object(
                        Map.of(
                                "name",
                                Map.of("type", "string", "pattern", "^[a-z][a-z0-9_-]{0,31}$"),
                                "description",
                                text(256),
                                "input_schema",
                                Map.of("type", "object"),
                                "max_tokens",
                                integer(1, 10000000)),
                        "name",
                        "description",
                        "input_schema",
                        "max_tokens");
        var observation =
                object(
                        Map.of("step", text(32), "member", text(32), "result", Map.of()),
                        "step",
                        "member",
                        "result");
        var properties = new LinkedHashMap<String, Object>();
        properties.put("input", Map.of("type", "object"));
        properties.put("result_schema", Map.of("type", "object"));
        properties.put(
                "members", Map.of("type", "array", "minItems", 1, "maxItems", 8, "items", member));
        properties.put(
                "observations", Map.of("type", "array", "maxItems", 32, "items", observation));
        properties.put("round", integer(1, 8));
        properties.put("max_rounds", integer(1, 8));
        properties.put("remaining_steps", integer(0, 32));
        properties.put("remaining_tokens", integer(0, 10000000));
        properties.put("max_parallel", integer(1, 4));
        return JSON.valueToTree(object(properties, properties.keySet().toArray(String[]::new)));
    }

    private static JsonNode decisionDefinition() {
        var call =
                object(
                        Map.of(
                                "member",
                                Map.of("type", "string", "pattern", "^[a-z][a-z0-9_-]{0,31}$"),
                                "input",
                                Map.of("type", "object")),
                        "member",
                        "input");
        var delegate =
                object(
                        Map.of(
                                "action",
                                Map.of("const", "delegate"),
                                "calls",
                                Map.of(
                                        "type",
                                        "array",
                                        "minItems",
                                        1,
                                        "maxItems",
                                        4,
                                        "items",
                                        call)),
                        "action",
                        "calls");
        var finish =
                object(
                        Map.of(
                                "action",
                                Map.of("const", "finish"),
                                "result",
                                Map.of("type", "object")),
                        "action",
                        "result");
        return JSON.valueToTree(Map.of("type", "object", "oneOf", List.of(delegate, finish)));
    }

    public record Call(String member, JsonNode input) {
        public Call {
            input = input.deepCopy();
        }

        @Override
        public JsonNode input() {
            return input.deepCopy();
        }
    }

    public record Decision(String action, List<Call> calls, JsonNode result) {
        public Decision {
            calls = List.copyOf(calls);
            result = result == null ? null : result.deepCopy();
        }

        @Override
        public JsonNode result() {
            return result == null ? null : result.deepCopy();
        }
    }

    static Decision decision(JsonNode value, int maxParallel) {
        try {
            var parsed = new BoundedJsonSchema(DECISION).parse(value.toString(), 65536);
            if (parsed.path("action").asText().equals("finish"))
                return new Decision("finish", List.of(), parsed.get("result"));
            var calls = new ArrayList<Call>();
            if (parsed.path("calls").size() > maxParallel) throw new IllegalArgumentException();
            for (var call : parsed.path("calls")) {
                var input = BoundedJsonSchema.parseObject(call.path("input").toString(), 16000);
                if (input.toString().length() > 4000) throw new IllegalArgumentException();
                calls.add(new Call(call.path("member").asText(), input));
            }
            return new Decision("delegate", calls, null);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ApiProblem(422, "MULTI_AGENT_DECISION_INVALID");
        }
    }

    /** Shared with publication validation; runtime checks after each result projection too. */
    public static void requireContextBudget(JsonNode input) {
        if (input == null) throw new ApiProblem(422, "MULTI_AGENT_CONTEXT_TOO_LARGE");
        String encoded = input.toString();
        if (encoded.length() > 4000 || encoded.getBytes(StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(422, "MULTI_AGENT_CONTEXT_TOO_LARGE");
    }

    static JsonNode input(JsonNode value) {
        requireContextBudget(value);
        try {
            return new BoundedJsonSchema(INPUT).parse(value.toString(), 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "MULTI_AGENT_INPUT_INVALID");
        }
    }
}
