package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.*;

import java.util.*;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "agent.account.channels.enabled",
        havingValue = "true")
@RequestMapping("/api/account/conversations/{id}/channels/{channel}/devices/{device}")
public final class ConversationChannelsController {
    private final ConversationChannels channels;
    private final ConversationChannelStreams streams;
    private final DatabaseTasks tasks;

    public ConversationChannelsController(
            ConversationChannels channels,
            ConversationChannelStreams streams,
            DatabaseTasks tasks) {
        this.channels = channels;
        this.streams = streams;
        this.tasks = tasks;
    }

    public record Open(List<String> pending_command_ids) {}

    public record Input(
            String command_id,
            long client_seq,
            long connection_epoch,
            String type,
            String text,
            String run_id,
            String generation_id) {}

    public record Ack(
            long connection_epoch,
            long server_seq,
            String run_id,
            long output_seq,
            boolean discarded) {}

    @PostMapping("/open")
    public Mono<Map<String, Object>> open(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @PathVariable String channel,
            @PathVariable String device,
            @RequestBody Open body) {
        return tasks.call(
                () -> channels.open(bearer, id, channel, device, body.pending_command_ids()));
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<
                    ResponseEntity<
                            Flux<
                                    org.springframework.http.codec.ServerSentEvent<
                                            Map<String, Object>>>>>
            events(
                    @RequestHeader("Authorization") String bearer,
                    @PathVariable String id,
                    @PathVariable String channel,
                    @PathVariable String device,
                    @RequestParam long connection_epoch,
                    @RequestParam(required = false) Long after,
                    @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        long cursor = cursor(after, lastEventId);
        return tasks.call(
                        () ->
                                channels.subscribe(
                                        bearer, id, channel, device, connection_epoch, cursor))
                .map(
                        sub ->
                                ResponseEntity.ok()
                                        .header("X-Accel-Buffering", "no")
                                        .contentType(MediaType.TEXT_EVENT_STREAM)
                                        .body(streams.stream(sub, cursor)));
    }

    static long cursor(Long after, String lastEventId) {
        try {
            long value =
                    after != null
                            ? after
                            : lastEventId == null || lastEventId.isBlank()
                                    ? 0
                                    : Long.parseLong(lastEventId);
            if (value < 0) throw new IllegalArgumentException("invalid event cursor");
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid event cursor");
        }
    }

    @PostMapping(value = "/commands", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> input(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @PathVariable String channel,
            @PathVariable String device,
            @RequestBody Input input) {
        return tasks.call(
                () ->
                        accepted(
                                channels.submit(
                                        bearer,
                                        id,
                                        channel,
                                        device,
                                        input.connection_epoch(),
                                        new DurableStore.Command(
                                                input.command_id(),
                                                input.client_seq(),
                                                input.type(),
                                                input.text(),
                                                input.generation_id() == null
                                                        ? input.run_id()
                                                        : input.generation_id(),
                                                null)),
                                input.command_id(),
                                input.connection_epoch()));
    }

    @PostMapping(value = "/commands", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Mono<Map<String, Object>> audio(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @PathVariable String channel,
            @PathVariable String device,
            @RequestHeader("X-Command-Id") String command,
            @RequestHeader("X-Client-Seq") long seq,
            @RequestHeader("X-Connection-Epoch") long epoch,
            @RequestBody byte[] pcm) {
        if (pcm.length == 0 || pcm.length > 960000 || pcm.length % 2 != 0)
            throw new IllegalArgumentException("invalid PCM input");
        return tasks.call(
                () ->
                        accepted(
                                channels.submit(
                                        bearer,
                                        id,
                                        channel,
                                        device,
                                        epoch,
                                        new DurableStore.Command(
                                                command, seq, "audio.end", "", null, pcm)),
                                command,
                                epoch));
    }

    private Map<String, Object> accepted(DurableStore.Accepted result, String command, long epoch) {
        return Map.of(
                "type",
                "command.ack",
                "command_id",
                command,
                "connection_epoch",
                epoch,
                "expected_client_seq",
                result.expected(),
                "run_id",
                result.runId(),
                "duplicate",
                result.duplicate());
    }

    @PostMapping("/ack")
    public Mono<ResponseEntity<Void>> ack(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @PathVariable String channel,
            @PathVariable String device,
            @RequestBody Ack ack) {
        return tasks.call(
                () -> {
                    channels.acknowledge(
                            bearer,
                            id,
                            channel,
                            device,
                            ack.connection_epoch(),
                            ack.server_seq(),
                            ack.run_id(),
                            ack.output_seq(),
                            ack.discarded());
                    return ResponseEntity.noContent().build();
                });
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, Object>> protocol(DurableStore.ProtocolException failure) {
        return ResponseEntity.status(
                        Set.of("unauthorized", "session_not_found").contains(failure.code)
                                ? 404
                                : 409)
                .body(Map.of("error", failure.code, "expected_client_seq", failure.expected));
    }

    @ExceptionHandler(ConversationChannels.ChannelCapacity.class)
    public ResponseEntity<Map<String, Object>> limited() {
        return ResponseEntity.status(429).body(Map.of("error", "channel_capacity_exceeded"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_channel_request"));
    }
}
