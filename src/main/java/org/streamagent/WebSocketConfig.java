package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import io.grpc.stub.*;
import org.streamagent.proto.*;
import org.springframework.context.annotation.*;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import reactor.core.publisher.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;

@Configuration
public class WebSocketConfig {
    @Bean WebSocketHandlerAdapter handlerAdapter() { return new WebSocketHandlerAdapter(); }
    @Bean HandlerMapping wsMapping(GrpcTransport transport, ObjectMapper mapper) {
        WebSocketHandler handler = session -> {
            // Demo binds HTTP to loopback; reject cross-origin browser connections.
            String origin = session.getHandshakeInfo().getHeaders().getOrigin();
            String host = session.getHandshakeInfo().getHeaders().getFirst("Host");
            if (origin != null && !origin.equals("http://" + host)) return session.close(CloseStatus.POLICY_VIOLATION);
            Sinks.Many<ServerEvent> events = Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(128));
            var observer = new ClientResponseObserver<ClientEvent, ServerEvent>() {
                ClientCallStreamObserver<ClientEvent> call;
                public void beforeStart(ClientCallStreamObserver<ClientEvent> stream) { call = stream; }
                public void onNext(ServerEvent e) {
                    try {
                        if (events.tryEmitNext(e).isFailure()) call.cancel("slow websocket consumer", null);
                    } catch (Exception ex) { call.cancel("serialization failure", ex); }
                }
                public void onError(Throwable t) {
                    events.tryEmitNext(ServerEvent.newBuilder().setType("recovery.error").setText("Output storage unavailable or connection superseded; reconnect to retry.").build());
                    events.tryEmitComplete();
                }
                public void onCompleted() { events.tryEmitComplete(); }
            };
            StreamObserver<ClientEvent> input = SessionServiceGrpc.newStub(transport.channel()).connect(observer);
            Mono<Void> receive = session.receive().timeout(Duration.ofMinutes(2)).concatMap(msg -> {
                try {
                    ClientEvent.Builder event = ClientEvent.newBuilder();
                    if (msg.getType() == WebSocketMessage.Type.BINARY) {
                        if (msg.getPayload().readableByteCount() > 6400) throw new IllegalArgumentException("audio chunk too large");
                        byte[] bytes = new byte[msg.getPayload().readableByteCount()]; msg.getPayload().read(bytes);
                        event.setAudio(ByteString.copyFrom(bytes));
                    } else {
                        if (msg.getPayload().readableByteCount() > 32768) throw new IllegalArgumentException("message too large");
                        var json = mapper.readTree(msg.getPayloadAsText());
                        event.setCommandId(json.path("command_id").asText()).setClientSeq(json.path("client_seq").asLong());
                        switch (json.path("type").asText()) {
                            case "session.resume" -> event.setResume(org.streamagent.proto.ResumeRequest.newBuilder()
                                .setSessionId(json.path("session_id").asText()).setResumeToken(json.path("resume_token").asText())
                                .setClientStreamId(json.path("client_stream_id").asText()).setLastServerSeq(json.path("last_server_seq").asLong()));
                            case "event.ack" -> event.setEventAck(org.streamagent.proto.EventAck.newBuilder().setServerSeq(json.path("server_seq").asLong()));
                            case "playback.ack" -> event.setPlaybackAck(org.streamagent.proto.PlaybackAck.newBuilder().setGenerationId(json.path("generation_id").asText()).setOutputSeq(json.path("output_seq").asLong()).setDiscarded(json.path("discarded").asBoolean()));
                            case "run.retry" -> event.setRetryRun(json.path("run_id").asText());
                            case "audio.start" -> event.setAudioStart(true);
                            case "text.submit" -> event.setRequestId(json.path("request_id").asText()).setText(json.path("text").asText());
                            case "interrupt" -> event.setInterruptGeneration(json.path("generation_id").asText());
                            case "audio.end" -> event.setAudioEnd(true);
                            case "heartbeat" -> { return Mono.empty(); }
                            default -> throw new IllegalArgumentException("unsupported event");
                        }
                    }
                    ClientEvent built = event.build();
                    return Flux.interval(Duration.ZERO, Duration.ofMillis(5))
                        .filter(tick -> observer.call.isReady()).next().timeout(Duration.ofSeconds(2))
                        .doOnNext(tick -> input.onNext(built)).then();
                } catch (Exception ex) { return Mono.<Void>error(ex); }
            }).then();
            return Mono.firstWithSignal(receive, session.send(events.asFlux().map(e -> {
                    if (!e.getAudio().isEmpty()) {
                        var id = UUID.fromString(e.getGenerationId());
                        var packet = java.nio.ByteBuffer.allocate(72 + e.getAudio().size());
                        packet.put((byte)2).put((byte)2).putShort((short)0).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
                            .putInt(e.getSegmentSeq()).putInt(e.getChunkSeq()).putLong(e.getPtsMs()).putInt(e.getAudio().size()).putLong(e.getServerSeq()).putLong(e.getOutputSeq());
                        var eventId=UUID.fromString(e.getEventId());packet.putLong(eventId.getMostSignificantBits()).putLong(eventId.getLeastSignificantBits()).put(e.getAudio().toByteArray());
                        return session.binaryMessage(factory -> factory.wrap(packet.array()));
                    }
                    try { return session.textMessage(mapper.writeValueAsString(org.streamagent.durable.EventJson.fields(e))); }
                    catch (Exception ex) { throw new IllegalStateException("serialization failure", ex); }
                })))
                .doFinally(signal -> observer.call.cancel("websocket closed", null));
        };
        return new SimpleUrlHandlerMapping(Map.of("/ws", handler), -1);
    }
}
