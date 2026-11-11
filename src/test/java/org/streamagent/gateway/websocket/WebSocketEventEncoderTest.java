package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.UnpooledByteBufAllocator;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.NettyDataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.streamagent.proto.ServerEvent;

import java.util.UUID;

class WebSocketEventEncoderTest {
    @Test
    void jsonBudgetUsesActualUtf8IncludingEscapingAndMetadata() {
        var mapper = new ObjectMapper();
        var session = session();
        var event =
                ServerEvent.newBuilder()
                        .setType("text.delta")
                        .setText("食品😀\n\"\\".repeat(20))
                        .build();
        var message = new WebSocketEventEncoder(10000, null).encode(session, mapper, event);
        int bytes = message.getPayload().readableByteCount();
        assertTrue(bytes > event.getText().length());
        assertEquals(WebSocketMessage.Type.TEXT, message.getType());
        try {
            assertEquals(
                    event.getText(),
                    mapper.readTree(message.getPayloadAsText()).path("text").asText());
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            message.release();
        }
        var exact = new WebSocketEventEncoder(bytes, null).encode(session, mapper, event);
        assertEquals(bytes, exact.getPayload().readableByteCount());
        exact.release();
        var meters = new SimpleMeterRegistry();
        try {
            var rejected = meters.counter("agent.gateway.ws.frame.rejected");
            assertThrows(
                    WebSocketEventEncoder.FrameTooLarge.class,
                    () ->
                            new WebSocketEventEncoder(bytes - 1, rejected)
                                    .encode(session, mapper, event));
            assertEquals(1, rejected.count());
        } finally {
            meters.close();
        }
    }

    @Test
    void oversizedJsonDoesNotAllocateANettyPayload() {
        var session = mock(WebSocketSession.class);
        assertThrows(
                WebSocketEventEncoder.FrameTooLarge.class,
                () ->
                        new WebSocketEventEncoder(128, null)
                                .encode(
                                        session,
                                        new ObjectMapper(),
                                        ServerEvent.newBuilder()
                                                .setText("食".repeat(100000))
                                                .build()));
        verifyNoInteractions(session);
    }

    @Test
    void audioBudgetIncludesThe72ByteProtocolHeaderAndPreservesWireFields() {
        var id = UUID.randomUUID();
        var eventId = UUID.randomUUID();
        var audio = ByteString.copyFrom(new byte[4800]);
        var event =
                ServerEvent.newBuilder()
                        .setType("audio.chunk")
                        .setGenerationId(id.toString())
                        .setEventId(eventId.toString())
                        .setAudio(audio)
                        .setServerSeq(7)
                        .setOutputSeq(3)
                        .build();
        var session = session();
        var encoder = new WebSocketEventEncoder(4872, null);
        var message = encoder.encode(session, new ObjectMapper(), event);
        assertEquals(WebSocketMessage.Type.BINARY, message.getType());
        assertEquals(4872, message.getPayload().readableByteCount());
        var content = ((NettyDataBuffer) message.getPayload()).getNativeBuffer();
        assertEquals(2, content.getByte(0));
        assertEquals(id.getMostSignificantBits(), content.getLong(4));
        assertEquals(4800, content.getInt(36));
        assertEquals(7, content.getLong(40));
        assertEquals(3, content.getLong(48));
        message.release();
        var noAllocation = mock(WebSocketSession.class);
        assertThrows(
                WebSocketEventEncoder.FrameTooLarge.class,
                () ->
                        new WebSocketEventEncoder(4871, null)
                                .encode(noAllocation, new ObjectMapper(), event));
        verifyNoInteractions(noAllocation);
    }

    private static WebSocketSession session() {
        var session = mock(WebSocketSession.class);
        when(session.bufferFactory())
                .thenReturn(new NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT));
        return session;
    }
}
