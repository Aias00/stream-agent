package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;
import org.streamagent.domain.access.ApiTaskEvents.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Read-only parent journal projection and optional durable business checkpoints. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ExecutionTaskEvents implements TaskEventSource {
    private record Entry(long sequence, String type, long bytes) {}

    private static final Set<String> TERMINAL =
            Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED");
    private final ApiAccess access;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final TransactionTemplate tx;
    private final TenantGovernance governance;
    private final ApiEventNotifications notifications;
    private final ApiStreamLeases leases;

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

    @org.springframework.beans.factory.annotation.Value("${agent.api.events.cleanup-batch:256}")
    private int cleanupBatch = 256;

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (maxFrameBytes < 1024
                || maxFrameBytes > pageBytes
                || pageBytes > 8388608
                || retentionMs < 0
                || retentionMs > 31536000000L
                || cleanupBatch < 1
                || cleanupBatch > 4096)
            throw new IllegalArgumentException("invalid execution event limits");
    }

    public ExecutionTaskEvents(
            ApiAccess access,
            JdbcTemplate db,
            DurableStore store,
            TransactionTemplate tx,
            TenantGovernance governance) {
        this(access, db, store, tx, governance, new ApiEventNotifications());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ExecutionTaskEvents(
            ApiAccess access,
            JdbcTemplate db,
            DurableStore store,
            TransactionTemplate tx,
            TenantGovernance governance,
            ApiEventNotifications notifications) {
        this.access = access;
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

    private static void requireProtocol(int protocol) {
        if (protocol != 3 && protocol != 2) throw new ApiProblem(404, "TASK_NOT_FOUND");
    }

    private Map<String, Object> state(ApiAccess.Principal caller, String taskId, int protocol) {
        requireProtocol(protocol);
        if (taskId == null || !taskId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "TASK_NOT_FOUND");
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_workflow WHERE workflow_id=? AND client_id=? AND "
                                + (protocol == 2
                                        ? "batch_mode=TRUE"
                                        : "execution_definition_json IS NOT NULL")
                                + " FOR UPDATE",
                        taskId,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        access.requireWorkflowScope(caller, rows.getFirst(), "TASK_NOT_FOUND");
        return rows.getFirst();
    }

    private TaskTelemetry.Link trace(Map<String, Object> row) {
        String id = (String) row.get("workflow_id"),
                client = (String) row.get("client_id"),
                mode = (String) row.get("execution_mode");
        var tags = new LinkedHashMap<String, String>();
        tags.put("api.task_id", id);
        tags.put("api.client_id", client);
        tags.put("api.protocol_version", ApiWorkflows.isBatch(row) ? "2" : "3");
        tags.put("workflow.id", id);
        tags.put("execution.mode", mode);
        tags.put("langfuse.trace.metadata.workflow_id", id);
        tags.put("langfuse.observation.metadata.workflow_id", id);
        tags.put("langfuse.observation.metadata.execution_mode", mode);
        long created = number(row, "created_at");
        return new TaskTelemetry.Link((String) row.get("trace_parent"), tags, created, created);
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
            ApiAccess.Principal caller,
            String taskId,
            String lastEventId,
            boolean preview,
            int protocol,
            String consumerId) {
        requireProtocol(protocol);
        if (preview) throw new ApiProblem(400, "PREVIEW_UNSUPPORTED");
        // The same lease table and Gateway identity cover every transport and API version.
        return governance.tenant(
                "api-control:streams",
                () -> {
                    access.requireKey(caller, "tasks:read");
                    requireProtocol(protocol);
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
                            trace(state));
                });
    }

    public Batch read(Subscription subscription, long after) {
        if (after < subscription.cursor()) throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        return tx.execute(
                status -> {
                    requireProtocol(subscription.protocol());
                    if (subscription.preview()) throw new ApiProblem(400, "PREVIEW_UNSUPPORTED");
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
                                        + " agent_execution_event WHERE task_id=? AND event_seq>?"
                                        + " AND event_seq<=? ORDER BY event_seq LIMIT 64",
                                    (r, n) -> new Entry(r.getLong(1), r.getString(2), r.getLong(3)),
                                    subscription.taskId(),
                                    position,
                                    high);
                    long next = position, bytes = 0;
                    var selected = new ArrayList<Long>();
                    for (var entry : entries) {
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
                                            + " agent_execution_event WHERE task_id=? AND event_seq"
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
                                    "UPDATE agent_execution_event_consumer SET delivered_seq=CASE"
                                            + " WHEN delivered_seq<? THEN ? ELSE delivered_seq"
                                            + " END,updated_at=? WHERE task_id=? AND consumer_id=?",
                                    delivered,
                                    delivered,
                                    store.now(),
                                    subscription.taskId(),
                                    subscription.consumerId());
                        }
                    }
                    boolean terminal = TERMINAL.contains(state.get("status")) && next == high;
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
                        snapshot = snapshot(state);
                    else if (high == 0) snapshot = snapshot(state);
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
                            + " agent_execution_event_consumer WHERE task_id=? AND consumer_id=?"
                            + " FOR UPDATE",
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
                        "SELECT preview,last_ack_seq FROM agent_execution_event_consumer WHERE"
                                + " task_id=? AND consumer_id=? FOR UPDATE",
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
                        "SELECT COUNT(*) FROM agent_execution_event_consumer WHERE task_id=?",
                        Integer.class,
                        taskId)
                >= 16) throw new ApiProblem(429, "CONSUMER_LIMITED");
        long at = store.now();
        db.update(
                "INSERT INTO"
                    + " agent_execution_event_consumer(task_id,consumer_id,preview,last_ack_seq,delivered_seq,created_at,updated_at)"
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
                    requireProtocol(protocol);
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
                                requireProtocol(protocol);
                                var state = state(caller, taskId, protocol);
                                // Only an authorized task may contribute persisted trace metadata.
                                observation.start(trace(state));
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
                                                "UPDATE agent_execution_event_consumer SET"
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

    /**
     * Parent then consumer locking matches journal writes; no client/tenant locks are acquired
     * here.
     */
    public int cleanup() {
        if (retentionMs == 0) return 0;
        long at = store.now();
        var historical =
                db.queryForList(
                        "SELECT workflow_id FROM agent_api_workflow WHERE"
                                + " (execution_definition_json IS NOT NULL OR batch_mode=TRUE) AND"
                                + " events_pruned=0 AND events_expires_at IS NULL AND status IN"
                                + " ('COMPLETED','FAILED','CANCELLED','EXPIRED') AND finished_at>0"
                                + " ORDER BY finished_at,workflow_id LIMIT 16",
                        String.class);
        for (String id : historical)
            tx.execute(
                    status -> {
                        var rows =
                                db.queryForList(
                                        "SELECT status,finished_at,events_expires_at,events_pruned"
                                                + " FROM agent_api_workflow WHERE workflow_id=? AND"
                                                + " (execution_definition_json IS NOT NULL OR"
                                                + " batch_mode=TRUE) FOR UPDATE SKIP LOCKED",
                                        id);
                        if (rows.isEmpty()) return null;
                        var task = rows.getFirst();
                        if (terminal(task)
                                && task.get("events_expires_at") == null
                                && number(task, "events_pruned") == 0)
                            db.update(
                                    "UPDATE agent_api_workflow SET events_expires_at=? WHERE"
                                            + " workflow_id=?",
                                    Math.addExact(store.now(), retentionMs),
                                    id);
                        return null;
                    });
        var due =
                db.queryForList(
                        "SELECT workflow_id FROM agent_api_workflow t WHERE"
                            + " (execution_definition_json IS NOT NULL OR batch_mode=TRUE) AND"
                            + " events_pruned=0 AND events_expires_at<=? AND NOT EXISTS (SELECT 1"
                            + " FROM agent_execution_event_consumer c WHERE c.task_id=t.workflow_id"
                            + " AND c.last_ack_seq<=t.event_floor) ORDER BY"
                            + " events_expires_at,workflow_id LIMIT 16",
                        String.class,
                        at);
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
                                                    + " status,finished_at,event_seq,event_floor,events_expires_at,events_pruned"
                                                    + " FROM agent_api_workflow WHERE workflow_id=?"
                                                    + " AND (execution_definition_json IS NOT NULL"
                                                    + " OR batch_mode=TRUE) FOR UPDATE SKIP LOCKED",
                                                id);
                                if (rows.isEmpty()) return 0;
                                var task = rows.getFirst();
                                if (task.get("events_expires_at") == null
                                        || number(task, "events_expires_at") > at
                                        || number(task, "events_pruned") != 0
                                        || !terminal(task)) return 0;
                                long high = number(task, "event_seq");
                                long through =
                                        db
                                                .queryForList(
                                                        "SELECT last_ack_seq FROM"
                                                                + " agent_execution_event_consumer"
                                                                + " WHERE task_id=? FOR UPDATE",
                                                        Long.class,
                                                        id)
                                                .stream()
                                                .mapToLong(Long::longValue)
                                                .min()
                                                .orElse(high);
                                if (through < number(task, "event_floor"))
                                    throw new IllegalStateException(
                                            "consumer checkpoint below retained floor");
                                var sequences =
                                        db.queryForList(
                                                "SELECT event_seq FROM agent_execution_event WHERE"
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
                                                        "DELETE FROM agent_execution_event WHERE"
                                                                + " task_id=? AND event_seq<=?",
                                                        id,
                                                        floor);
                                db.update(
                                        "UPDATE agent_api_workflow SET"
                                            + " event_floor=?,events_pruned=? WHERE workflow_id=?",
                                        floor,
                                        floor >= high ? 1 : 0,
                                        id);
                                return count;
                            });
        }
        return removed;
    }

    private static boolean terminal(Map<String, Object> row) {
        return TERMINAL.contains(row.get("status"))
                && row.get("finished_at") != null
                && number(row, "finished_at") > 0;
    }

    public void renew(Subscription subscription) {
        tx.execute(
                status -> {
                    requireProtocol(subscription.protocol());
                    access.requireKey(subscription.caller(), "tasks:read");
                    leases.renew(subscription);
                    state(subscription.caller(), subscription.taskId(), subscription.protocol());
                    return null;
                });
    }

    private Map<String, Object> snapshot(Map<String, Object> row) {
        // Read only the public projection, independently of whether orchestration is enabled.
        // Caller already owns the parent lock; child locks preserve the writer's lock order.
        String id = (String) row.get("workflow_id");
        var published =
                ApiWorkflows.isBatch(row)
                        ? null
                        : access.decode(
                                        (String) row.get("execution_definition_json"),
                                        ExecutionDefinitions.Definition.class)
                                .publication();
        var visible = new LinkedHashMap<String, Object>();
        visible.put("id", id);
        visible.put("protocol_version", published == null ? "2" : "3");
        visible.put("status", row.get("status"));
        visible.put("revision", row.get("revision"));
        visible.put("mode", published == null ? "BATCH" : published.mode().name());
        if (published != null) {
            visible.put("capability_id", published.id());
            visible.put("capability_version", published.version());
        }
        visible.put("error", row.get("error_code"));
        var nodes = new ArrayList<Map<String, Object>>();
        for (var node :
                db.queryForList(
                        "SELECT"
                            + " node_id,status,task_id,node_kind,round_no,definition_json,source_path,skip_reason,interaction_id,interaction_expires_at"
                            + " FROM agent_api_workflow_node WHERE workflow_id=? ORDER BY ordinal"
                            + " FOR UPDATE",
                        id)) nodes.add(ExecutionEventJournal.nodeProjection(id, node, access));
        if (published != null) visible.put("nodes", List.copyOf(nodes));
        else {
            var progress =
                    new LinkedHashMap<>(
                            ProcessingMessages.plan(id, String.valueOf(row.get("status")), nodes));
            progress.remove("tasks");
            visible.put("processing", progress);
        }
        visible.put("links", ExecutionEventJournal.links(id, published == null));
        long high = number(row, "event_seq");
        visible.put("event_sequence", Long.toString(high));
        visible.put("last_event_id", high == 0 ? null : id + ":" + high);
        visible.put(
                "min_retained_sequence",
                Long.toString(Math.addExact(number(row, "event_floor"), 1)));
        visible.put("events_expires_at", row.get("events_expires_at"));
        return Map.of("task", visible);
    }

    public void close(Subscription subscription) {
        leases.close(subscription);
    }
}
