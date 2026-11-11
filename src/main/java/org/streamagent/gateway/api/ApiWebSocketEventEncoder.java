package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** The same durable event and payload as SSE, enclosed in one bounded UTF-8 JSON frame. */
final class ApiWebSocketEventEncoder {
    private final ObjectMapper json;
    private final int maxBytes;

    ApiWebSocketEventEncoder(ObjectMapper json, int maxBytes) {
        if (maxBytes < 128) throw new IllegalArgumentException("WebSocket frame limit too small");
        this.json = json;
        this.maxBytes = maxBytes;
    }

    WebSocketMessage encode(WebSocketSession session, ServerSentEvent<Map<String, Object>> frame) {
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put(
                "event",
                frame.event() == null
                        ? (frame.comment() == null ? "message" : "stream.comment")
                        : frame.event());
        if (frame.id() != null) envelope.put("id", frame.id());
        if (frame.data() != null) envelope.put("data", frame.data());
        if (frame.comment() != null) envelope.put("comment", frame.comment());
        if (frame.retry() != null) envelope.put("retry_ms", frame.retry().toMillis());
        var output = new BoundedOutput(maxBytes);
        try {
            json.writeValue(output, envelope);
        } catch (IOException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause())
                if (cause instanceof FrameTooLarge) throw new FrameTooLarge();
            throw new IllegalStateException(
                    "application WebSocket event serialization failed", failure);
        }
        return new WebSocketMessage(
                WebSocketMessage.Type.TEXT, session.bufferFactory().wrap(output.toByteArray()));
    }

    static final class FrameTooLarge extends RuntimeException {
        FrameTooLarge() {
            super("application WebSocket encoded frame exceeds byte limit");
        }
    }

    private static final class BoundedOutput extends ByteArrayOutputStream {
        private final int limit;

        BoundedOutput(int limit) {
            super(Math.min(limit, 1024));
            this.limit = limit;
        }

        @Override
        public synchronized void write(int value) {
            if (count >= limit) throw new FrameTooLarge();
            grow(count + 1);
            super.write(value);
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            if (length > limit - count) throw new FrameTooLarge();
            grow(count + length);
            super.write(bytes, offset, length);
        }

        private void grow(int required) {
            if (required > buf.length)
                buf =
                        java.util.Arrays.copyOf(
                                buf, (int) Math.min(limit, Math.max(required, 2L * buf.length)));
        }
    }
}
