package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.worker.engine.PiRpcProtocol;

import java.util.List;
import java.util.Set;

class PiRpcProtocolTest {
    @Test
    void compactionMissingCountersAndInvalidCountersStayUnknown() throws Exception {
        var start = protocol.accept(json.readTree("{\"type\":\"compaction_start\"}"));
        assertInstanceOf(EngineEvent.ModelStarted.class, start.getFirst());
        var events =
                protocol.accept(
                        json.readTree(
                                "{\"type\":\"compaction_end\",\"result\":{\"usage\":{\"input\":-1,\"output\":\"4\",\"cacheRead\":0}}}"));
        var call = (EngineEvent.ModelCompleted) events.getFirst();
        assertNull(call.input());
        assertNull(call.output());
        assertEquals(0L, call.cacheRead());
        assertNull(call.cacheWrite());
        assertEquals("compaction", call.purpose());
    }

    final ObjectMapper json = new ObjectMapper();
    final PiRpcProtocol protocol = new PiRpcProtocol();

    void accept(String text) throws Exception {
        protocol.accept(json.readTree(text));
    }

    void started() throws Exception {
        accept(
                "{\"type\":\"response\",\"id\":\"prompt\",\"command\":\"prompt\",\"success\":true,\"data\":{\"disposition\":\"started\"}}");
    }

    @Test
    void onlySettledAndLatestSuccessfulAssistantCanComplete() throws Exception {
        started();
        accept(
                "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"stop\",\"content\":[{\"type\":\"text\",\"text\":\"old\"}]}}");
        assertTrue(protocol.accept(json.readTree("{\"type\":\"agent_end\"}")).isEmpty());
        accept(
                "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"error\",\"content\":[]}}");
        assertThrows(
                EngineEvent.Failure.class,
                () -> accept("{\"type\":\"agent_settled\",\"aborted\":false}"));
    }

    @Test
    void retriesMayRecoverButThinkingIsNeverEmitted() throws Exception {
        started();
        assertTrue(
                protocol.accept(
                                json.readTree(
                                        "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"thinking_delta\",\"delta\":\"secret\"}}"))
                        .isEmpty());
        accept(
                "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"error\",\"content\":[]}}");
        var result =
                protocol.accept(
                        json.readTree(
                                "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"stop\",\"content\":[{\"type\":\"text\",\"text\":\"final\"}]}}"));
        assertEquals("final", ((EngineEvent.AssistantCompleted) result.getLast()).text());
        assertEquals(
                new EngineEvent.Settled(false),
                protocol.accept(json.readTree("{\"type\":\"agent_settled\",\"aborted\":false}"))
                        .getFirst());
    }

