package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.streamagent.bootstrap.rpc.GrpcTransport;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;

import reactor.core.publisher.*;

class GatewaySetupFailureTest {
    @SuppressWarnings("unchecked")
    @Test
    void websocketAssemblyFailureCancelsStartedRpcAndReturnsGatewayCapacity() {
        for (boolean cancellationFails : new boolean[] {false, true})
            for (boolean receiveFails : new boolean[] {true, false}) {
                var transport = mock(GrpcTransport.class);
                var channel = mock(ManagedChannel.class);
                ClientCall<ClientEvent, ServerEvent> first = mock(ClientCall.class),
                        second = mock(ClientCall.class);
                if (cancellationFails)
                    doThrow(new IllegalStateException("fixture cancellation failure"))
                            .when(first)
                            .cancel(anyString(), any());
                when(transport.channel()).thenReturn(channel);
                doReturn(first, second).when(channel).newCall(any(), any());
                var settings =
                        new TransportSettings(
                                1, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000,
                                30000, 10000);
                var mapping =
                        (SimpleUrlHandlerMapping)
                                new WebSocketConfig("")
                                        .wsMapping(transport, new ObjectMapper(), settings);
                var handler = (WebSocketHandler) mapping.getUrlMap().get("/ws");
                var session = mock(WebSocketSession.class);
                var handshake = mock(HandshakeInfo.class);
                when(session.getHandshakeInfo()).thenReturn(handshake);
                when(handshake.getHeaders()).thenReturn(new HttpHeaders());
                var original = new IllegalStateException("fixture websocket assembly failure");
                if (receiveFails) when(session.receive()).thenThrow(original);
                else {
                    when(session.receive()).thenReturn(Flux.never());
                    when(session.send(any())).thenThrow(original);
                }
                assertSame(
                        original,
                        assertThrows(
                                IllegalStateException.class,
                                () -> handler.handle(session).block()));
                verify(first).cancel(anyString(), any());
                doReturn(Flux.empty()).when(session).receive();
                doReturn(Mono.never()).when(session).send(any());
                handler.handle(session).block();
                verify(second).start(any(), any());
                verify(second).cancel(anyString(), any());
            }
    }
}
