package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;

/** Public, whitelisted event projection. Native state remains the sole execution authority. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiTaskEvents implements TaskEventSource {
    public record Event(
            long sequence,
            String type,
            Map<String, Object> data,
            long createdAt,
            long ageAtReadNanos,
            long readAtNanos) {
        public Event(long sequence, String type, Map<String, Object> data) {
            this(sequence, type, data, 0, 0, System.nanoTime());
        }
    }

    public record Batch(
            List<Event> events,
            long cursor,
            boolean terminal,
            Map<String, Object> snapshot,
            boolean hasMore) {
        public Batch(
                List<Event> events, long cursor, boolean terminal, Map<String, Object> snapshot) {
            this(events, cursor, terminal, snapshot, false);
        }
    }

    public record Subscription(
            String id,
            String taskId,
            ApiAccess.Principal caller,
            boolean preview,
            long cursor,
            long highWaterAtOpen,
            int protocol,
            String consumerId,
            TaskTelemetry.Link trace) {
        public Subscription(
                String id,
                String taskId,
                ApiAccess.Principal caller,
                boolean preview,
                long cursor,
                long highWaterAtOpen,
                int protocol,
                String consumerId) {
            this(id, taskId, caller, preview, cursor, highWaterAtOpen, protocol, consumerId, null);
        }

        public Subscription(
                String id,
                String taskId,
                ApiAccess.Principal caller,
                boolean preview,
                long cursor) {
            this(id, taskId, caller, preview, cursor, cursor, 1, null);
        }

        public Subscription(
                String id,
                String taskId,
                ApiAccess.Principal caller,
                boolean preview,
                long cursor,
                long highWaterAtOpen) {
            this(id, taskId, caller, preview, cursor, highWaterAtOpen, 1, null);
        }

        public Subscription(
                String id,
                String taskId,
                ApiAccess.Principal caller,
                boolean preview,
                long cursor,
                long highWaterAtOpen,
                int protocol) {
            this(id, taskId, caller, preview, cursor, highWaterAtOpen, protocol, null);
        }
    }

    private record Entry(long sequence, String type, long bytes) {}

    private static final Set<String> TERMINAL =
            Set.of("COMPLETED", "FAILED", "CANCELLED", "RECOVERY_REQUIRED");
    private static final Set<String> NATIVE =
            Set.of(
                    "run.created",
                    "generation.started",
                    "run.requeued",
                    "text.delta",
                    "generation.completed",
                    "generation.failed",
                    "generation.cancelled",
                    "run.recovery_required");
    private static final Set<String> TOOLS =
            Set.of("tool.started", "tool.completed", "tool.failed", "tool.unknown", "tool.reused");
    private final ApiStreamLeases leases;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final TransactionTemplate tx;
    private final TenantGovernance governance;
    private final ApiEventNotifications notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Value("${agent.api.stream.page-bytes:262144}")
    private int pageBytes = 262144;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.stream.max-frame-bytes:131072}")
    private int maxFrameBytes = 131072;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.events.retention-ms:604800000}")
    private long retentionMs = 604800000;

    @org.springframework.beans.factory.annotation.Value("${agent.api.events.v1-retention-ms:0}")
    private long v1RetentionMs;

    @org.springframework.beans.factory.annotation.Value("${agent.api.events.cleanup-batch:256}")
    private int cleanupBatch = 256;

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (maxFrameBytes < 1024
                || maxFrameBytes > pageBytes
                || pageBytes > 8388608
                || retentionMs < 0
                || retentionMs > 31536000000L
                || v1RetentionMs < 0
                || v1RetentionMs > 31536000000L
                || cleanupBatch < 1
                || cleanupBatch > 4096)
            throw new IllegalArgumentException("invalid API event limits");
    }

    public ApiTaskEvents(
            ApiAccess access,
            ApiTasks tasks,
            JdbcTemplate db,
            DurableStore store,
            TransactionTemplate tx,
            TenantGovernance governance) {
        this(access, tasks, db, store, tx, governance, new ApiEventNotifications());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ApiTaskEvents(
            ApiAccess access,
            ApiTasks tasks,
            JdbcTemplate db,
            DurableStore store,
            TransactionTemplate tx,
            TenantGovernance governance,
            ApiEventNotifications notifications) {
        this.access = access;
        this.tasks = tasks;
        this.db = db;
        this.store = store;
        this.tx = tx;
        this.governance = governance;
        this.notifications = notifications;
        this.leases = new ApiStreamLeases(db, store);
    }

    public ApiEventNotifications notifications() {
        return notifications;
    }

    private TaskTelemetry.Link trace(String runId) {
        try {
            return telemetry == null ? null : telemetry.loadRun(runId);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Called only inside append's session lock / native fenced transaction. */
    public void append(String session, ServerEvent event, long at) {
        if (!NATIVE.contains(event.getType()) && !TOOLS.contains(event.getType())) return;
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("API events require native transaction");
        var found =
                db.queryForList(
                        "SELECT"
                            + " task_id,client_id,key_id,event_seq,result_status,error_code,protocol_version,revision"
                            + " FROM agent_api_task WHERE session_id=?",
                        session);
        if (found.isEmpty()) return;
        var task = found.getFirst();
        String id = (String) task.get("task_id");
        int protocol = ((Number) task.get("protocol_version")).intValue();
        if (protocol != 1 && protocol != 2)
            throw new IllegalStateException("unsupported stored task protocol");
        boolean tool = TOOLS.contains(event.getType());
        if (tool && protocol != 2) return;
        var data = new LinkedHashMap<String, Object>();
        if (protocol == 1) data.put("task_id", id);
        String type;
        if (tool) {
            var projected = tool(session, event);
            if (projected == null) return;
            data.putAll(projected);
            type =
                    "STARTED".equals(data.get("status"))
                            ? "tool.started"
                            : "COMPLETED".equals(data.get("status"))
                                    ? "tool.completed"
                                    : "tool.failed";
        } else {
            switch (event.getType()) {
                case "run.created" -> {
                    type = "task.accepted";
                    data.put("status", "QUEUED");
                }
                case "generation.started" -> {
                    type = "task.running";
                    data.put("status", "RUNNING");
                }
                case "run.requeued" -> {
                    type = "task.queued";
                    data.put("status", "QUEUED");
                }
                case "text.delta" -> {
                    type = "task.preview";
                    data.put("delta", event.getText());
                    data.put("validation", "UNVALIDATED");
                }
                case "generation.completed" -> {
                    if ("VALIDATED".equals(task.get("result_status"))) {
                        type = "task.completed";
                        data.put("status", "COMPLETED");
                        var caller = access.sessionPrincipal(session, Set.of("tasks:read"));
                        data.put(
                                "result",
                                protocol == 1
                                        ? tasks.result(caller, id)
                                        : tasks.result(caller, id, 2));
                    } else {
                        type = "task.failed";
                        data.put("status", "FAILED");
                        data.put("error", "RESULT_SCHEMA_INVALID");
                    }
                }
                case "generation.cancelled" -> {
                    boolean expired = "TASK_DEADLINE_EXCEEDED".equals(task.get("error_code"));
                    type = expired ? "task.expired" : "task.cancelled";
                    data.put("status", expired ? "EXPIRED" : "CANCELLED");
                    data.put("error", task.get("error_code"));
                }
                default -> {
                    type = "task.failed";
                    data.put("status", "FAILED");
                    data.put(
                            "error",
                            task.get("error_code") == null
                                    ? "EXECUTION_FAILED"
                                    : task.get("error_code"));
                }
            }
        }
        if (!type.equals("task.preview")) {
            String state = String.valueOf(data.getOrDefault("status", "FAILED"));
            if (tool)
                data.put(
                        "processing",
                        ProcessingMessages.component(
                                "ToolCall",
                                String.valueOf(data.get("call_id")),
                                id,
                                String.valueOf(data.get("tool")),
                                state));
            else
                data.put(
                        "processing",
                        ProcessingMessages.component("Agent", id, null, "Agent", state));
        }
        long sequence = Math.addExact(((Number) task.get("event_seq")).longValue(), 1);
        long revision = ((Number) task.get("revision")).longValue();
        if (protocol == 2 && !tool && !event.getType().equals("text.delta"))
            revision = Math.addExact(revision, 1);
        db.update(
                "UPDATE agent_api_task SET event_seq=?,revision=? WHERE task_id=?",
                sequence,
                revision,
                id);
        Map<String, Object> payload = data;
        if (protocol == 2) {
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("protocol_version", "2");
            envelope.put("event_id", id + ":" + sequence);
            envelope.put("task_id", id);
            envelope.put("sequence", Long.toString(sequence));
            envelope.put("task_revision", revision);
            envelope.put("occurred_at", at);
            envelope.put("type", type);
            envelope.put("data", data);
            payload = envelope;
        }
        db.update(
                "INSERT INTO"
                        + " agent_api_task_event(task_id,event_seq,event_type,data_json,created_at)"
                        + " VALUES(?,?,?,?,?)",
                id,
                sequence,
                type,
                access.encode(payload),
                at);
        long retention = retention(protocol);
        if (retention > 0
                && Set.of("task.completed", "task.failed", "task.cancelled", "task.expired")
                        .contains(type)) {
            Long finished =
                    db.queryForObject(
                            "SELECT r.finished_at FROM agent_run r JOIN agent_api_task t ON"
                                    + " t.run_id=r.run_id WHERE t.task_id=?",
                            Long.class,
                            id);
            if (finished != null && finished > 0)
                db.update(
                        "UPDATE agent_api_task SET events_expires_at=? WHERE task_id=? AND"
                                + " events_expires_at IS NULL",
                        Math.addExact(finished, retention),
                        id);
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        // Notification delivery is advisory; a committed task must never be
                        // reported as failed.
                        try {
                            notifications.committed(id, sequence);
                        } catch (RuntimeException ignored) {
                        }
                    }
                });
    }

    /** Resolve public identity from the fenced ledger, never from model-controlled event fields. */
    private Map<String, Object> tool(String session, ServerEvent event) {
        com.fasterxml.jackson.databind.JsonNode value;
        try {
            value = access.decode(event.getText(), com.fasterxml.jackson.databind.JsonNode.class);
        } catch (IllegalStateException malformed) {
            return null;
        }
        if (value == null || !value.isObject() || !value.path("call_id").isTextual()) return null;
        String call = value.path("call_id").asText();
        if (!call.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            return null;
        var rows =
                db.queryForList(
                        "SELECT tool_name,status,created_at,finished_at,is_write,schema_hash FROM"
                                + " agent_tool_call WHERE call_id=? AND session_id=? AND run_id=?",
                        call,
                        session,
                        event.getGenerationId());
        if (rows.isEmpty()) return null;
        var row = rows.getFirst();
        String name = (String) row.get("tool_name"), status = (String) row.get("status");
        if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}")) return null;
        var definition = access.published(session);
        if (definition == null
                || definition.protocolVersion() != 2
                || !definition.agent().allowedTools().contains(name)) return null;
        var contract =
                definition.agentTaskPolicy().tools().stream()
                        .filter(tool -> tool.name().equals(name))
                        .findFirst()
                        .orElse(null);
        int writes = ((Number) row.get("is_write")).intValue();
        // Ordinary writes remain private. Only the exact frozen isolated contract may
        // project a write-shaped ledger entry; neither its name nor native event fields grant that
        // authority.
        boolean sandbox =
                writes == 1
                        && "sandbox_execute".equals(name)
                        && contract != null
                        && contract.sandboxPolicy() != null
                        && contract.contractHash().equals(row.get("schema_hash"));
        if (writes != 0 && !sandbox
                || writes == 0 && contract != null && contract.sandboxPolicy() != null) return null;
        if ("UNKNOWN".equals(status) && !sandbox) return null;
        boolean cached = event.getType().equals("tool.reused");
        if (cached
                ? !Set.of("COMPLETED", "FAILED").contains(status)
                : !event.getType().equals("tool." + status.toLowerCase(Locale.ROOT))) return null;
        var data = new LinkedHashMap<String, Object>();
        data.put("call_id", call);
        data.put("tool", name);
        data.put("status", status);
        if (cached) data.put("cached", true);
        if (!status.equals("STARTED"))
            data.put(
                    "duration_ms",
                    Math.max(
                            0,
                            ((Number) row.get("finished_at")).longValue()
                                    - ((Number) row.get("created_at")).longValue()));
        if (status.equals("FAILED")) data.put("error", "TOOL_EXECUTION_FAILED");
        if (status.equals("UNKNOWN")) {
            data.put("error", "TOOL_OUTCOME_UNCERTAIN");
            data.put("outcome_uncertain", true);
        }
        return data;
    }

    private Map<String, Object> state(ApiAccess.Principal caller, String taskId, int protocol) {
        // A short task lock makes the floor and payload page atomic with retention cleanup.
        var rows =
                db.queryForList(
                        "SELECT event_seq,event_floor,run_id,session_id FROM agent_api_task WHERE"
                                + " task_id=? AND client_id=? AND protocol_version=? FOR UPDATE",
                        taskId,
                        caller.clientId(),
                        protocol);
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        var state = rows.getFirst();
        access.requireTaskScope(caller, (String) state.get("session_id"), "TASK_NOT_FOUND");
        state.put(
                "run_status",
                db.queryForObject(
                        "SELECT status FROM agent_run WHERE run_id=?",
                        String.class,
                        state.get("run_id")));
        return state;
    }

    private void requireCursor(Map<String, Object> state, long after) {
        if (after > ((Number) state.get("event_seq")).longValue())
            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        if (after < ((Number) state.get("event_floor")).longValue())
            throw new ApiProblem(410, "EVENT_HISTORY_EXPIRED");
    }

    private long cursor(String taskId, String value) {
        if (value == null) return 0;
        if (!value.startsWith(taskId + ":")
                || !value.substring(taskId.length() + 1).matches("[1-9][0-9]{0,18}"))
            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        try {
            return Long.parseLong(value.substring(taskId.length() + 1));
        } catch (NumberFormatException invalid) {
            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        }
    }

    public Subscription open(
            ApiAccess.Principal caller, String taskId, String lastEventId, boolean preview) {
        return open(caller, taskId, lastEventId, preview, 1);
    }

    public Subscription open(
            ApiAccess.Principal caller,
            String taskId,
            String lastEventId,
            boolean preview,
            int protocol) {
        return open(caller, taskId, lastEventId, preview, protocol, null);
    }

    public Subscription open(
            ApiAccess.Principal caller,
            String taskId,
            String lastEventId,
            boolean preview,
            int protocol,
            String consumerId) {
        // One short shared admission gate coordinates limits across Gateway replicas.
        return governance.tenant(
                "api-control:streams",
                () -> {
                    access.requireKey(caller, "tasks:read");
                    tasks.requireProtocol(caller, taskId, protocol);
                    // Match read's lease -> task lock order; an expired lease may be renewing
                    // concurrently.
                    long at = leases.prune();
                    var state = state(caller, taskId, protocol);
                    long after = cursor(taskId, lastEventId);
                    if (after > ((Number) state.get("event_seq")).longValue())
                        throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                    if (consumerId != null)
                        after = openConsumer(taskId, consumerId, preview, state);
                    requireCursor(state, after);
                    String id = leases.acquire(caller, at);
                    return new Subscription(
                            id,
                            taskId,
                            caller,
                            preview,
                            after,
                            ((Number) state.get("event_seq")).longValue(),
                            protocol,
                            consumerId,
                            trace((String) state.get("run_id")));
                });
    }

    public Batch read(Subscription subscription, long after) {
        if (after < subscription.cursor()) throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        return tx.execute(
                status -> {
                    access.requireKey(subscription.caller(), "tasks:read");
                    var clock = leases.renew(subscription);
                    var state =
                            state(
                                    subscription.caller(),
                                    subscription.taskId(),
                                    subscription.protocol());
                    long high = ((Number) state.get("event_seq")).longValue();
                    // Another connection in the same consumer group may have acknowledged
                    // a prefix since this page was requested (including after retention).
                    long position =
                            subscription.consumerId() == null
                                    ? after
                                    : Math.max(
                                            after,
                                            number(
                                                    consumerRow(
                                                            subscription.taskId(),
                                                            subscription.consumerId()),
                                                    "last_ack_seq"));
                    requireCursor(state, position);
                    // Inspect only bounded metadata first; never fetch 64 potentially large JSON
                    // bodies.
                    var entries =
                            db.query(
                                    "SELECT event_seq,event_type,OCTET_LENGTH(data_json) FROM"
                                        + " agent_api_task_event WHERE task_id=? AND event_seq>?"
                                        + " AND event_seq<=? ORDER BY event_seq LIMIT 64",
                                    (r, n) -> new Entry(r.getLong(1), r.getString(2), r.getLong(3)),
                                    subscription.taskId(),
                                    position,
                                    high);
                    long next = position, bytes = 0;
                    var selected = new ArrayList<Long>();
                    for (var entry : entries) {
                        if (!subscription.preview() && entry.type().equals("task.preview")) {
                            next = entry.sequence();
                            continue;
                        }
                        if (entry.bytes() > maxFrameBytes) {
                            if (selected.isEmpty())
                                throw new ApiProblem(413, "EVENT_FRAME_TOO_LARGE");
                            break;
                        }
                        if (bytes + entry.bytes() > pageBytes) break;
                        bytes += entry.bytes();
                        selected.add(entry.sequence());
                        next = entry.sequence();
                    }
                    List<Event> events = List.of();
                    if (!selected.isEmpty()) {
                        var parameters = new ArrayList<Object>();
                        parameters.add(subscription.taskId());
                        parameters.addAll(selected);
                        events =
                                db.query(
                                        "SELECT event_seq,event_type,data_json,created_at FROM"
                                            + " agent_api_task_event WHERE task_id=? AND event_seq"
                                            + " IN ("
                                                + String.join(
                                                        ",",
                                                        Collections.nCopies(selected.size(), "?"))
                                                + ") ORDER BY event_seq",
                                        (r, n) -> {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> data =
                                                    access.decode(
                                                            r.getString(3), LinkedHashMap.class);
                                            long createdAt = r.getLong(4),
                                                    readAt = System.nanoTime();
                                            // Both wall timestamps come from the shared database;
                                            // subsequent waiting uses monotonic time.
                                            long age =
                                                    Math.max(
                                                            0,
                                                            java.util.concurrent.TimeUnit
                                                                            .MILLISECONDS
                                                                            .toNanos(
                                                                                    clock
                                                                                                    .databaseMillis()
                                                                                            - createdAt)
                                                                    + readAt
                                                                    - clock.monotonicNanos());
                                            return new Event(
                                                    r.getLong(1),
                                                    r.getString(2),
                                                    data,
                                                    createdAt,
                                                    age,
                                                    readAt);
                                        },
                                        parameters.toArray());
                        if (subscription.consumerId() != null) {
                            long delivered = selected.getLast();
                            // Records the page offered for delivery, never business completion.
                            db.update(
                                    "UPDATE agent_api_event_consumer SET delivered_seq=CASE WHEN"
                                            + " delivered_seq<? THEN ? ELSE delivered_seq"
                                            + " END,updated_at=? WHERE task_id=? AND consumer_id=?",
                                    delivered,
                                    delivered,
                                    store.now(),
                                    subscription.taskId(),
                                    subscription.consumerId());
                        }
                    }
                    boolean terminal = TERMINAL.contains(state.get("run_status")) && next == high;
                    var visible = events;
                    Map<String, Object> snapshot = null;
                    if (terminal
                            && (visible.isEmpty()
                                    || !Set.of(
                                                    "task.completed",
                                                    "task.failed",
                                                    "task.cancelled",
                                                    "task.expired")
                                            .contains(visible.getLast().type())))
                        snapshot = snapshot(subscription);
                    else if (high == 0) snapshot = snapshot(subscription);
                    return new Batch(visible, next, terminal, snapshot, next < high);
                });
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private static void requireConsumerId(String id) {
        // A single canonical spelling also behaves identically on MySQL CI collations.
        if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,63}"))
            throw new ApiProblem(400, "INVALID_CONSUMER_ID");
    }

    /** Caller holds the task lock; all checkpoint writes and cleanup use this order. */
    private Map<String, Object> consumerRow(String taskId, String consumerId) {
        requireConsumerId(consumerId);
        var rows =
                db.queryForList(
                        "SELECT consumer_id,preview,last_ack_seq,delivered_seq FROM"
                                + " agent_api_event_consumer WHERE task_id=? AND consumer_id=? FOR"
                                + " UPDATE",
                        taskId,
                        consumerId);
        if (rows.isEmpty()) throw new ApiProblem(404, "CONSUMER_NOT_FOUND");
        return rows.getFirst();
    }

    private long openConsumer(
            String taskId, String consumerId, boolean preview, Map<String, Object> state) {
        requireConsumerId(consumerId);
        var rows =
                db.queryForList(
                        "SELECT preview,last_ack_seq FROM agent_api_event_consumer WHERE task_id=?"
                                + " AND consumer_id=? FOR UPDATE",
                        taskId,
                        consumerId);
        if (!rows.isEmpty()) {
            if (!Objects.equals(rows.getFirst().get("preview"), preview))
                throw new ApiProblem(409, "CONSUMER_OPTIONS_MISMATCH");
            return number(rows.getFirst(), "last_ack_seq");
        }
        // Registration cannot turn an already-pruned journal into reliable delivery.
        requireCursor(state, 0);
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_event_consumer WHERE task_id=?",
                        Integer.class,
                        taskId)
                >= 16) throw new ApiProblem(429, "CONSUMER_LIMITED");
        long at = store.now();
        db.update(
                "INSERT INTO"
                    + " agent_api_event_consumer(task_id,consumer_id,preview,last_ack_seq,delivered_seq,created_at,updated_at)"
                    + " VALUES(?,?,?,0,0,?,?)",
                taskId,
                consumerId,
                preview,
                at,
                at);
        return 0;
    }

    private Map<String, Object> consumerView(
            String taskId, Map<String, Object> checkpoint, Map<String, Object> state) {
        long ack = number(checkpoint, "last_ack_seq");
        var result = new LinkedHashMap<String, Object>();
        result.put("consumer_id", checkpoint.get("consumer_id"));
        result.put("preview", checkpoint.get("preview"));
        result.put("last_ack_seq", Long.toString(ack));
        result.put("last_ack_event_id", ack == 0 ? null : taskId + ":" + ack);
        result.put("delivered_seq", Long.toString(number(checkpoint, "delivered_seq")));
        result.put("event_sequence", Long.toString(number(state, "event_seq")));
        result.put(
                "min_retained_sequence",
                Long.toString(Math.addExact(number(state, "event_floor"), 1)));
        return result;
    }

    public Map<String, Object> consumer(
            ApiAccess.Principal caller, String taskId, String consumerId, int protocol) {
        return tx.execute(
                status -> {
                    access.requireKey(caller, "tasks:read");
                    tasks.requireProtocol(caller, taskId, protocol);
                    var state = state(caller, taskId, protocol);
                    return consumerView(taskId, consumerRow(taskId, consumerId), state);
                });
    }

    /** Cumulative business ACK: the application asserts durable processing through eventId. */
    public Map<String, Object> ack(
            ApiAccess.Principal caller,
            String taskId,
            String consumerId,
            String eventId,
            int protocol) {
        var observation = new AckTrace();
        try {
            var result =
                    tx.execute(
                            status -> {
                                access.requireKey(caller, "tasks:read");
                                tasks.requireProtocol(caller, taskId, protocol);
                                var state = state(caller, taskId, protocol);
                                // Only an authorized task may contribute persisted trace metadata.
                                observation.start(trace((String) state.get("run_id")));
                                observation.afterTransaction();
                                try {
                                    var checkpoint = consumerRow(taskId, consumerId);
                                    long sequence;
                                    try {
                                        sequence = cursor(taskId, eventId);
                                    } catch (ApiProblem invalid) {
                                        throw new ApiProblem(400, "INVALID_EVENT_ACK");
                                    }
                                    if (sequence <= 0
                                            || sequence > number(checkpoint, "delivered_seq")
                                            || sequence > number(state, "event_seq"))
                                        throw new ApiProblem(400, "INVALID_EVENT_ACK");
                                    boolean advanced =
                                            sequence > number(checkpoint, "last_ack_seq");
                                    if (advanced) {
                                        db.update(
                                                "UPDATE agent_api_event_consumer SET"
                                                    + " last_ack_seq=?,updated_at=? WHERE task_id=?"
                                                    + " AND consumer_id=?",
                                                sequence,
                                                store.now(),
                                                taskId,
                                                consumerId);
                                        checkpoint.put("last_ack_seq", sequence);
                                    }
                                    observation.tag("ack.sequence", Long.toString(sequence));
                                    observation.tag("ack.advanced", Boolean.toString(advanced));
                                    return consumerView(taskId, checkpoint, state);
                                } catch (RuntimeException failure) {
                                    observation.rejected();
                                    throw failure;
                                }
                            });
            if (!observation.deferred) observation.finish("committed");
            return result;
        } catch (RuntimeException failure) {
            observation.rejected();
            if (!observation.deferred) observation.finish("rejected");
            throw failure;
        }
    }

    /** ACK success belongs to the outermost transaction, not to this method's return. */
    private final class AckTrace {
        private TaskTelemetry.Observation observation;
        private boolean started, deferred, rejected;
        private final java.util.concurrent.atomic.AtomicBoolean ended =
                new java.util.concurrent.atomic.AtomicBoolean();

        void start(TaskTelemetry.Link link) {
            if (started) return;
            started = true;
            try {
                if (telemetry != null)
                    observation =
                            telemetry.start(
                                    "agent.api.ack",
                                    link == null
                                            ? new TaskTelemetry.Link("", Map.of(), 0, 0)
                                            : link);
            } catch (RuntimeException ignored) {
            }
        }

        void tag(String name, String value) {
            try {
                if (observation != null) observation.tag(name, value);
            } catch (RuntimeException ignored) {
            }
        }

        void afterTransaction() {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
            try {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCompletion(int status) {
                                finish(status == STATUS_COMMITTED ? "committed" : "rollback");
                            }
                        });
                deferred = true;
            } catch (RuntimeException unavailable) {
                finish("unobserved");
            }
        }

        void rejected() {
            if (ended.get() || rejected) return;
            rejected = true;
            start(null);
            // Consumer IDs, event input and exception messages never enter telemetry.
            try {
                if (observation != null)
                    observation.error(new IllegalStateException("ACK_REJECTED"));
            } catch (RuntimeException ignored) {
            }
        }

        void finish(String outcome) {
            if (!ended.compareAndSet(false, true)) return;
            tag("ack.outcome", outcome);
            if (outcome.equals("rollback") && !rejected)
                try {
                    if (observation != null) observation.cancelled();
                } catch (RuntimeException ignored) {
                }
            try {
                if (observation != null) observation.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private long retention(int protocol) {
        return protocol == 2 ? retentionMs : protocol == 1 ? v1RetentionMs : 0;
    }

    /** Terminal journals only. Durable consumers pin their unacknowledged suffix. */
    public int cleanup() {
        if (retentionMs == 0 && v1RetentionMs == 0) return 0;
        long at = store.now();
        // Upgrade/reenablement gives historical terminal journals a full retention window.
        var historical =
                db.queryForList(
                        """
                        SELECT t.task_id FROM agent_api_task t JOIN agent_run r ON r.run_id=t.run_id
                        WHERE t.events_pruned=0 AND t.events_expires_at IS NULL
                            AND ((t.protocol_version=2 AND ?>0) OR (t.protocol_version=1 AND ?>0))
                            AND r.status IN ('COMPLETED','FAILED','CANCELLED','RECOVERY_REQUIRED') AND r.finished_at>0
                        ORDER BY r.finished_at,t.task_id LIMIT 16
                        """,
                        String.class,
                        retentionMs,
                        v1RetentionMs);
        for (String id : historical)
            tx.execute(
                    status -> {
                        var rows =
                                db.queryForList(
                                        "SELECT"
                                            + " protocol_version,events_expires_at,events_pruned,run_id"
                                            + " FROM agent_api_task WHERE task_id=? FOR UPDATE SKIP"
                                            + " LOCKED",
                                        id);
                        if (rows.isEmpty()) return null;
                        var task = rows.getFirst();
                        long window = retention(((Number) task.get("protocol_version")).intValue());
                        if (window > 0
                                && task.get("events_expires_at") == null
                                && ((Number) task.get("events_pruned")).intValue() == 0
                                && terminalRun(task.get("run_id")))
                            db.update(
                                    "UPDATE agent_api_task SET events_expires_at=? WHERE task_id=?",
                                    Math.addExact(store.now(), window),
                                    id);
                        return null;
                    });
        var due =
                db.queryForList(
                        """
                        SELECT task_id FROM agent_api_task t WHERE events_pruned=0 AND events_expires_at<=?
                            AND ((protocol_version=2 AND ?>0) OR (protocol_version=1 AND ?>0))
                            AND NOT EXISTS (SELECT 1 FROM agent_api_event_consumer c WHERE c.task_id=t.task_id AND c.last_ack_seq<=t.event_floor)
                        ORDER BY events_expires_at,task_id LIMIT 16
                        """,
                        String.class,
                        at,
                        retentionMs,
                        v1RetentionMs);
        int removed = 0;
        for (String id : due) {
            int remaining = cleanupBatch - removed;
            if (remaining == 0) break;
            removed +=
                    tx.execute(
                            status -> {
                                var rows =
                                        db.queryForList(
                                                "SELECT"
                                                    + " protocol_version,run_id,event_seq,event_floor,events_expires_at,events_pruned"
                                                    + " FROM agent_api_task WHERE task_id=? FOR"
                                                    + " UPDATE SKIP LOCKED",
                                                id);
                                if (rows.isEmpty()) return 0;
                                var task = rows.getFirst();
                                if (retention(((Number) task.get("protocol_version")).intValue())
                                                == 0
                                        || task.get("events_expires_at") == null
                                        || ((Number) task.get("events_expires_at")).longValue() > at
                                        || ((Number) task.get("events_pruned")).intValue() != 0
                                        || !terminalRun(task.get("run_id"))) return 0;
                                long high = ((Number) task.get("event_seq")).longValue();
                                long through =
                                        db
                                                .queryForList(
                                                        "SELECT last_ack_seq FROM"
                                                                + " agent_api_event_consumer WHERE"
                                                                + " task_id=? FOR UPDATE",
                                                        Long.class,
                                                        id)
                                                .stream()
                                                .mapToLong(Long::longValue)
                                                .min()
                                                .orElse(high);
                                if (through < ((Number) task.get("event_floor")).longValue())
                                    throw new IllegalStateException(
                                            "consumer checkpoint below retained floor");
                                var sequences =
                                        db.queryForList(
                                                "SELECT event_seq FROM agent_api_task_event WHERE"
                                                        + " task_id=? AND event_seq<=? ORDER BY"
                                                        + " event_seq LIMIT ?",
                                                Long.class,
                                                id,
                                                through,
                                                remaining);
                                long floor = sequences.isEmpty() ? through : sequences.getLast();
                                int count =
                                        sequences.isEmpty()
                                                ? 0
                                                : db.update(
                                                        "DELETE FROM agent_api_task_event WHERE"
                                                                + " task_id=? AND event_seq<=?",
                                                        id,
                                                        floor);
                                db.update(
                                        "UPDATE agent_api_task SET event_floor=?,events_pruned=?"
                                                + " WHERE task_id=?",
                                        floor,
                                        floor >= high ? 1 : 0,
                                        id);
                                return count;
                            });
        }
        return removed;
    }

    private boolean terminalRun(Object run) {
        var rows = db.queryForList("SELECT status,finished_at FROM agent_run WHERE run_id=?", run);
        return !rows.isEmpty()
                && TERMINAL.contains(rows.getFirst().get("status"))
                && ((Number) rows.getFirst().get("finished_at")).longValue() > 0;
    }

    /**
     * Independent of journal demand, so slow observers cannot silently lose their admission lease.
     */
    public void renew(Subscription subscription) {
        tx.execute(
                status -> {
                    access.requireKey(subscription.caller(), "tasks:read");
                    leases.renew(subscription);
                    state(subscription.caller(), subscription.taskId(), subscription.protocol());
                    return null;
                });
    }

    private Map<String, Object> snapshot(Subscription subscription) {
        var view =
                subscription.protocol() == 1
                        ? tasks.view(subscription.caller(), subscription.taskId())
                        : tasks.view(
                                subscription.caller(),
                                subscription.taskId(),
                                subscription.protocol());
        var snapshot = new LinkedHashMap<String, Object>();
        snapshot.put("task", view);
        if ("COMPLETED".equals(view.get("status")))
            snapshot.put(
                    "result",
                    subscription.protocol() == 1
                            ? tasks.result(subscription.caller(), subscription.taskId())
                            : tasks.result(
                                    subscription.caller(),
                                    subscription.taskId(),
                                    subscription.protocol()));
        return snapshot;
    }

    public void close(Subscription subscription) {
        leases.close(subscription);
    }
}