    @Test
    void toolEventsAndUnacceptedPromptAreRejected() throws Exception {
        assertThrows(
                EngineEvent.Failure.class, () -> accept("{\"type\":\"tool_execution_start\"}"));
        assertThrows(
                EngineEvent.Failure.class,
                () ->
                        accept(
                                "{\"type\":\"response\",\"id\":\"prompt\",\"command\":\"prompt\",\"success\":true,\"data\":{\"disposition\":\"queued\"}}"));
        assertThrows(
                EngineEvent.Failure.class,
                () -> accept("{\"type\":\"agent_settled\",\"aborted\":false}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource_read", "mcp__streamagent__resource_read"})
    void exactTaskGrantAcceptsCanonicalAndStreamAgentMcpNames(String name) {
        var protocol = new PiRpcProtocol(Set.of("resource_read"));
        assertEquals(2, protocol.accept(assistantToolCall(name)).size());
        assertTrue(protocol.accept(json.createObjectNode().put("type", "tool_execution_start")
                .put("toolName", name)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "bash", "read", "edit", "mcp__streamagent__bash", "resource_search",
        "mcp__streamagent__resource_search", "mcp__other__resource_read",
        "mcp__streamagent__mcp__streamagent__resource_read", "Resource_read", "resource_read "
    })
    void stillRejectsUngrantableOrInexactNamesAtBothRpcBoundaries(String name) {
        var protocol = new PiRpcProtocol(Set.of("resource_read"));
        assertEquals(EngineEvent.Code.PROTOCOL, assertThrows(EngineEvent.Failure.class,
                () -> protocol.accept(assistantToolCall(name))).code());
        assertEquals(EngineEvent.Code.PROTOCOL, assertThrows(EngineEvent.Failure.class,
                () -> protocol.accept(json.createObjectNode().put("type", "tool_execution_start")
                        .put("toolName", name))).code());
    }

    private com.fasterxml.jackson.databind.JsonNode assistantToolCall(String name) {
        var record = json.createObjectNode().put("type", "message_end");
        record.putObject("message").put("role", "assistant").put("stopReason", "toolUse")
                .putArray("content").addObject().put("type", "toolCall").put("name", name);
        return record;
    }

    @Test
    void modelErrorWaitsForSettlementAndReportsOnlyObservedUsage() throws Exception {
        started();
        var start = protocol.accept(json.readTree("""
                {"type":"message_start","message":{"role":"assistant"}}
                """));
        var events = protocol.accept(json.readTree("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"error",
                 "content":[{"type":"text","text":"partial must not become an answer"}],
                 "errorMessage":"synthetic 429 text is not a trusted status",
                 "usage":{"input":null,"output":-1,"cacheRead":0,"cacheWrite":"7"}}}
                """));
        assertEquals(1, events.size(), "errored content is never authoritative output");
        var call = assertInstanceOf(EngineEvent.ModelCompleted.class, events.getFirst());
        assertEquals(((EngineEvent.ModelStarted) start.getFirst()).attempt(), call.attempt());
        assertNull(call.input());
        assertNull(call.output());
        assertEquals(0L, call.cacheRead());
        assertNull(call.cacheWrite());
        assertTrue(protocol.accept(json.readTree("{\"type\":\"agent_end\"}")).isEmpty());
        assertEquals(EngineEvent.Code.PROTOCOL, assertThrows(EngineEvent.Failure.class,
                () -> accept("{\"type\":\"agent_settled\",\"aborted\":false}")).code());
    }

    @Test
    void errorRetryMayRecoverWithDistinctAttemptsAndOneFinalAnswer() throws Exception {
        started();
        var failed = protocol.accept(json.readTree("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"error","content":[]}}
                """));
        assertTrue(protocol.accept(json.readTree("{\"type\":\"auto_retry_start\",\"attempt\":1}")).isEmpty());
        var recovered = protocol.accept(json.readTree("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"stop",
                 "content":[{"type":"text","text":"recovered"}],"usage":{"input":12,"output":3}}}
                """));
        assertEquals(1, ((EngineEvent.ModelStarted) failed.getFirst()).attempt());
        assertEquals(2, ((EngineEvent.ModelStarted) recovered.getFirst()).attempt());
        assertEquals(12L, ((EngineEvent.ModelCompleted) recovered.get(1)).input());
        assertEquals(new EngineEvent.AssistantCompleted("recovered"), recovered.getLast());
        assertEquals(List.of(new EngineEvent.Settled(false)),
                protocol.accept(json.readTree("{\"type\":\"agent_settled\",\"aborted\":false}")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"length", "toolUse", "unknown", ""})
    void otherStopReasonsNeverBecomeSuccessfulAnswers(String reason) throws Exception {
        started();
        var message = json.createObjectNode();
        message.put("type", "message_end");
        message.putObject("message").put("role", "assistant").put("stopReason", reason)
                .putArray("content").addObject().put("type", "text").put("text", "partial");
        assertTrue(protocol.accept(message).stream().noneMatch(EngineEvent.AssistantCompleted.class::isInstance));
        assertThrows(EngineEvent.Failure.class,
                () -> accept("{\"type\":\"agent_settled\",\"aborted\":false}"));
    }

    @Test
    void malformedErrorRecordAndNonBooleanSettlementRemainProtocolFailures() throws Exception {
        started();
        assertThrows(EngineEvent.Failure.class, () -> accept("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"error","content":null}}
                """));
        assertThrows(EngineEvent.Failure.class,
                () -> accept("{\"type\":\"agent_settled\",\"aborted\":\"false\"}"));
    }

    @Test
    void abortAfterModelErrorStaysCancellationRatherThanSuccessfulResult() throws Exception {
        started();
        accept("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"error","content":[]}}
                """
        );
        assertEquals(List.of(new EngineEvent.Settled(true)),
                protocol.accept(json.readTree("{\"type\":\"agent_settled\",\"aborted\":true}")));
    }
}
