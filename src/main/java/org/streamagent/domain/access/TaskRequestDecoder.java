package org.streamagent.domain.access;

import java.util.*;
import com.fasterxml.jackson.databind.*;
import org.streamagent.domain.access.ApiTasks.Request;

/** Pure bounded wire-request validation. Protocol permission remains at the ApiTasks boundary. */
final class TaskRequestDecoder {
    private final ObjectMapper json;
    private final Set<String> allowedFeatures;
    TaskRequestDecoder(ObjectMapper json, Set<String> allowedFeatures) {
        this.json=json; this.allowedFeatures=Set.copyOf(allowedFeatures);
    }
    Request decode(JsonNode body, int protocol) {
        if (body == null || !body.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        var allowed =
                new HashSet<>(
                        Set.of(
                                "capability_id",
                                "capability_version",
                                "input",
                                "business_reference",
                                "context_refs"));
        if (protocol == 2)
            allowed.addAll(Set.of("required_features", "accepts_interactions", "deadline_seconds"));
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
        if (!body.path("capability_id").isTextual()
                || !body.path("capability_version").isTextual()
                || !body.path("input").isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        JsonNode reference =
                body.has("business_reference")
                        ? body.get("business_reference")
                        : json.createObjectNode();
        if (!reference.isObject()
                || reference.size() > 8
                || reference.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 1024) throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
        reference
                .fields()
                .forEachRemaining(
                        entry -> {
                            if (!entry.getKey().matches("[a-zA-Z0-9_.-]{1,64}")
                                    || !entry.getValue().isTextual()
                                    || entry.getValue().asText().length() > 256)
                                throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
                        });
        Set<String> features = Set.of();
        Integer deadline = null;
        if (protocol == 2) {
            features = strings(body, "required_features");
            if (!allowedFeatures.containsAll(features))
                throw new ApiProblem(422, "FEATURE_UNSUPPORTED");
            if (!strings(body, "accepts_interactions").isEmpty())
                throw new ApiProblem(422, "INTERACTION_UNSUPPORTED");
            if (body.has("deadline_seconds")) {
                var value = body.get("deadline_seconds");
                if (!value.isIntegralNumber()
                        || !value.canConvertToInt()
                        || value.intValue() < 1
                        || value.intValue() > 3600) throw new ApiProblem(400, "INVALID_REQUEST");
                deadline = value.intValue();
            }
        }
        return new Request(
                body.path("capability_id").asText(),
                body.path("capability_version").asText(),
                body.get("input"),
                reference,
                features,
                deadline,
                ContextResources.parseRefs(body));
    }

    private Set<String> strings(JsonNode body, String field) {
        if (!body.has(field)) return Set.of();
        var values = body.get(field);
        if (!values.isArray() || values.size() > 16) throw new ApiProblem(400, "INVALID_REQUEST");
        var result = new HashSet<String>();
        for (var value : values)
            if (!value.isTextual() || value.asText().length() > 64 || !result.add(value.asText()))
                throw new ApiProblem(400, "INVALID_REQUEST");
        return result;
    }

    JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = json.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(value.get(name)));
            return result;
        }
        if (value.isArray()) {
            var result = json.createArrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value;
    }

}
