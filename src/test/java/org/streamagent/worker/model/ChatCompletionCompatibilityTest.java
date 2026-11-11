package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.FailureDiagnostics;

class ChatCompletionCompatibilityTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void identicalEmptyTerminalEchoIsCompatible() throws Exception {
        var turn = new ChatStreamValidator(false);
        assertEquals(
                "hello",
                turn.accept(
                        json.readTree(
                                "{\"delta\":{\"content\":\"hello\"},\"finish_reason\":\"stop\"}")));
        assertEquals(
                "",
                turn.accept(
                        json.readTree(
                                "{\"delta\":{\"tool_calls\":[]},\"finish_reason\":\"stop\"}")));
        assertEquals("", turn.accept(json.createObjectNode().missingNode()));
        assertTrue(turn.finish().isEmpty());
    }

    @Test
    void conflictingOrUnsupportedTerminationHasSafeRetryClassification() throws Exception {
        var turn = new ChatStreamValidator(true);
        turn.accept(json.readTree("{\"delta\":{},\"finish_reason\":\"stop\"}"));
        var conflict =
                assertThrows(
                        ModelProtocolViolation.class,
                        () ->
                                turn.accept(
                                        json.readTree(
                                                "{\"delta\":{},\"finish_reason\":\"tool_calls\"}")));
        assertEquals("CONFLICTING_FINISH_REASON", conflict.reason());
        assertTrue(ModelRecovery.retryable(conflict));
        var unsupported =
                assertThrows(
                        ModelProtocolViolation.class,
                        () ->
                                new ChatStreamValidator(false)
                                        .accept(
                                                json.readTree(
                                                        "{\"finish_reason\":\"private-provider-value\"}")));
        assertEquals(
                "UNSUPPORTED_FINISH_REASON",
                FailureDiagnostics.describe(unsupported).get("error.protocol_reason"));
        assertFalse(unsupported.toString().contains("private"));
    }

    @Test
    void terminalEchoNeverAllowsMoreTextOrTools() throws Exception {
        for (String delta : new String[] {"{\"content\":\"late\"}", "{\"tool_calls\":[{}]}"}) {
            var turn = new ChatStreamValidator(true);
            turn.accept(json.readTree("{\"finish_reason\":\"stop\"}"));
            var failure =
                    assertThrows(
                            ModelProtocolViolation.class,
                            () ->
                                    turn.accept(
                                            json.readTree(
                                                    "{\"delta\":"
                                                            + delta
                                                            + ",\"finish_reason\":\"stop\"}")));
            assertEquals("DELTA_AFTER_COMPLETION", failure.reason());
        }
    }

    @Test
    void missingCompletionAndMissingToolResultRemainFailures() throws Exception {
        assertEquals(
                "MISSING_TURN_COMPLETION",
                assertThrows(
                                ModelProtocolViolation.class,
                                () -> new ChatStreamValidator(false).finish())
                        .reason());
        var turn = new ChatStreamValidator(true);
        turn.accept(json.readTree("{\"finish_reason\":\"tool_calls\"}"));
        assertEquals(
                "INCOMPLETE_TOOL_TURN",
                assertThrows(ModelProtocolViolation.class, turn::finish).reason());
    }
}
