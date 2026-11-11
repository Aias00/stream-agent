package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.socket.WebSocketSession;

import java.time.Duration;
import java.util.Map;

class ApiWebSocketEventEncoderTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static WebSocketSession session() {
        var session = mock(WebSocketSession.class);
        when(session.bufferFactory()).thenReturn(new DefaultDataBufferFactory());
        return session;
    }

    @Test
    void envelopesKeepExistingDataAndOnlyDurableFramesCarryAnId() throws Exception {
        var encoder = new ApiWebSocketEventEncoder(JSON, 1024);
        var session = session();
        var frame =
                encoder.encode(
                        session,
                        ServerSentEvent.<Map<String, Object>>builder(
                                        Map.of("delta", "食\n\"", "nested", Map.of("answer", true)))
                                .event("task.preview")
                                .id("task:7")
                                .build());
        try {
            var data = JSON.readTree(frame.getPayloadAsText());
            assertEquals("task.preview", data.path("event").asText());
            assertEquals("task:7", data.path("id").asText());
            assertEquals("食\n\"", data.path("data").path("delta").asText());
            assertTrue(data.path("data").path("nested").path("answer").asBoolean());
            assertEquals(3, data.size());
        } finally {
            frame.release();
        }
        var control =
                encoder.encode(
                        session,
                        ServerSentEvent.<Map<String, Object>>builder()
                                .comment("connected")
                                .retry(Duration.ofSeconds(1))
                                .build());
        try {
            var value = JSON.readTree(control.getPayloadAsText());
            assertEquals("stream.comment", value.path("event").asText());
            assertEquals("connected", value.path("comment").asText());
            assertEquals(1000, value.path("retry_ms").asInt());
            assertFalse(value.has("id"));
            assertFalse(value.has("data"));
        } finally {
            control.release();
        }
    }

    @Test
    void utf8EnvelopeLimitRejectsBeforeAllocatingANetworkBuffer() {
        var session = mock(WebSocketSession.class);
        var encoder = new ApiWebSocketEventEncoder(JSON, 128);
        assertThrows(
                ApiWebSocketEventEncoder.FrameTooLarge.class,
                () ->
                        encoder.encode(
                                session,
                                ServerSentEvent.<Map<String, Object>>builder(
                                                Map.of("text", "食".repeat(50)))
                                        .event("task.preview")
                                        .build()));
        verifyNoInteractions(session);
    }
}
