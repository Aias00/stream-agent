package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.codec.ServerSentEvent;
import org.streamagent.domain.model.ModelSettings;

import java.util.List;
import java.util.Map;

/** Preserve the existing Chat Completions wire format for compatible gateways such as Magpie. */
final class OpenAiChatProtocol implements ChatProtocol {
    private final ModelSettings settings;

    OpenAiChatProtocol(ModelSettings settings) {
        this.settings = settings;
    }

    @Override
    public Prepared prepare(Map<String, Object> request, ObjectMapper mapper) {
        var headers =
                settings.getApiKey().isBlank()
                        ? Map.<String, String>of()
                        : Map.of("Authorization", "Bearer " + settings.getApiKey());
        return new Prepared(
                "/chat/completions",
                headers,
                mapper.valueToTree(request),
                new Decoder() {
                    private boolean done;

                    @Override
                    public List<JsonNode> accept(ServerSentEvent<String> frame) {
                        String data = frame.data();
                        if (data == null || data.isBlank()) return List.of();
                        if (terminalFrame(frame)) {
                            done = true;
                            return List.of();
                        }
                        try {
                            JsonNode node = mapper.readTree(data);
                            if (node == null || !node.isObject())
                                throw new IllegalStateException("invalid chat event");
                            return List.of(node);
                        } catch (java.io.IOException failure) {
                            // Do not include provider content in exceptions or operational logs.
                            throw new IllegalStateException("invalid chat event");
                        }
                    }

                    @Override
                    public List<JsonNode> finish() {
                        // Legacy Chat endpoints may use either [DONE] or finish_reason. The common
                        // validator still requires tool_calls for a tool turn and rejects
                        // truncation.
                        return List.of();
                    }

                    @Override
                    public boolean completed() {
                        return done;
                    }

                    @Override
                    public boolean terminalFrame(ServerSentEvent<String> frame) {
                        return "[DONE]".equals(frame.data());
                    }
                });
    }
}
