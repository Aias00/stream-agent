package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Public parent/node progress, committed atomically with the SQL orchestration state. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ExecutionEventJournal {
    private static final Set<String> TERMINAL =
            Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED");
    private static final Set<String> NODE_STATES =
            Set.of(
                    "WAITING",
                    "DISPATCHED",
                    "COMPLETED",
                    "FAILED",
                    "CANCELLED",
                    "EXPIRED",
                    "SKIPPED",
                    "AWAITING_INPUT");
    private final JdbcTemplate db;
    private final ApiAccess access;
    private final DurableStore store;
    private final ApiEventNotifications notifications;

    @Value("${agent.api.events.retention-ms:604800000}")
    private long retentionMs = 604800000;

    public ExecutionEventJournal(
            JdbcTemplate db,
            ApiAccess access,
            DurableStore store,
            ApiEventNotifications notifications) {
        this.db = db;
        this.access = access;
        this.store = store;
        this.notifications = notifications;
    }

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (retentionMs < 0 || retentionMs > 31536000000L)
            throw new IllegalArgumentException("invalid execution event retention");
    }

    /** Only the creating transaction calls this, after inserting every initial node. */
    public void createdLocked(String id) {
        capture(id, true);
    }

    /**
     * Caller holds tenant/client/parent locks; this method never creates a separate transaction.
     */
    public void captureLocked(String id) {
        capture(id, false);
    }

    private record Pending(String type, Map<String, Object> data) {}

    private void capture(String id, boolean created) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("execution events require the parent transaction");
        var rows =
                db.queryForList(
                        "SELECT"
                            + " workflow_id,status,revision,error_code,event_seq,event_projection_json,execution_definition_json,batch_mode,finished_at,events_expires_at"
                            + " FROM agent_api_workflow WHERE workflow_id=? FOR UPDATE",
                        id);
        if (rows.isEmpty()) throw new IllegalStateException("execution parent missing");
        var row = rows.getFirst();
        if (row.get("execution_definition_json") == null && !ApiWorkflows.isBatch(row)) return;
        var current = projection(id, row);
        String encoded = access.encode(current);
        JsonNode previous =
                row.get("event_projection_json") == null
                        ? null
                        : access.decode((String) row.get("event_projection_json"), JsonNode.class);
        JsonNode next = access.decode(encoded, JsonNode.class);
        if (next.equals(previous)) return;
        long sequence = ((Number) row.get("event_seq")).longValue();
        var pending = new ArrayList<Pending>();
        String status = (String) row.get("status");
        boolean first = previous == null;
        if (first && !ApiWorkflows.isBatch(row) && (!created || sequence != 0)) {
            var baseline = new LinkedHashMap<>(current);
            baseline.put("baseline", true);
            pending.add(new Pending("task.snapshot", baseline));
        } else {
            boolean statusChanged = first || !status.equals(previous.path("status").asText());
            // A terminal event is always last, after all child progress in this transaction.
            if (statusChanged && !TERMINAL.contains(status))
                pending.add(new Pending(taskType(status), taskData(id, row)));
            var priorNodes = new HashMap<String, JsonNode>();
            if (previous != null)
                for (var node : previous.path("nodes"))
                    priorNodes.put(node.path("id").asText(), node);
            for (var node : next.path("nodes"))
                if (!node.equals(priorNodes.get(node.path("id").asText()))) {
                    String nodeStatus = node.path("status").asText();
                    if (!NODE_STATES.contains(nodeStatus))
                        throw new IllegalStateException("invalid public node status");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = access.decode(node.toString(), Map.class);
                    pending.add(new Pending("node." + nodeStatus.toLowerCase(Locale.ROOT), data));
                }
            if (statusChanged && TERMINAL.contains(status))
                pending.add(new Pending(taskType(status), taskData(id, row)));
        }
        long at = store.now(), revision = ((Number) row.get("revision")).longValue();
        for (var event : pending) {
            sequence = Math.addExact(sequence, 1);
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("protocol_version", ApiWorkflows.isBatch(row) ? "2" : "3");
            envelope.put("event_id", id + ":" + sequence);
            envelope.put("task_id", id);
            envelope.put("sequence", Long.toString(sequence));
            envelope.put("task_revision", revision);
            var data = new LinkedHashMap<>(event.data());
            if (event.type().startsWith("node.")) data.put("plan", current.get("processing"));
            else data.put("processing", current.get("processing"));
            envelope.put("occurred_at", at);
            envelope.put("type", event.type());
            envelope.put("data", data);
            db.update(
                    "INSERT INTO"
                        + " agent_execution_event(task_id,event_seq,event_type,data_json,created_at)"
                        + " VALUES(?,?,?,?,?)",
                    id,
                    sequence,
                    event.type(),
                    access.encode(envelope),
                    at);
        }
        db.update(
                "UPDATE agent_api_workflow SET event_seq=?,event_projection_json=? WHERE"
                        + " workflow_id=?",
                sequence,
                encoded,
                id);
        if (TERMINAL.contains(status) && retentionMs > 0 && row.get("events_expires_at") == null) {
            long finished = ((Number) row.get("finished_at")).longValue();
            if (finished > 0)
                db.update(
                        "UPDATE agent_api_workflow SET events_expires_at=? WHERE workflow_id=? AND"
                                + " events_expires_at IS NULL",
                        Math.addExact(finished, retentionMs),
                        id);
        }
        if (!pending.isEmpty()) {
            long committed = sequence;
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            try {
                                notifications.committed(id, committed);
                            } catch (RuntimeException ignored) {
                                /* SQL replay and periodic reads recover lost hints. */
                            }
                        }
                    });
        }
    }

    private String taskType(String status) {
        return switch (status) {
            case "QUEUED" -> "task.accepted";
            case "RUNNING" -> "task.running";
            case "COMPLETED", "FAILED", "CANCELLED", "EXPIRED" ->
                    "task." + status.toLowerCase(Locale.ROOT);
            default -> throw new IllegalStateException("invalid public execution status");
        };
    }

    private Map<String, Object> taskData(String id, Map<String, Object> row) {
        var data = new LinkedHashMap<String, Object>();
        data.put("status", row.get("status"));
        data.put("error", row.get("error_code"));
        data.put("links", links(id, ApiWorkflows.isBatch(row)));
        return data;
    }

    private Map<String, Object> projection(String id, Map<String, Object> row) {
        var current = new LinkedHashMap<>(taskData(id, row));
        var nodes = new ArrayList<Map<String, Object>>();
        for (var node :
                db.queryForList(
                        "SELECT"
                            + " node_id,status,task_id,node_kind,round_no,definition_json,source_path,skip_reason,interaction_id,interaction_expires_at,attempt_no,next_attempt_at,error_code"
                            + " FROM agent_api_workflow_node WHERE workflow_id=? ORDER BY ordinal"
                            + " FOR UPDATE",
                        id)) nodes.add(nodeProjection(id, node, access));
        current.put("nodes", nodes);
        var progress =
                new LinkedHashMap<>(
                        ProcessingMessages.plan(id, String.valueOf(row.get("status")), nodes));
        if (ApiWorkflows.isBatch(row)) progress.remove("tasks");
        current.put("processing", progress);
        return current;
    }

    /** One allowlisted shape for task snapshots and durable/replayed progress events. */
    public static Map<String, Object> nodeProjection(
            String workflowId, Map<String, Object> node, ApiAccess access) {
        boolean human = "HUMAN_INPUT".equals(node.get("node_kind"));
        Integer protocol =
                human
                        ? null
                        : access.decode(
                                        (String) node.get("definition_json"),
                                        ApiAccess.Definition.class)
                                .protocolVersion();
        String task = (String) node.get("task_id"), path = "/api/v" + protocol + "/tasks/" + task;
        var item = new LinkedHashMap<String, Object>();
        item.put("id", node.get("node_id"));
        item.put("status", node.get("status"));
        item.put("task_id", task);
        if (node.containsKey("attempt_no")) {
            item.put("attempt", node.get("attempt_no"));
            item.put("next_attempt_at", node.get("next_attempt_at"));
            item.put("error", node.get("error_code"));
        }
        item.put("protocol_version", protocol);
        item.put("kind", node.get("node_kind"));
        item.put("round", node.get("round_no"));
        for (String field :
                List.of("source_path", "skip_reason", "interaction_id", "interaction_expires_at"))
            if (node.get(field) != null) item.put(field, node.get(field));
        if (!human) {
            var definition =
                    access.decode((String) node.get("definition_json"), ApiAccess.Definition.class);
            item.put("name", definition.agent().name());
            item.put(
                    "processing",
                    ProcessingMessages.component(
                            "DELEGATE".equals(node.get("node_kind")) ? "SubAgentCall" : "Agent",
                            workflowId + ":" + node.get("node_id"),
                            workflowId,
                            definition.agent().name(),
                            String.valueOf(node.get("status"))));
        }
        if (human && node.get("interaction_id") != null)
            item.put(
                    "links",
                    Map.of(
                            "interaction",
                            "/api/v3/tasks/"
                                    + workflowId
                                    + "/interactions/"
                                    + node.get("interaction_id")));
        else
            item.put(
                    "links",
                    task == null
                            ? Map.of()
                            : Map.of(
                                    "self",
                                    path,
                                    "result",
                                    path + "/result",
                                    "events",
                                    path + "/events",
                                    "websocket_events",
                                    path + "/events/ws"));
        return item;
    }

    public static Map<String, String> links(String id, boolean batch) {
        if (batch) {
            String path = "/api/v2/workflows/" + id;
            return Map.of("self", path, "result", path + "/result", "events", path + "/events");
        }
        return links(id);
    }

    public static Map<String, String> links(String id) {
        String path = "/api/v3/tasks/" + id;
        return Map.of(
                "self",
                path,
                "result",
                path + "/result",
                "events",
                path + "/events",
                "websocket_events",
                path + "/events/ws");
    }
}
