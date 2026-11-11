package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.*;

import org.streamagent.domain.access.ApiProblem;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Strict, bounded JSON at the new public and administrator execution boundaries. */
final class ExecutionApiJson {
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            com.fasterxml.jackson.core.JsonFactory.builder()
                                    .enable(
                                            com.fasterxml.jackson.core.StreamReadFeature
                                                    .STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            com.fasterxml.jackson.core.StreamReadConstraints
                                                    .builder()
                                                    .maxNestingDepth(24)
                                                    .maxStringLength(131072)
                                                    .maxNumberLength(128)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ExecutionApiJson() {}

    static JsonNode parse(String body, int maxBytes) {
        if (body == null || body.isBlank()) throw new ApiProblem(400, "INVALID_REQUEST");
        if (body.length() > maxBytes || body.getBytes(StandardCharsets.UTF_8).length > maxBytes)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            var value = JSON.readTree(body);
            if (value == null || !value.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    static void fields(JsonNode body, String... allowed) {
        var names = Set.of(allowed);
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!names.contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
    }

    static long revision(JsonNode body, String field) {
        var revision = body.path(field);
        if (!revision.isIntegralNumber()
                || !revision.canConvertToLong()
                || revision.longValue() < 0
                || revision.longValue() > 9007199254740991L)
            throw new ApiProblem(400, "INVALID_REQUEST");
        return revision.longValue();
    }

    static String requestHash(JsonNode body) {
        var hash = body.path("request_hash");
        if (!hash.isTextual() || !hash.textValue().matches("[a-f0-9]{64}"))
            throw new ApiProblem(400, "INVALID_REQUEST_HASH");
        return hash.textValue();
    }
}
