package org.streamagent.infrastructure.output;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.proto.ServerEvent;

import java.util.*;

public final class EventJson {
    private EventJson() {}

    public static Map<String, Object> fields(ServerEvent e) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("type", e.getType());
        fields.put("generation_id", e.getGenerationId());
        fields.put("run_id", e.getGenerationId());
        fields.put(
                "business_seq",
                e.getBusinessSeq() > 0
                        ? e.getBusinessSeq()
                        : (java.util.Set.of("text.delta", "audio.chunk").contains(e.getType())
                                ? 0
                                : e.getServerSeq()));
        fields.put("output_seq", e.getOutputSeq());
        fields.put("audio_ref", e.getAudioRef());
        fields.put("audio_length", e.getAudioLength());
        fields.put("seq", e.getSeq());
        fields.put("text", e.getText());
        fields.put("request_id", e.getRequestId());
        fields.put("server_seq", e.getServerSeq());
        fields.put("event_id", e.getEventId());
        fields.put("session_id", e.getSessionId());
        fields.put("connection_epoch", e.getConnectionEpoch());
        fields.put("expected_client_seq", e.getExpectedClientSeq());
        fields.put("command_id", e.getCommandId());
        if (!e.getStateJson().isEmpty()) {
            try {
                fields.put("state", new ObjectMapper().readTree(e.getStateJson()));
            } catch (Exception ex) {
                throw new IllegalStateException("invalid state", ex);
            }
        }
        return fields;
    }
}
