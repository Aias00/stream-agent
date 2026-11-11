package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.ModelFailure;
import org.streamagent.infrastructure.observability.FailureDiagnostics;

import java.util.List;

class ModelFailureTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void streamTimeoutsRemainTimeoutExceptionsAndExposeFiniteRecoveryCodes() {
        for (boolean first : List.of(true, false)) {
            var timeout = new org.streamagent.domain.model.ModelStreamTimeout(first);
            assertInstanceOf(java.util.concurrent.TimeoutException.class, timeout);
            var wrapped = new IllegalStateException("not exported", timeout);
            String expected = first ? "MODEL_FIRST_RESPONSE_TIMEOUT" : "MODEL_IDLE_TIMEOUT";
            assertEquals(expected, ModelFailure.find(wrapped).code());
            assertEquals(expected, FailureDiagnostics.describe(wrapped).get("error.model_code"));
        }
    }

    @Test
    void upstreamCodesAreFiniteAndNeverRetainMessages() throws Exception {
        var failure =
                ModelFailure.upstream(
                        json.readTree(
                                "{\"type\":\"rate_limit_error\",\"message\":\"private prompt and"
                                        + " secret\"}"));
        assertEquals("MODEL_RATE_LIMITED", failure.code());
        assertFalse(failure.toString().contains("private"));
        assertEquals("MODEL_UPSTREAM_ERROR", ModelFailure.upstream(json.readTree("{} ")).code());
        assertEquals(
                "MODEL_UPSTREAM_ERROR",
                ModelFailure.upstream(json.readTree("{\"code\":\"private secret\"}")).code());
        var wrapped = new IllegalStateException("secret", ModelFailure.http(503));
        var detail = FailureDiagnostics.describe(wrapped);
        assertEquals("MODEL_UPSTREAM_UNAVAILABLE", detail.get("error.model_code"));
        assertEquals("503", detail.get("error.http_status"));
        assertFalse(detail.toString().contains("secret"));
        assertEquals(ModelFailure.find(wrapped).code(), detail.get("error.model_code"));
    }

    @Test
    void completeLongTextIsNotRejectedByTheFormerSixteenThousandCharacterCap() throws Exception {
        var turn = new ChatStreamValidator(false);
        String text = "x".repeat(20000);
        assertEquals(
                text,
                turn.accept(
                        json.createObjectNode()
                                .set("delta", json.createObjectNode().put("content", text))));
        turn.accept(json.readTree("{\"delta\":{},\"finish_reason\":\"stop\"}"));
        assertTrue(turn.finish().isEmpty());
    }

    @Test
    void truncatedOutputRemainsFailedAndIsNotAcceptedAsSuccess() throws Exception {
        var turn = new ChatStreamValidator(false);
        turn.accept(json.readTree("{\"delta\":{\"content\":\"partial\"}}"));
        var failure =
                assertThrows(
                        ModelFailure.class,
                        () ->
                                turn.accept(
                                        json.readTree(
                                                "{\"delta\":{},\"finish_reason\":\"length\"}")));
        assertEquals("MODEL_OUTPUT_LIMIT", failure.code());
        assertThrows(IllegalStateException.class, turn::finish);
        assertEquals("MODEL_AUTH_REJECTED", ModelFailure.http(401).code());
        assertEquals("MODEL_REQUEST_REJECTED", ModelFailure.http(400).code());
        assertEquals("MODEL_RATE_LIMITED", ModelFailure.http(429).code());
    }
}
