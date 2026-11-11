package org.streamagent.gateway.api;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;

import org.streamagent.domain.access.ApiProblem;

/**
 * Strict extension DTO decoding: never truncate fractional versions or silently ignore authority
 * fields.
 */
final class ConversationPayloads {
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(16)
                                                    .maxStringLength(16384)
                                                    .maxNumberLength(32)
                                                    .build())
                                    .build())
                    .enable(
                            DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    private ConversationPayloads() {}

    static <T> T decode(String raw, Class<T> type) {
        if (raw == null || raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536)
            throw new ApiProblem(400, "INVALID_CONVERSATION_PAYLOAD");
        try {
            var result = JSON.readValue(raw, type);
            if (result == null) throw new IllegalArgumentException();
            return result;
        } catch (Exception invalid) {
            throw new ApiProblem(400, "INVALID_CONVERSATION_PAYLOAD");
        }
    }
}
