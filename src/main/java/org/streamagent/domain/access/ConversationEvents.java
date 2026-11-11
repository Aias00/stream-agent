package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.conversation.Conversations;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.output.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Reuses the bounded application stream transport, with a separate conversation cursor domain. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class ConversationEvents implements TaskEventSource {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private final Conversations conversations;
    private final DurableStore store;
    private final ApiEventNotifications notifications;
    private final ApiStreamLeases leases;
    private final TenantGovernance governance;
    private final JdbcTemplate db;
    private final AudioStorage audio;

    public ConversationEvents(
            Conversations conversations,
            DurableStore store,
            ApiEventNotifications notifications,
            TenantGovernance governance,
            JdbcTemplate db,
            AudioStorage audio) {
        this.conversations = conversations;
        this.store = store;
        this.notifications = notifications;
        this.leases = new ApiStreamLeases(db, store);
        this.governance = governance;
        this.db = db;
        this.audio = audio;
    }

    public TaskEventSource forConnection(Conversations.Connection connection) {
        var delegate = this;
        return new TaskEventSource() {
            public String snapshotEvent() {
                return delegate.snapshotEvent();
            }

            public ApiEventNotifications notifications() {
                return delegate.notifications();
            }

            public ApiTaskEvents.Subscription open(
                    ApiAccess.Principal p,
                    String id,
                    String cursor,
                    boolean preview,
                    int protocol,
                    String consumer) {
                return delegate.open(p, id, cursor, preview, protocol, consumer);
            }

            public ApiTaskEvents.Batch read(ApiTaskEvents.Subscription sub, long after) {
                return conversations.command(
                        sub.caller(),
                        "conversations:read",
                        () -> {
                            if (!store.owns(connection.binding()))
                                throw new ApiProblem(409, "STALE_CONNECTION");
                            return delegate.read(sub, after);
                        });
            }

            public void renew(ApiTaskEvents.Subscription sub) {
                delegate.renew(sub);
            }

            public void close(ApiTaskEvents.Subscription sub) {
                delegate.close(sub);
            }

            public Map<String, Object> consumer(
                    ApiAccess.Principal p, String id, String c, int protocol) {
                return delegate.consumer(p, id, c, protocol);
            }

            public Map<String, Object> ack(
                    ApiAccess.Principal p, String id, String c, String e, int protocol) {
                return delegate.ack(p, id, c, e, protocol);
            }
        };
    }

    public ApiEventNotifications notifications() {
        return notifications;
    }

    public String snapshotEvent() {
        return "conversation.snapshot";
    }

    public ApiTaskEvents.Subscription open(
            ApiAccess.Principal caller,
            String id,
            String cursor,
            boolean preview,
            int protocol,
            String consumer) {
        if (consumer != null || protocol != 1)
            throw new ApiProblem(400, "CONVERSATION_STREAM_UNSUPPORTED");
        return governance.tenant(
                "api-control:streams",
                () ->
                        conversations.command(
                                caller,
                                "conversations:read",
                                () -> {
                                    var row = conversations.owned(caller, id);
                                    String session = (String) row.get("session_id");
                                    long
                                            high =
                                                    db.queryForObject(
                                                            "SELECT server_seq FROM agent_session"
                                                                    + " WHERE session_id=?",
                                                            Long.class,
                                                            session),
                                            after = 0;
                                    if (cursor != null) {
                                        String prefix = id + ":";
                                        if (!cursor.startsWith(prefix)
                                                || !cursor.substring(prefix.length())
                                                        .matches("0|[1-9][0-9]{0,18}"))
                                            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                                        try {
                                            after =
                                                    Long.parseLong(
                                                            cursor.substring(prefix.length()));
                                        } catch (NumberFormatException e) {
                                            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                                        }
                                    }
                                    if (after > high)
                                        throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                                    long floor =
                                            db.queryForObject(
                                                    "SELECT event_floor FROM agent_session WHERE"
                                                            + " session_id=?",
                                                    Long.class,
                                                    session);
                                    if (after < floor)
                                        throw new ApiProblem(410, "EVENT_HISTORY_EXPIRED");
                                    long at = leases.prune();
                                    return new ApiTaskEvents.Subscription(
                                            leases.acquire(caller, at),
                                            id,
                                            caller,
                                            true,
                                            after,
                                            high,
                                            1);
                                }));
    }

    public ApiTaskEvents.Batch read(ApiTaskEvents.Subscription subscription, long after) {
        return conversations.command(
                subscription.caller(),
                "conversations:read",
                () -> {
                    leases.renew(subscription);
                    var row = conversations.owned(subscription.caller(), subscription.taskId());
                    String session = (String) row.get("session_id");
                    var definition = conversations.forSession(session);
                    if (after
                            < db.queryForObject(
                                    "SELECT event_floor FROM agent_session WHERE session_id=?",
                                    Long.class,
                                    session)) throw new ApiProblem(410, "EVENT_HISTORY_EXPIRED");
                    var events = new ArrayList<ApiTaskEvents.Event>();
                    long cursor = after;
                    int bytes = 0;
                    var nativeEvents = store.events(session, after, 32);
                    for (var e : nativeEvents) {
                        if (e.getType().equals("text.delta")
                                && definition.speech() != null
                                && !definition.speech().text()) {
                            cursor = e.getServerSeq();
                            continue;
                        }
                        var data = new LinkedHashMap<String, Object>();
                        data.put("conversation_id", subscription.taskId());
                        data.put("seq", e.getServerSeq());
                        if (!e.getGenerationId().isEmpty()) data.put("run_id", e.getGenerationId());
                        var turns =
                                db.queryForList(
                                        "SELECT turn_id FROM agent_conversation_turn WHERE run_id=?"
                                                + " AND conversation_id=?",
                                        String.class,
                                        e.getGenerationId(),
                                        subscription.taskId());
                        if (!turns.isEmpty()) data.put("turn_id", turns.getFirst());
                        String type = e.getType();
                        // Explicit whitelist: never export internal Session credentials, provider
                        // payloads or hidden reasoning.
                        if (Set.of(
                                        "text.delta",
                                        "run.created",
                                        "transcript.final",
                                        "generation.completed")
                                .contains(type)) {
                            boolean output =
                                    type.equals("text.delta")
                                            || type.equals("generation.completed");
                            if (!output
                                    || definition.speech() == null
                                    || definition.speech().text()) {
                                if (type.equals("generation.completed")) {
                                    String text = store.run(e.getGenerationId()).output();
                                    // The durable result is unrestricted; only its inline event
                                    // copy has a wire budget.
                                    boolean inline =
                                            text.length() <= 8192 && inlineBytes(text) <= 32768;
                                    data.put("output_text_included", inline);
                                    data.put(
                                            "output_characters",
                                            text.codePointCount(0, text.length()));
                                    if (!turns.isEmpty())
                                        data.put(
                                                "result_ref",
                                                "/api/v1/conversations/"
                                                        + subscription.taskId()
                                                        + "/turns/"
                                                        + turns.getFirst());
                                    if (inline) data.put("text", text);
                                } else data.put("text", e.getText());
                            }
                            if (type.equals("transcript.final") && !e.getRequestId().isEmpty())
                                data.put("input_id", e.getRequestId());
                        } else if (type.equals("audio.chunk")) {
                            var hydrated = audio.hydrate(e);
                            data.put(
                                    "pcm_base64",
                                    Base64.getEncoder()
                                            .encodeToString(hydrated.getAudio().toByteArray()));
                            data.put("sample_rate", 24000);
                            data.put("format", "pcm_s16le");
                            data.put("channels", 1);
                            data.put("segment_seq", e.getSegmentSeq());
                            data.put("chunk_seq", e.getChunkSeq());
                            data.put("pts_ms", e.getPtsMs());
                            data.put("output_seq", e.getOutputSeq());
                        } else if (!Set.of(
                                        "generation.started",
                                        "generation.failed",
                                        "generation.cancelled",
                                        "run.recovery_required",
                                        "run.requeued",
                                        "step.updated",
                                        "tool.started",
                                        "tool.completed",
                                        "tool.failed",
                                        "tool.unknown",
                                        "tool.reused")
                                .contains(type)) {
                            cursor = e.getServerSeq();
                            continue;
                        }
                        if (type.startsWith("tool.")) {
                            try {
                                var payload = JSON.readTree(e.getText());
                                String call = payload.path("call_id").asText();
                                var calls =
                                        db.queryForList(
                                                "SELECT tool_name,status,ordinal FROM"
                                                        + " agent_tool_call WHERE call_id=? AND"
                                                        + " run_id=? AND session_id=?",
                                                call,
                                                e.getGenerationId(),
                                                session);
                                if (!calls.isEmpty()) {
                                    var tool = calls.getFirst();
                                    String name = (String) tool.get("tool_name");
                                    if (definition.agent().allowedTools().contains(name)) {
                                        String state =
                                                type.equals("tool.reused")
                                                        ? tool.get("status").toString()
                                                        : type.substring(5)
                                                                .toUpperCase(java.util.Locale.ROOT);
                                        data.put("call_id", call);
                                        data.put("tool", name);
                                        data.put("status", state);
                                        data.put(
                                                "processing",
                                                ProcessingMessages.component(
                                                        "ToolCall",
                                                        call,
                                                        e.getGenerationId(),
                                                        name,
                                                        state));
                                    }
                                }
                            } catch (java.io.IOException ignored) {
                            }
                        } else if (type.equals("run.created") || type.startsWith("generation.")) {
                            String state =
                                    type.equals("run.created")
                                            ? "CREATED"
                                            : type.equals("generation.started")
                                                    ? "RUNNING"
                                                    : type.substring("generation.".length())
                                                            .toUpperCase(java.util.Locale.ROOT);
                            data.put(
                                    "processing",
                                    ProcessingMessages.component(
                                            "Agent",
                                            e.getGenerationId(),
                                            subscription.taskId(),
                                            definition.agent().name(),
                                            state));
                        }
                        int estimate;
                        try {
                            estimate = JSON.writeValueAsBytes(data).length + 256;
                        } catch (java.io.IOException invalid) {
                            throw new IllegalStateException(
                                    "conversation event encoding failed", invalid);
                        }
                        if (bytes + estimate > 262144 && !events.isEmpty()) break;
                        bytes += estimate;
                        cursor = e.getServerSeq();
                        events.add(new ApiTaskEvents.Event(cursor, type, Map.copyOf(data)));
                    }
                    boolean closed =
                            !"OPEN".equals(row.get("status"))
                                    || ((Number) row.get("expires_at")).longValue() <= store.now();
                    long high =
                            db.queryForObject(
                                    "SELECT server_seq FROM agent_session WHERE session_id=?",
                                    Long.class,
                                    session);
                    return new ApiTaskEvents.Batch(
                            events,
                            cursor,
                            closed && cursor >= high,
                            Map.of(
                                    "conversation_id",
                                    subscription.taskId(),
                                    "status",
                                    closed ? "CLOSED" : "OPEN",
                                    "event_cursor",
                                    high),
                            cursor < high);
                });
    }

    private static int inlineBytes(String text) {
        try {
            return JSON.writeValueAsBytes(text).length;
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("conversation result encoding failed", invalid);
        }
    }

    public void renew(ApiTaskEvents.Subscription sub) {
        conversations.command(
                sub.caller(),
                "conversations:read",
                () -> {
                    conversations.owned(sub.caller(), sub.taskId());
                    leases.renew(sub);
                    return null;
                });
    }

    public void close(ApiTaskEvents.Subscription sub) {
        leases.close(sub);
    }

    public Map<String, Object> consumer(
            ApiAccess.Principal caller, String id, String consumer, int protocol) {
        throw new ApiProblem(422, "CONVERSATION_CONSUMER_UNSUPPORTED");
    }

    public Map<String, Object> ack(
            ApiAccess.Principal caller, String id, String consumer, String event, int protocol) {
        throw new ApiProblem(422, "CONVERSATION_CONSUMER_UNSUPPORTED");
    }
}
