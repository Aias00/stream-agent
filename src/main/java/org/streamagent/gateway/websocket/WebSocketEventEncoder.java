package org.streamagent.gateway.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;

import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.streamagent.infrastructure.output.EventJson;
import org.streamagent.proto.ServerEvent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;

/** Serializes directly into a bounded UTF-8 payload; no intermediate JSON String. */
final class WebSocketEventEncoder {
    private final int maxBytes;
    private final Counter rejected;

    WebSocketEventEncoder(int maxBytes, Counter rejected) {
        this.maxBytes = maxBytes;
        this.rejected = rejected;
    }

    static WebSocketEventEncoder defaults() {
        return new WebSocketEventEncoder(4194304, null);
    }

    WebSocketMessage encode(WebSocketSession session, ObjectMapper mapper, ServerEvent event) {
        try {
            byte[] bytes;
            WebSocketMessage.Type type;
            if (!event.getAudio().isEmpty()) {
                long length = 72L + event.getAudio().size();
                if (length > maxBytes) throw new FrameTooLarge();
                var generation = UUID.fromString(event.getGenerationId());
                var eventId = UUID.fromString(event.getEventId());
                var packet = ByteBuffer.allocate((int) length);
                packet.put((byte) 2)
                        .put((byte) 2)
                        .putShort((short) 0)
                        .putLong(generation.getMostSignificantBits())
                        .putLong(generation.getLeastSignificantBits())
                        .putInt(event.getSegmentSeq())
                        .putInt(event.getChunkSeq())
                        .putLong(event.getPtsMs())
                        .putInt(event.getAudio().size())
                        .putLong(event.getServerSeq())
                        .putLong(event.getOutputSeq())
                        .putLong(eventId.getMostSignificantBits())
                        .putLong(eventId.getLeastSignificantBits());
                event.getAudio().copyTo(packet);
                bytes = packet.array();
                type = WebSocketMessage.Type.BINARY;
            } else {
                var output = new BoundedOutput(maxBytes);
                try {
                    mapper.writeValue(output, EventJson.fields(event));
                } catch (IOException failure) {
                    for (Throwable cause = failure; cause != null; cause = cause.getCause())
                        if (cause instanceof FrameTooLarge) throw new FrameTooLarge();
                    throw new IllegalStateException(
                            "WebSocket event serialization failed", failure);
                }
                bytes = output.toByteArray();
                type = WebSocketMessage.Type.TEXT;
            }
            return new WebSocketMessage(type, session.bufferFactory().wrap(bytes));
        } catch (FrameTooLarge failure) {
            if (rejected != null) rejected.increment();
            throw failure;
        }
    }

    static final class FrameTooLarge extends RuntimeException {
        FrameTooLarge() {
            super("WebSocket encoded frame exceeds byte limit");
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
