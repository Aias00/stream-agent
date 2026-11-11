package org.streamagent.gateway.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.access.ApiProblem;

import java.nio.charset.StandardCharsets;

/** Strict, bounded acknowledgement input shared by both application protocol versions. */
final class ApiEventAcknowledgement {
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(4)
                                                    .maxStringLength(256)
                                                    .maxNumberLength(32)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ApiEventAcknowledgement() {}

    static String eventId(String raw) {
        if (raw == null || raw.isBlank()) throw new ApiProblem(400, "INVALID_EVENT_ACK");
        if (raw.length() > 1024 || raw.getBytes(StandardCharsets.UTF_8).length > 1024)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            var body = JSON.readTree(raw);
            if (body == null
                    || !body.isObject()
                    || body.size() != 1
                    || !body.path("event_id").isTextual())
                throw new ApiProblem(400, "INVALID_EVENT_ACK");
            return body.path("event_id").textValue();
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_EVENT_ACK");
        }
    }
}
