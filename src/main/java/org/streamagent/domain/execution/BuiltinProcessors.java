package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.function.Supplier;

/** Bounded rules that can be configured per Agent without rebuilding the host. */
final class BuiltinProcessors {
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS)
                    .enable(
                            com.fasterxml.jackson.core.JsonParser.Feature
                                    .STRICT_DUPLICATE_DETECTION);

    static List<LifecycleProcessor> all() {
        return List.of(
                new StaticContext(), new OutputLimit(), new DenyTools(), new RequiredFields());
    }

    private static void fields(JsonNode config, String... names) {
        var allowed = Set.of(names);
        config.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name))
                                throw new IllegalArgumentException("unknown processor option");
                        });
    }

    private static List<String> strings(JsonNode config, String field, int max) {
        var array = config.get(field);
        if (array == null || !array.isArray() || array.isEmpty() || array.size() > max)
            throw new IllegalArgumentException("bounded processor list required");
        var values = new ArrayList<String>();
        for (var value : array) {
            if (!value.isTextual() || !value.textValue().matches("[A-Za-z0-9_.-]{1,64}"))
                throw new IllegalArgumentException("invalid processor list value");
            values.add(value.textValue());
        }
        if (new HashSet<>(values).size() != values.size())
            throw new IllegalArgumentException("duplicate processor list value");
        return List.copyOf(values);
    }

    private static final class StaticContext implements LifecycleProcessor.ContextContributor {
        public Descriptor descriptor() {
            return new Descriptor("context.static", "1", ProcessorPlan.Kind.CONTEXT);
        }

        public String description() {
            return "Add bounded, untrusted reference text to the execution context.";
        }

        public JsonNode configSchema() {
            return objectSchema(
                    "text",
                    Map.of("type", "string", "minLength", 1, "maxLength", 4000, "pattern", "\\S"));
        }

        public void validate(JsonNode config) {
            fields(config, "text");
            if (!config.path("text").isTextual()
                    || config.path("text").textValue().isBlank()
                    || TextTerms.characters(config.path("text").textValue()) > 4000)
                throw new IllegalArgumentException("bounded context text required");
        }

        public List<String> contribute(ExecutionContext context, JsonNode config) {
            return List.of(config.path("text").textValue());
        }
    }

    private static final class OutputLimit implements LifecycleProcessor.ModelWrapper {
        public Descriptor descriptor() {
            return new Descriptor("model.output-limit", "1", ProcessorPlan.Kind.MODEL);
        }

        public String description() {
            return "Reject a model turn when its streamed text exceeds the configured character"
                    + " limit.";
        }

        public JsonNode configSchema() {
            return objectSchema(
                    "max_characters", Map.of("type", "integer", "minimum", 1, "maximum", 16000));
        }

        public void validate(JsonNode config) {
            fields(config, "max_characters");
            var limit = config.path("max_characters");
            if (!limit.isIntegralNumber()
                    || !limit.canConvertToInt()
                    || limit.intValue() < 1
                    || limit.intValue() > 16000)
                throw new IllegalArgumentException("invalid model output limit");
        }

        public void validatePublication(JsonNode config, ProcessorPublication publication) {
            if (config.path("max_characters").intValue() < 2)
                throw new IllegalArgumentException(
                        "model output limit cannot contain an object result");
        }

        public Flux<Models.ChatChunk> wrap(
                ExecutionContext context, JsonNode config, Supplier<Flux<Models.ChatChunk>> next) {
            int limit = config.path("max_characters").intValue();
            return Flux.defer(
                    () -> {
                        var count = new long[1];
                        return next.get()
                                .handle(
                                        (chunk, sink) -> {
                                            count[0] += TextTerms.characters(chunk.content());
                                            if (count[0] > limit)
                                                sink.error(
                                                        new ExecutionProcessors.Rejected(
                                                                "processor_model_output_limit"));
                                            else sink.next(chunk);
                                        });
                    });
        }
    }

    private static final class DenyTools implements LifecycleProcessor.ToolPolicy {
        public Descriptor descriptor() {
            return new Descriptor("tool.deny", "1", ProcessorPlan.Kind.TOOL_POLICY);
        }

        public String description() {
            return "Deny named tools, including access to previously cached tool results.";
        }

        public JsonNode configSchema() {
            return objectSchema("tools", namesSchema(64));
        }

        public void validate(JsonNode config) {
            fields(config, "tools");
            strings(config, "tools", 64);
        }

        public void beforeTool(
                ExecutionContext context, JsonNode config, String tool, boolean writes) {
            if (strings(config, "tools", 64).contains(tool))
                throw new ExecutionProcessors.Rejected("processor_tool_denied");
        }
    }

    private static final class RequiredFields implements LifecycleProcessor.ResultAcceptance {
        public Descriptor descriptor() {
            return new Descriptor("result.required-fields", "1", ProcessorPlan.Kind.RESULT);
        }

        public String description() {
            return "Require a JSON object result with the listed non-null fields.";
        }

        public JsonNode configSchema() {
            return objectSchema("fields", namesSchema(32));
        }

        public void validate(JsonNode config) {
            fields(config, "fields");
            strings(config, "fields", 32);
        }

        public void validatePublication(JsonNode config, ProcessorPublication publication) {
            for (var field : strings(config, "fields", 32))
                if (publication.forbidsNonNullResultField(field))
                    throw new IllegalArgumentException(
                            "required processor field is forbidden by the result schema");
        }

        public void accept(ExecutionContext context, JsonNode config, String result) {
            JsonNode value;
            try {
                value = JSON.readTree(result);
            } catch (Exception invalid) {
                throw new ExecutionProcessors.Rejected("processor_result_rejected");
            }
            if (value == null
                    || !value.isObject()
                    || strings(config, "fields", 32).stream()
                            .anyMatch(field -> !value.hasNonNull(field)))
                throw new ExecutionProcessors.Rejected("processor_result_rejected");
        }
    }

    private static JsonNode objectSchema(String field, Map<String, Object> property) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(field, property),
                        "required",
                        List.of(field),
                        "additionalProperties",
                        false));
    }

    private static Map<String, Object> namesSchema(int maximum) {
        return Map.of(
                "type",
                "array",
                "minItems",
                1,
                "maxItems",
                maximum,
                "uniqueItems",
                true,
                "items",
                Map.of(
                        "type",
                        "string",
                        "minLength",
                        1,
                        "maxLength",
                        64,
                        "pattern",
                        "^[A-Za-z0-9_.-]{1,64}$"));
    }
}
