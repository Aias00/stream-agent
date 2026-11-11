package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.codec.ServerSentEvent;
import org.streamagent.domain.model.ModelSettings;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

class ConnectChatProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> REQUEST =
            Map.of(
                    "model",
                    "fixture-model",
                    "stream",
                    true,
                    "max_completion_tokens",
                    128,
                    "stream_options",
                    Map.of("include_usage", true),
                    "messages",
                    List.of(Map.of("role", "user", "content", "fixture")),
                    "tools",
                    List.of(
                            Map.of(
                                    "type",
                                    "function",
                                    "function",
                                    Map.of(
                                            "name",
                                            "lookup",
                                            "description",
                                            "fixture",
                                            "parameters",
                                            Map.of("type", "object", "properties", Map.of())))),
                    "tool_choice",
                    "auto",
                    "parallel_tool_calls",
                    false);

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void missingNativeTerminalNeverFlushesSyntheticSuccess(String protocol) {
        var decoder = decoder(protocol);
        if (protocol.equals("anthropic")) startClaude(decoder);
        decoder.accept(textFrame(protocol, "partial"));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void nativeTerminalPredicateIsPureAndCannotMarkAnUnacceptedFrameComplete(String protocol) {
        var decoder = decoder(protocol);
        if (protocol.equals("anthropic")) {
            startClaude(decoder);
            decoder.accept(event("content_block_stop", "\"index\":0"));
            decoder.accept(event("message_delta", "\"delta\":{\"stop_reason\":\"end_turn\"}"));
        }
        var terminal = terminal(protocol);
        assertTrue(decoder.terminalFrame(terminal));
        assertTrue(decoder.terminalFrame(terminal));
        assertThrows(IllegalStateException.class, decoder::finish);
        decoder.accept(terminal);
        assertTrue(
                decoder.finish().stream()
                        .anyMatch(
                                node ->
                                        node.path("choices")
                                                .path(0)
                                                .path("finish_reason")
                                                .asText()
                                                .equals("stop")));
        assertTrue(decoder.finish().isEmpty());
    }

    @Test
    void firstResponsesTextReturnsBothRoleAndTextInOrder() {
        var decoder = decoder("openai-responses");
        var output = decoder.accept(textFrame("openai-responses", "你好"));
        assertEquals(2, output.size());
        assertEquals(
                "assistant",
                output.get(0).path("choices").path(0).path("delta").path("role").asText());
        assertEquals(
                "你好", output.get(1).path("choices").path(0).path("delta").path("content").asText());
    }

    @Test
    void responsesToolsRetainArgumentsWithoutDuplicatingIdOrType() {
        var decoder = decoder("openai-responses");
        var turn = new ChatStreamValidator(true);
        feed(turn, decoder.accept(toolAdded()));
        feed(
                turn,
                decoder.accept(
                        event(
                                "response.function_call_arguments.delta",
                                "\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"{\\\"query\\\":\"")));
        feed(
                turn,
                decoder.accept(
                        event(
                                "response.function_call_arguments.delta",
                                "\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"\\\"value\\\"}\"")));
        feed(
                turn,
                decoder.accept(
                        event(
                                "response.function_call_arguments.done",
                                "\"item_id\":\"fc_1\",\"output_index\":1,\"arguments\":\"{\\\"query\\\":\\\"value\\\"}\"")));
        feed(turn, decoder.accept(completedTool("completed", "{\"query\":\"value\"}")));
        feed(turn, decoder.finish());
        var calls = turn.finish();
        assertEquals(1, calls.size());
        assertEquals("call_1", calls.getFirst().id());
        assertEquals("function", calls.getFirst().type());
        assertEquals("{\"query\":\"value\"}", calls.getFirst().function().arguments());
    }

    @Test
    void responsesRequiresToolCompletionAndMatchingDoneArguments() {
        var unfinished = decoder("openai-responses");
        unfinished.accept(toolAdded());
        assertThrows(
                IllegalStateException.class, () -> unfinished.accept(terminal("openai-responses")));
        var mismatched = decoder("openai-responses");
        mismatched.accept(toolAdded());
        mismatched.accept(
                event(
                        "response.function_call_arguments.delta",
                        "\"item_id\":\"fc_1\",\"delta\":\"{}\""));
        assertThrows(
                IllegalStateException.class,
                () ->
                        mismatched.accept(
                                event(
                                        "response.function_call_arguments.done",
                                        "\"item_id\":\"fc_1\",\"arguments\":\"{\\\"changed\\\":true}\"")));
    }

    @Test
    void terminalResponseCannotIntroduceAnUnstreamedFunctionCall() {
        var decoder = decoder("openai-responses");
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                event(
                                        "response.completed",
                                        "\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"lookup\",\"arguments\":\"{}\"}]}")));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void explicitFinalOutputCannotRemoveACompletedStreamedTool() {
        var decoder = completedResponsesTool();
        assertThrows(
                IllegalStateException.class, () -> decoder.accept(terminal("openai-responses")));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @ParameterizedTest
    @ValueSource(strings = {"in_progress", "incomplete", "failed"})
    void finalOutputToolMustActuallyBeCompleted(String status) {
        var decoder = completedResponsesTool();
        assertThrows(
                IllegalStateException.class, () -> decoder.accept(completedTool(status, "{}")));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void claudeEmptyObjectToolIsPreservedWhenNoArgumentsDeltaWasNecessary() {
        var decoder = decoder("anthropic");
        var turn = new ChatStreamValidator(true);
        feed(turn, decoder.accept(event("message_start", "\"message\":{\"content\":[]}")));
        feed(
                turn,
                decoder.accept(
                        event(
                                "content_block_start",
                                "\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\",\"name\":\"lookup\",\"input\":{}}")));
        feed(turn, decoder.accept(event("content_block_stop", "\"index\":0")));
        feed(
                turn,
                decoder.accept(event("message_delta", "\"delta\":{\"stop_reason\":\"tool_use\"}")));
        feed(turn, decoder.accept(terminal("anthropic")));
        feed(turn, decoder.finish());
        assertEquals("{}", turn.finish().getFirst().function().arguments());
    }

    @Test
    void claudeOpenBlockCannotBeCompletedByMessageStop() {
        var decoder = decoder("anthropic");
        startClaude(decoder);
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                event(
                                        "message_delta",
                                        "\"delta\":{\"stop_reason\":\"end_turn\"}")));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void absentUsageStaysAbsentInsteadOfBecomingActualZero(String protocol) {
        var decoder = decoder(protocol);
        var output = new ArrayList<JsonNode>();
        if (protocol.equals("anthropic")) startClaude(decoder);
        output.addAll(decoder.accept(textFrame(protocol, "text")));
        if (protocol.equals("anthropic")) {
            output.addAll(decoder.accept(event("content_block_stop", "\"index\":0")));
            output.addAll(
                    decoder.accept(
                            event("message_delta", "\"delta\":{\"stop_reason\":\"end_turn\"}")));
        }
        output.addAll(decoder.accept(terminal(protocol)));
        output.addAll(decoder.finish());
        assertTrue(output.stream().noneMatch(node -> node.has("usage")));
    }

    @Test
    void claudePartialUsageIsMergedAndPublishedBeforeTerminal() {
        var decoder = decoder("anthropic");
        var initial =
                decoder.accept(
                        event(
                                "message_start",
                                "\"message\":{\"content\":[],\"usage\":{\"input_tokens\":3,\"cache_read_input_tokens\":4,\"cache_creation_input_tokens\":5,\"output_tokens\":0}}"));
        assertEquals(12, initial.getLast().path("usage").path("prompt_tokens").asInt());
        assertEquals(0, initial.getLast().path("usage").path("completion_tokens").asInt());
        var last =
                decoder.accept(
                        event(
                                "message_delta",
                                "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":7}"));
        assertEquals(12, last.getLast().path("usage").path("prompt_tokens").asInt());
        assertEquals(7, last.getLast().path("usage").path("completion_tokens").asInt());
    }

    @Test
    void claudeUsageOnlyDeltasMayArriveBeforeAndAfterTheStopReason() {
        var decoder = decoder("anthropic");
        decoder.accept(
                event(
                        "message_start",
                        "\"message\":{\"content\":[],\"usage\":{\"input_tokens\":3,\"output_tokens\":0}}"));
        decoder.accept(
                event(
                        "content_block_start",
                        "\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}"));
        var early =
                decoder.accept(
                        event("message_delta", "\"delta\":{},\"usage\":{\"output_tokens\":2}"));
        assertEquals(2, early.getLast().path("usage").path("completion_tokens").asInt());
        decoder.accept(textFrame("anthropic", "answer"));
        decoder.accept(event("content_block_stop", "\"index\":0"));
        decoder.accept(
                event(
                        "message_delta",
                        "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":4}"));
        var late =
                decoder.accept(
                        event(
                                "message_delta",
                                "\"delta\":{\"stop_reason\":null},\"usage\":{\"output_tokens\":7}"));
        assertEquals(7, late.getLast().path("usage").path("completion_tokens").asInt());
        decoder.accept(terminal("anthropic"));
        assertEquals(
                "stop",
                decoder.finish().getFirst().path("choices").path(0).path("finish_reason").asText());
    }

    @Test
    void anEmptyErrorObjectStillIndicatesUpstreamFailure() {
        assertThrows(
                IllegalStateException.class,
                () -> decoder("gemini").accept(data("{\"error\":{}}")));
    }

    @Test
    void explicitZeroUsageIsDifferentFromMissingUsage() {
        var decoder = decoder("openai-responses");
        var output =
                decoder.accept(
                        event(
                                "response.completed",
                                "\"response\":{\"status\":\"completed\",\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}"));
        assertTrue(output.getLast().has("usage"));
        assertEquals(0, output.getLast().path("usage").path("prompt_tokens").asInt(-1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "incomplete"})
    void failedResponsesTerminalPreservesValidatedUsageWithoutFlushingTools(String status) {
        var decoder = completedResponsesTool();
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                event(
                                        "response." + status,
                                        "\"response\":{\"status\":\""
                                                + status
                                                + "\",\"usage\":{\"input_tokens\":11,\"output_tokens\":7}}")));
        assertEquals(11, decoder.usage().path("prompt_tokens").asInt());
        assertEquals(7, decoder.usage().path("completion_tokens").asInt());
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void claudeFailedStopReasonStillPublishesLatestCumulativeUsage() {
        var decoder = decoder("anthropic");
        decoder.accept(
                event(
                        "message_start",
                        "\"message\":{\"content\":[],\"usage\":{\"input_tokens\":11,\"output_tokens\":0}}"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                event(
                                        "message_delta",
                                        "\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":7}")));
        assertEquals(11, decoder.usage().path("prompt_tokens").asInt());
        assertEquals(7, decoder.usage().path("completion_tokens").asInt());
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void geminiFailedFinishIncludesNativeThoughtTokensInUsage() {
        var decoder = decoder("gemini");
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                data(
                                        "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}],"
                                            + "\"usageMetadata\":{\"promptTokenCount\":11,\"candidatesTokenCount\":4,\"thoughtsTokenCount\":3}}")));
        assertEquals(11, decoder.usage().path("prompt_tokens").asInt());
        assertEquals(7, decoder.usage().path("completion_tokens").asInt());
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void invalidUsageCannotReplaceAPreviouslyValidatedSnapshot() {
        var decoder = decoder("anthropic");
        decoder.accept(
                event(
                        "message_start",
                        "\"message\":{\"content\":[],\"usage\":{\"input_tokens\":11,\"output_tokens\":2}}"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                event(
                                        "message_delta",
                                        "\"delta\":{},\"usage\":{\"input_tokens\":12,\"output_tokens\":-1}")));
        assertEquals(11, decoder.usage().path("prompt_tokens").asInt());
        assertEquals(2, decoder.usage().path("completion_tokens").asInt());
    }

    @Test
    void aProviderExplicitZeroUpdateTakesPrecedenceOverEarlierUsage() {
        var decoder = decoder("anthropic");
        decoder.accept(
                event(
                        "message_start",
                        "\"message\":{\"content\":[],\"usage\":{\"input_tokens\":11,\"output_tokens\":2}}"));
        decoder.accept(event("message_delta", "\"delta\":{},\"usage\":{\"output_tokens\":0}"));
        assertEquals(0, decoder.usage().path("completion_tokens").asInt(-1));
    }

    @Test
    void overflowingUsageCannotCreateNegativeOrArtificialZeroActualTokens() {
        var decoder = decoder("gemini");
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder.accept(
                                data(
                                        "{\"usageMetadata\":{\"promptTokenCount\":11,"
                                            + "\"candidatesTokenCount\":9223372036854775807,\"thoughtsTokenCount\":1}}")));
        assertTrue(decoder.usage().isMissingNode());
    }

    @Test
    void converterBudgetCountsUtf8BytesBeforeParsingAndAggregating() {
        String body = "{\"type\":\"response.output_text.delta\",\"delta\":\"菜单菜单\"}";
        var settings = settings("openai-responses");
        settings.setMaxStreamBytes(body.getBytes(StandardCharsets.UTF_8).length - 1);
        var decoder = new ConnectChatProtocol(settings).prepare(REQUEST, JSON).decoder();
        assertThrows(IllegalStateException.class, () -> decoder.accept(data(body)));
        assertThrows(IllegalStateException.class, decoder::finish);
    }

    @Test
    void converterEventBudgetIncludesCommentsAndNoOutputEvents() {
        var settings = settings("anthropic");
        settings.setMaxStreamEvents(2);
        var decoder = new ConnectChatProtocol(settings).prepare(REQUEST, JSON).decoder();
        assertTrue(
                decoder.accept(ServerSentEvent.<String>builder().comment("heartbeat").build())
                        .isEmpty());
        assertTrue(decoder.accept(event("ping", "")).isEmpty());
        assertThrows(IllegalStateException.class, () -> decoder.accept(event("ping", "")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"private\"}",
                "{\"type\":\"response.refusal.delta\",\"delta\":\"refusal\"}",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"hosted\",\"type\":\"web_search_call\"}}",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"reason\",\"type\":\"reasoning\",\"encrypted_content\":\"private\"}}",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"custom\",\"type\":\"custom_tool_call\"}}"
            })
    void unsupportedResponsesContentFailsClosed(String event) {
        assertThrows(
                IllegalStateException.class, () -> decoder("openai-responses").accept(data(event)));
    }

    @Test
    void reasoningAndSignaturesCannotDisappearDuringClaudeOrGeminiConversion() {
        var claude = decoder("anthropic");
        claude.accept(event("message_start", "\"message\":{\"content\":[]}"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        claude.accept(
                                event(
                                        "content_block_start",
                                        "\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"private\"}")));
        var signature = decoder("anthropic");
        startClaude(signature);
        assertThrows(
                IllegalStateException.class,
                () ->
                        signature.accept(
                                event(
                                        "content_block_delta",
                                        "\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"opaque\"}")));
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder("gemini")
                                .accept(
                                        data(
                                                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"private\",\"thought\":true}]}}]}")));
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder("gemini")
                                .accept(
                                        data(
                                                "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"lookup\",\"args\":{}},\"thoughtSignature\":\"opaque\"}]}}]}")));
    }

    @Test
    void invalidSourceIndicesAndSeventeenthToolAreRejectedBeforeConverterStateGrowth() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder("openai-responses")
                                .accept(
                                        event(
                                                "response.output_item.added",
                                                "\"output_index\":999999,\"item\":{\"type\":\"message\",\"id\":\"msg_1\",\"content\":[]}")));
        assertThrows(
                IllegalStateException.class,
                () ->
                        decoder("gemini")
                                .accept(
                                        data(
                                                "{\"candidates\":[{\"index\":1,\"content\":{\"parts\":[]}}]}")));
        var gemini = decoder("gemini");
        for (int i = 0; i < 16; i++)
            gemini.accept(
                    data(
                            "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}]}}]}"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        gemini.accept(
                                data(
                                        "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}]}}]}")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"type\":\"response.output_text.delta\",\"delta\":\"first\",\"delta\":\"second\"}",
                "{\"type\":\"response.output_text.delta\",\"delta\":\"first\"} {}",
                "[]"
            })
    void malformedJsonIsRejectedBeforeConnectLeniency(String source) {
        assertThrows(
                IllegalStateException.class,
                () -> decoder("openai-responses").accept(data(source)));
    }

    @Test
    void separatePreparedRequestsHaveIndependentToolAndCompletionState() {
        var adapter = new ConnectChatProtocol(settings("anthropic"));
        var first = adapter.prepare(REQUEST, JSON).decoder();
        var second = adapter.prepare(REQUEST, JSON).decoder();
        startClaude(first);
        startClaude(second);
        assertEquals(
                "one",
                first.accept(textFrame("anthropic", "one"))
                        .getFirst()
                        .path("choices")
                        .path(0)
                        .path("delta")
                        .path("content")
                        .asText());
        assertEquals(
                "two",
                second.accept(textFrame("anthropic", "two"))
                        .getFirst()
                        .path("choices")
                        .path(0)
                        .path("delta")
                        .path("content")
                        .asText());
    }

    @Test
    void geminiModelIsEncodedAsOnePathSegmentAndCredentialsRemainHeadersOnly() {
        var settings = settings("gemini");
        settings.setChatModel("model/part?key=value");
        settings.setApiKey("fixture-secret");
        var prepared = new ConnectChatProtocol(settings).prepare(REQUEST, JSON);
        assertEquals(
                "/models/model%2Fpart%3Fkey=value:streamGenerateContent?alt=sse", prepared.path());
        assertEquals("fixture-secret", prepared.headers().get("x-goog-api-key"));
        assertFalse(prepared.path().contains("fixture-secret"));
        assertFalse(prepared.body().has("model"));
    }

    @Test
    void deepSeekProfileExplicitlyDisablesThinkingIncludingToolContinuationHistory() {
        var settings = settings("openai-chat");
        settings.setProviderProfile("deepseek-chat");
        var request = new java.util.LinkedHashMap<>(REQUEST);
        request.put(
                "messages",
                List.of(
                        Map.of("role", "user", "content", "fixture"),
                        Map.of(
                                "role",
                                "assistant",
                                "content",
                                "",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call_1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of("name", "lookup", "arguments", "{}")))),
                        Map.of("role", "tool", "tool_call_id", "call_1", "content", "{}")));
        var body = new ConnectChatProtocol(settings).prepare(request, JSON).body();
        assertEquals("disabled", body.path("thinking").path("type").asText());
        assertEquals("none", body.path("reasoning_effort").asText());
        assertEquals(128, body.path("max_tokens").asInt());
    }

    private static void feed(ChatStreamValidator turn, List<JsonNode> events) {
        for (JsonNode event : events) turn.accept(event.path("choices").path(0));
    }

    private static ModelSettings settings(String protocol) {
        var settings = new ModelSettings();
        settings.setProtocol(protocol);
        settings.setChatModel("fixture-model");
        return settings;
    }

    private static ChatProtocol.Decoder decoder(String protocol) {
        return new ConnectChatProtocol(settings(protocol)).prepare(REQUEST, JSON).decoder();
    }

    private static ServerSentEvent<String> data(String json) {
        return ServerSentEvent.builder(json).build();
    }

    private static ServerSentEvent<String> event(String type, String fields) {
        return ServerSentEvent.builder(
                        "{\"type\":\"" + type + "\"" + (fields.isEmpty() ? "" : "," + fields) + "}")
                .event(type)
                .build();
    }

    private static void startClaude(ChatProtocol.Decoder decoder) {
        decoder.accept(event("message_start", "\"message\":{\"content\":[]}"));
        decoder.accept(
                event(
                        "content_block_start",
                        "\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}"));
    }

    private static ServerSentEvent<String> toolAdded() {
        return event(
                "response.output_item.added",
                "\"output_index\":1,\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"lookup\",\"arguments\":\"\"}");
    }

    private static ChatProtocol.Decoder completedResponsesTool() {
        var decoder = decoder("openai-responses");
        decoder.accept(toolAdded());
        decoder.accept(
                event(
                        "response.function_call_arguments.delta",
                        "\"item_id\":\"fc_1\",\"delta\":\"{}\""));
        decoder.accept(
                event(
                        "response.function_call_arguments.done",
                        "\"item_id\":\"fc_1\",\"arguments\":\"{}\""));
        return decoder;
    }

    private static ServerSentEvent<String> completedTool(String status, String arguments) {
        var tool =
                JSON.createObjectNode()
                        .put("type", "function_call")
                        .put("id", "fc_1")
                        .put("call_id", "call_1")
                        .put("name", "lookup")
                        .put("arguments", arguments)
                        .put("status", status);
        var response = JSON.createObjectNode().put("status", "completed");
        response.putArray("output").add(tool);
        return event("response.completed", "\"response\":" + response);
    }

    private static ServerSentEvent<String> textFrame(String protocol, String text) {
        return switch (protocol) {
            case "openai-responses" ->
                    event("response.output_text.delta", "\"delta\":\"" + text + "\"");
            case "anthropic" ->
                    event(
                            "content_block_delta",
                            "\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\""
                                    + text
                                    + "\"}");
            case "gemini" ->
                    data(
                            "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\""
                                    + text
                                    + "\"}]}}]}");
            default -> throw new IllegalArgumentException(protocol);
        };
    }

    private static ServerSentEvent<String> terminal(String protocol) {
        return switch (protocol) {
            case "openai-responses" ->
                    event(
                            "response.completed",
                            "\"response\":{\"status\":\"completed\",\"output\":[]}");
            case "anthropic" -> event("message_stop", "");
            case "gemini" -> data("{\"candidates\":[{\"index\":0,\"finishReason\":\"STOP\"}]}");
            default -> throw new IllegalArgumentException(protocol);
        };
    }

    @Test
    void observationRequestsDoNotRegainOptionalOutputCapsDuringConversion() {
        for (String protocol : List.of("openai-responses", "gemini")) {
            var request = new java.util.LinkedHashMap<>(REQUEST);
            request.remove("max_completion_tokens");
            request.remove("max_tokens");
            var body = new ConnectChatProtocol(settings(protocol)).prepare(request, JSON).body();
            assertFalse(body.has("max_output_tokens"));
            assertFalse(body.has("max_tokens"));
            assertFalse(body.path("generationConfig").has("maxOutputTokens"));
        }
    }
}
