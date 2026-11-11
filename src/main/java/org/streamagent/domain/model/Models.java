package org.streamagent.domain.model;

import reactor.core.publisher.*;

import java.util.List;

public interface Models {
    /**
     * No upstream or other external effects before a durable model reservation; custom adapters
     * must opt in.
     */
    default boolean replaySafeBeforeModelAdmission() {
        return false;
    }

    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Message(String role, String content, List<ToolCall> tool_calls, String tool_call_id) {
        public Message(String role, String content) {
            this(role, content, null, null);
        }
    }

    record FunctionCall(String name, String arguments) {}

    record ToolCall(String id, String type, FunctionCall function) {}

    record FunctionSpec(
            String name, String description, com.fasterxml.jackson.databind.JsonNode parameters) {}

    record ToolSpec(String type, FunctionSpec function) {}

    /** Text is incremental; tool calls are emitted only after a complete, validated turn. */
    record ChatChunk(String content, List<ToolCall> calls) {}

    default Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
        return chat(messages).map(text -> new ChatChunk(text, List.of()));
    }

    default Flux<ChatChunk> finalAnswer(List<Message> messages, List<ToolSpec> tools) {
        return chat(messages).map(text -> new ChatChunk(text, List.of()));
    }

    /** Side-effect-free request preflight; adapters with input ceilings override. */
    default boolean inputFits(List<Message> messages, List<ToolSpec> tools) {
        return true;
    }

    Flux<String> chat(List<Message> messages);

    Mono<String> transcribe(byte[] pcm16);

    /** PCM16 little-endian, mono, 24000 Hz. Empty in fake mode. */
    Flux<byte[]> synthesize(String text);

    /** Resolve media routing synchronously before reactive callbacks leave the execution scope. */
    default Models forSpeech(org.streamagent.domain.conversation.SpeechPolicy policy) {
        return this;
    }

    String mode();
}
