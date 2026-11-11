package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

/**
 * Optional result-only veto for a published, fixed set of independently identified output items.
 */
@Component
public final class ItemResultsAcceptance implements LifecycleProcessor.ResultAcceptance {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OPTIONS = Set.of("expected_ids", "require_all_success");
    private static final Set<String> ITEM_FIELDS = Set.of("item_id", "status", "result", "error");
    private static final JsonNode SCHEMA =
            JSON.valueToTree(
                    Map.of(
                            "type",
                            "object",
                            "additionalProperties",
                            false,
                            "required",
                            List.of("expected_ids"),
                            "properties",
                            Map.of(
                                    "expected_ids",
                                    Map.of(
                                            "type",
                                            "array",
                                            "minItems",
                                            1,
                                            "maxItems",
                                            128,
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
                                                    "^[A-Za-z0-9_.-]{1,64}$")),
                                    "require_all_success",
                                    Map.of("type", "boolean", "default", false))));

    public Descriptor descriptor() {
        return new Descriptor("result.items", "1", ProcessorPlan.Kind.RESULT);
    }

    public String description() {
        return "Require exactly the configured item IDs, unique SUCCESS/FAILED statuses and"
                + " consistent result/error fields. Never retries an item.";
    }

    public JsonNode configSchema() {
        return SCHEMA.deepCopy();
    }

    public void validate(JsonNode config) {
        expected(config);
    }

    private static Set<String> expected(JsonNode config) {
        if (config == null || !config.isObject() || config.toString().length() > 8192)
            throw new IllegalArgumentException("bounded item acceptance config required");
        config.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!OPTIONS.contains(name))
                                throw new IllegalArgumentException(
                                        "unknown item acceptance option");
                        });
        if (config.has("require_all_success") && !config.path("require_all_success").isBoolean())
            throw new IllegalArgumentException("boolean item acceptance option required");
        var values = config.path("expected_ids");
        if (!values.isArray() || values.isEmpty() || values.size() > 128)
            throw new IllegalArgumentException("1 to 128 expected item IDs required");
        var result = new HashSet<String>();
        for (var value : values)
            if (!value.isTextual()
                    || !value.textValue().matches("[A-Za-z0-9_.-]{1,64}")
                    || !result.add(value.textValue()))
                throw new IllegalArgumentException("invalid or duplicate expected item ID");
        return result;
    }

    public void validatePublication(JsonNode config, ProcessorPublication publication) {
        int count = expected(config).size();
        if (publication.forbidsNonNullResultField("items"))
            throw new IllegalArgumentException("item result is forbidden by the result schema");
        var array = publication.resultSchema().path("properties").path("items");
        var type = array.get("type");
        if (type != null
                && (type.isTextual() && !type.textValue().equals("array")
                        || type.isArray() && !containsArray(type)))
            throw new IllegalArgumentException("items must permit an array result");
        var expectedCount = java.math.BigInteger.valueOf(count);
        if (array.path("minItems").isIntegralNumber()
                        && array.path("minItems").bigIntegerValue().compareTo(expectedCount) > 0
                || array.path("maxItems").isIntegralNumber()
                        && array.path("maxItems").bigIntegerValue().compareTo(expectedCount) < 0)
            throw new IllegalArgumentException("expected item count contradicts the result schema");
    }

    private static boolean containsArray(JsonNode types) {
        for (var type : types) if (type.asText().equals("array")) return true;
        return false;
    }

    public void accept(ExecutionContext context, JsonNode config, String result) {
        context.checkActive();
        var missing = expected(config);
        JsonNode value;
        try {
            value = BoundedJsonSchema.parseObject(result, 256 * 1024);
        } catch (IllegalArgumentException invalid) {
            throw rejected();
        }
        var items = value.path("items");
        if (!items.isArray() || items.size() != missing.size()) throw rejected();
        boolean requireAll = config.path("require_all_success").asBoolean(false);
        for (var item : items) {
            context.remainingNanos();
            if (!item.isObject()
                    || !item.path("item_id").isTextual()
                    || !missing.remove(item.path("item_id").textValue())) throw rejected();
            item.fieldNames()
                    .forEachRemaining(
                            name -> {
                                if (!ITEM_FIELDS.contains(name)) throw rejected();
                            });
            if (!item.path("status").isTextual()) throw rejected();
            switch (item.path("status").textValue()) {
                case "SUCCESS" -> {
                    if (!item.path("result").isObject() || item.hasNonNull("error"))
                        throw rejected();
                }
                case "FAILED" -> {
                    if (requireAll
                            || item.hasNonNull("result")
                            || !item.path("error").isTextual()
                            || item.path("error").textValue().isBlank()
                            || item.path("error")
                                            .textValue()
                                            .codePointCount(
                                                    0, item.path("error").textValue().length())
                                    > 512) throw rejected();
                }
                default -> throw rejected();
            }
        }
        if (!missing.isEmpty()) throw rejected();
    }

    private static ExecutionProcessors.Rejected rejected() {
        return new ExecutionProcessors.Rejected("processor_result_items_rejected");
    }
}
