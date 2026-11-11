package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.streamagent.bootstrap.rpc.GrpcTransport;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class GatewayOutputFailureTest {
    @Test
    void oversizedEncodingClosesWith1009AndCancelsObserverWithoutRequestingAnotherEvent() {
        try (var f = new Fixture()) {
            var counter = f.meters.counter("agent.gateway.ws.frame.rejected");
            ReflectionTestUtils.setField(
                    f.config, "eventEncoder", new WebSocketEventEncoder(128, counter));
            StepVerifier.create(f.handler().handle(f.session))
                    .then(
                            () ->
                                    f.listener
                                            .get()
                                            .onMessage(
                                                    ServerEvent.newBuilder()
                                                            .setType("text.final")
                                                            .setText("large output")
                                                            .build()))
                    .verifyComplete();
            verify(f.session).close(CloseStatus.TOO_BIG_TO_PROCESS);
            verify(f.call).cancel(anyString(), any());
            verify(f.call, times(1)).request(1);
            assertNull(f.payload.get());
            assertEquals(1, counter.count());
        }
    }

    @Test
    void failedCreditRequestReleasesTheNewPayloadExactlyOnceAndCancelsObserver() {
        try (var f = new Fixture()) {
            var requests = new AtomicInteger();
            doAnswer(
                            ignored -> {
                                if (requests.incrementAndGet() > 1)
                                    throw new IllegalStateException("RPC closed during output");
                                return null;
                            })
                    .when(f.call)
                    .request(1);
            StepVerifier.create(f.handler().handle(f.session))
                    .then(
                            () ->
                                    f.listener
                                            .get()
                                            .onMessage(
                                                    ServerEvent.newBuilder()
                                                            .setType("heartbeat.pong")
                                                            .build()))
                    .expectErrorMessage("RPC closed during output")
                    .verify();
            assertNotNull(f.payload.get());
            assertEquals(
                    1,
                    f.payload.get().refCnt(),
                    "only the independent test owner reference must remain");
            verify(f.call).cancel(anyString(), any());
        }
    }

    @SuppressWarnings("unchecked")
    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final WebSocketConfig config = new WebSocketConfig("");
        final GrpcTransport transport = mock(GrpcTransport.class);
        final ManagedChannel channel = mock(ManagedChannel.class);
        final ClientCall<ClientEvent, ServerEvent> call = mock(ClientCall.class);
        final AtomicReference<ClientCall.Listener<ServerEvent>> listener = new AtomicReference<>();
        final AtomicReference<ByteBuf> payload = new AtomicReference<>();
        final WebSocketSession session = mock(WebSocketSession.class);

        Fixture() {
            when(transport.channel()).thenReturn(channel);
            doReturn(call).when(channel).newCall(any(), any());
            doAnswer(
                            invocation -> {
                                listener.set(invocation.getArgument(0));
                                return null;
                            })
                    .when(call)
                    .start(any(), any());
            var handshake = mock(HandshakeInfo.class);
            when(handshake.getHeaders()).thenReturn(new HttpHeaders());
            when(session.getHandshakeInfo()).thenReturn(handshake);
            when(session.receive()).thenReturn(Flux.never());
            when(session.close(any())).thenReturn(Mono.empty());
            when(session.bufferFactory())
                    .thenReturn(
                            new NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT) {
                                @Override
                                public DataBuffer wrap(byte[] bytes) {
                                    var buffer = (NettyDataBuffer) super.wrap(bytes);
                                    payload.set(buffer.getNativeBuffer().retain());
                                    return buffer;
                                }
                            });
            when(session.send(any()))
                    .thenAnswer(
                            invocation ->
                                    Flux.from(
                                                    (org.reactivestreams.Publisher<
                                                                    WebSocketMessage>)
                                                            invocation.getArgument(0))
                                            .map(
                                                    message -> {
                                                        message.release();
                                                        return true;
                                                    })
                                            .then());
        }

        WebSocketHandler handler() {
            var settings =
                    new TransportSettings(
                            1, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000,
                            10000);
            return (WebSocketHandler)
                    ((SimpleUrlHandlerMapping)
                                    config.wsMapping(transport, new ObjectMapper(), settings))
                            .getUrlMap()
                            .get("/ws");
        }

        public void close() {
            var buffer = payload.get();
            if (buffer != null && buffer.refCnt() > 0) buffer.release(buffer.refCnt());
            meters.close();
        }
    }
}
