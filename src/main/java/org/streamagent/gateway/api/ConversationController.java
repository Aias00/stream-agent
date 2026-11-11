package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.conversation.Conversations;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.*;

import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
@RequestMapping("/api/v1/conversations")
public class ConversationController {
    private final Conversations conversations;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final DatabaseTasks db;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.conversation.ConversationInputs inputs;

    @GetMapping("/{id}/inputs/{input}")
    public Mono<Map<String, Object>> input(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String input) {
        return db.call(
                () ->
                        inputs.view(
                                transport.authenticate(request, access, "conversations:read"),
                                id,
                                input));
    }

    @PostMapping("/{id}/inputs/{input}/submit")
    public Mono<Conversations.Turn> submitInput(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String input,
            @RequestHeader("Idempotency-Key") String key) {
        return db.call(
                () ->
                        inputs.dispatch(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                input,
                                key,
                                null));
    }

    private final ConversationEvents events;
    private final ApiEventStreams streams;

    public ConversationController(
            Conversations conversations,
            ApiAccess access,
            ApiTransport transport,
            DatabaseTasks db,
            ConversationEvents events,
            ApiEventStreams streams) {
        this.conversations = conversations;
        this.access = access;
        this.transport = transport;
        this.db = db;
        this.events = events;
        this.streams = streams;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    public record Create(String capability_id, String capability_version) {
        public Create {
            Conversations.identifier(capability_id, 100);
            Conversations.identifier(capability_version, 32);
        }

        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unknown(String key, Object value) {
            throw new IllegalArgumentException("unknown conversation field");
        }
    }

    public record Input(String text) {
        public Input {
            if (text == null || text.isBlank() || text.length() > 4000)
                throw new IllegalArgumentException("invalid turn input");
        }

        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unknown(String key, Object value) {
            throw new IllegalArgumentException("unknown turn field");
        }
    }

    @PostMapping
    public Mono<ResponseEntity<Map<String, Object>>> create(
            ServerHttpRequest request,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody Create body) {
        return db.call(
                () ->
                        ResponseEntity.status(201)
                                .body(
                                        conversations.create(
                                                transport.authenticate(
                                                        request, access, "conversations:create"),
                                                key,
                                                body.capability_id(),
                                                body.capability_version())));
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(ServerHttpRequest request, @PathVariable String id) {
        return db.call(
                () ->
                        conversations.view(
                                transport.authenticate(request, access, "conversations:read"), id));
    }

    @PostMapping("/{id}/turns")
    public Mono<Conversations.Turn> turn(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody Input body) {
        return db.call(
                () ->
                        conversations.turn(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                body.text(),
                                null,
                                "",
                                null));
    }

    @GetMapping("/{id}/turns/{turn}")
    public Mono<Map<String, Object>> getTurn(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String turn) {
        return db.call(
                () ->
                        conversations.getTurn(
                                transport.authenticate(request, access, "conversations:read"),
                                id,
                                turn));
    }

    @PostMapping("/{id}/turns/{turn}/cancel")
    public Mono<Map<String, Object>> cancel(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String turn) {
        return db.call(
                () ->
                        conversations.cancel(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                turn));
    }

    @PostMapping("/{id}/close")
    public Mono<Map<String, Object>> close(ServerHttpRequest request, @PathVariable String id) {
        return db.call(
                () ->
                        conversations.close(
                                transport.authenticate(request, access, "conversations:write"),
                                id));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.conversation.UserMemories userMemories;

    public record UserMemoryInput(
            String text,
            @com.fasterxml.jackson.annotation.JsonProperty(required = true) long expected_version,
            Long ttl_seconds) {}

    @GetMapping("/{id}/user-memory")
    public Mono<Map<String, Object>> userMemory(
            ServerHttpRequest request, @PathVariable String id) {
        return db.call(
                () ->
                        Map.of(
                                "items",
                                userMemories.list(
                                        transport.authenticate(
                                                request, access, "conversations:read"),
                                        id)));
    }

    @GetMapping("/{id}/user-memory/{key}")
    public Mono<org.streamagent.domain.conversation.UserMemories.Item> getUserMemory(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String key) {
        return db.call(
                () ->
                        userMemories.get(
                                transport.authenticate(request, access, "conversations:read"),
                                id,
                                key));
    }

    @PutMapping("/{id}/user-memory/{key}")
    public Mono<org.streamagent.domain.conversation.UserMemories.Item> putUserMemory(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String key,
            @RequestBody String raw) {
        var body = ConversationPayloads.decode(raw, UserMemoryInput.class);
        return db.call(
                () ->
                        userMemories.put(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                body.text(),
                                body.expected_version(),
                                body.ttl_seconds() == null ? 2592000 : body.ttl_seconds()));
    }

    @DeleteMapping("/{id}/user-memory/{key}")
    public Mono<org.streamagent.domain.conversation.UserMemories.Item> deleteUserMemory(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String key,
            @RequestParam long expected_version) {
        return db.call(
                () ->
                        userMemories.delete(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                expected_version));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.conversation.BusinessOperations business;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.conversation.ConversationReminders reminders;

    @PostMapping("/{id}/operations")
    public Mono<Map<String, Object>> prepareOperation(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody String raw) {
        var body =
                ConversationPayloads.decode(
                        raw, org.streamagent.domain.conversation.BusinessOperations.Prepare.class);
        return db.call(
                () ->
                        business.prepare(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                body));
    }

    @GetMapping("/{id}/operations/{operation}")
    public Mono<Map<String, Object>> operation(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String operation) {
        return db.call(
                () ->
                        business.view(
                                transport.authenticate(request, access, "conversations:read"),
                                id,
                                operation));
    }

    public record ReminderInput(String text, String recipient_ref, long due_at, long expires_at) {}

    @PostMapping("/{id}/reminders")
    public Mono<Map<String, Object>> reminder(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody String raw) {
        var body = ConversationPayloads.decode(raw, ReminderInput.class);
        return db.call(
                () ->
                        reminders.schedule(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                body.text(),
                                body.recipient_ref(),
                                body.due_at(),
                                body.expires_at()));
    }

    @GetMapping("/{id}/reminders/{reminder}")
    public Mono<Map<String, Object>> reminder(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String reminder) {
        return db.call(
                () ->
                        reminders.view(
                                transport.authenticate(request, access, "conversations:read"),
                                id,
                                reminder));
    }

    @PostMapping("/{id}/reminders/{reminder}/cancel")
    public Mono<Map<String, Object>> cancelReminder(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String reminder) {
        return db.call(
                () ->
                        reminders.cancel(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                reminder));
    }

    @GetMapping("/{id}/deliveries")
    public Mono<Map<String, Object>> deliveries(
            ServerHttpRequest request, @PathVariable String id) {
        return db.call(
                () ->
                        Map.of(
                                "items",
                                reminders.deliveries(
                                        transport.authenticate(
                                                request, access, "conversations:read"),
                                        id)));
    }

    @PostMapping("/{id}/deliveries/{delivery}/ack")
    public Mono<Map<String, Object>> ackDelivery(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String delivery) {
        return db.call(
                () ->
                        reminders.ack(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                delivery));
    }

    public record MemoryInput(String text, Long ttl_seconds) {}

    @GetMapping("/{id}/memory")
    public Mono<Map<String, Object>> memory(ServerHttpRequest request, @PathVariable String id) {
        return db.call(
                () ->
                        Map.of(
                                "items",
                                conversations.memories(
                                        transport.authenticate(
                                                request, access, "conversations:read"),
                                        id)));
    }

    @PutMapping("/{id}/memory/{key}")
    public Mono<org.streamagent.domain.context.MemoryService.Memory> putMemory(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String key,
            @RequestBody MemoryInput body) {
        return db.call(
                () ->
                        conversations.putMemory(
                                transport.authenticate(request, access, "conversations:write"),
                                id,
                                key,
                                body.text(),
                                body.ttl_seconds()));
    }

    @DeleteMapping("/{id}/memory/{key}")
    public Mono<Map<String, Object>> deleteMemory(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String key) {
        return db.call(
                () ->
                        Map.of(
                                "deleted",
                                conversations.deleteMemory(
                                        transport.authenticate(
                                                request, access, "conversations:write"),
                                        id,
                                        key)));
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<
                    ResponseEntity<
                            Flux<
                                    org.springframework.http.codec.ServerSentEvent<
                                            Map<String, Object>>>>>
            events(ServerHttpRequest request, @PathVariable String id) {
        return streams.response(
                events,
                () -> {
                    var cursors = request.getHeaders().get("Last-Event-ID");
                    if (cursors != null && cursors.size() != 1)
                        throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                    return events.open(
                            transport.authenticate(request, access, "conversations:read"),
                            id,
                            cursors == null ? null : cursors.getFirst(),
                            true,
                            1,
                            null);
                });
    }
}
