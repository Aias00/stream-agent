package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.access.*;

import java.util.*;

/**
 * Extra proof required only for the explicitly enabled, post-migration native cohort. Caller owns
 * the platform tenant, client and resource gates. Unknown edges pin the body. Queries deliberately
 * bound returned metadata; overflow fails closed, never truncates proof.
 */
final class ReviewContextRetentionBindings {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int EDGE_LIMIT = 4096;
    private static final Set<String> EVENTS =
            Set.of("DONE", "FAILED", "CANCELLED", "SUPERSEDED", "MERGED", "STOPPED");
    private final JdbcTemplate db;
    private final Map<String, Object> resource;
    private final String id, client;
    private final long at, floor;
    private long blocked, latest;
    private int edges;
    private boolean snapshotAccounted;

    private ReviewContextRetentionBindings(
            JdbcTemplate db, Map<String, Object> resource, long at, long floor) {
        this.db = db;
        this.resource = resource;
        this.id = (String) resource.get("resource_id");
        this.client = (String) resource.get("client_id");
        this.at = at;
        this.floor = floor;
    }

    static ContextResourceUsage.Proof inspect(
            JdbcTemplate db, Map<String, Object> resource, long at, long floor) {
        var proof = new ReviewContextRetentionBindings(db, resource, at, floor);
        proof.inspect();
        return new ContextResourceUsage.Proof(
                0, proof.blocked, proof.latest, 0, proof.snapshotAccounted);
    }

    private List<Map<String, Object>> rows(String sql, Object... args) {
        var rows = db.queryForList(sql + " LIMIT " + (EDGE_LIMIT + 1), args);
        if ((edges += rows.size()) > EDGE_LIMIT)
            throw new IllegalStateException("context retention proof overflow");
        return rows;
    }

    private static long n(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number v ? v.longValue() : 0;
    }

    private boolean scope(Map<String, Object> row) {
        return client.equals(row.get("client_id"))
                && Objects.equals(resource.get("business_tenant"), row.get("business_tenant"))
                && Objects.equals(resource.get("business_subject"), row.get("business_subject"));
    }

    private void pin() {
        blocked++;
    }

    private void inspect() {
        if (!Objects.equals(
                        resource.get("tenant_hash"),
                        ApiAccess.hash((String) resource.get("business_tenant")))
                || !Objects.equals(
                        resource.get("subject_hash"),
                        ApiAccess.hash((String) resource.get("business_subject")))) pin();
        var tasks =
                rows(
                        "SELECT t.*,r.created_at AS run_created_at,r.status AS"
                            + " run_status,r.finished_at,r.lease_until,r.session_id AS run_session"
                            + " FROM agent_api_task_context b LEFT JOIN agent_api_task t ON"
                            + " t.task_id=b.task_id LEFT JOIN agent_run r ON r.run_id=t.run_id"
                            + " WHERE b.resource_id=?",
                        id);
        for (var task : tasks) checkTask(task);
        // A provenance edge without its admission receipt is not proof of an unused resource.
        for (var run :
                rows(
                        "SELECT c.run_id FROM agent_run_context c WHERE c.provenance LIKE ?",
                        "%" + id + "%"))
            if (tasks.stream().noneMatch(t -> Objects.equals(t.get("run_id"), run.get("run_id"))))
                pin();
        for (var w :
                rows(
                        "SELECT w.* FROM agent_api_workflow_context b LEFT JOIN agent_api_workflow"
                                + " w ON w.workflow_id=b.workflow_id WHERE b.resource_id=?",
                        id)) if (!scope(w) || n(w, "created_at") <= floor) pin();
        for (var w :
                rows(
                        "SELECT w.* FROM agent_api_workflow w WHERE w.plan_json LIKE ? OR"
                                + " w.execution_input_json LIKE ?",
                        "%" + id + "%",
                        "%" + id + "%"))
            if (!scope(w)
                    || n(w, "created_at") <= floor
                    || !Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED")
                            .contains(w.get("status"))
                    || n(w, "finished_at") <= 0) pin();
        if (!rows(
                        "SELECT v.event_id FROM agent_review_evidence v LEFT JOIN"
                            + " agent_review_event e ON e.event_id=v.event_id WHERE e.event_id IS"
                            + " NULL AND (v.refs_json LIKE ? OR v.comparison_json LIKE ?)",
                        "%" + id + "%",
                        "%" + id + "%")
                .isEmpty()) pin();
        var snapshots = rows("SELECT * FROM agent_resource_snapshot WHERE resource_id=?", id);
        for (var s : snapshots)
            if (!client.equals(s.get("client_id"))
                    || !"git".equals(s.get("source_kind"))
                    || !Objects.toString(s.get("source_version"), "").matches("[a-f0-9]{40,64}")
                    || !Objects.toString(s.get("source_fingerprint"), "").matches("[a-f0-9]{64}"))
                pin();

        // Match immutable refs AND the deterministic upload keys used before refs_json is
        // committed.
        // Reading event snapshot contents is unnecessary; only a boolean edge indicator is
        // selected.
        var events =
                rows(
                        "SELECT"
                            + " e.event_id,e.scope_key,e.state,e.import_id,e.created_at,e.updated_at,e.lease_until,e.work_id,e.task_id,p.client_id,p.business_tenant,p.business_subject,v.refs_json,v.comparison_json,CASE"
                            + " WHEN e.snapshot_json LIKE ? THEN 1 ELSE 0 END AS snapshot_edge FROM"
                            + " agent_review_event e LEFT JOIN agent_review_repository p ON"
                            + " p.scope_key=e.scope_key AND p.repository=e.repository LEFT JOIN"
                            + " agent_review_evidence v ON v.event_id=e.event_id WHERE"
                            + " p.client_id=? OR v.refs_json LIKE ? OR v.comparison_json LIKE ? OR"
                            + " e.snapshot_json LIKE ?",
                        "%" + id + "%",
                        client,
                        "%" + id + "%",
                        "%" + id + "%",
                        "%" + id + "%");
        for (var e : events) {
            boolean edge = n(e, "snapshot_edge") > 0;
            if (edge) pin(); // Unstructured immutable snapshot edges have no proven version/owner.
            boolean explicit = false;
            try {
                if (e.get("refs_json") != null) {
                    JsonNode values = JSON.readTree((String) e.get("refs_json"));
                    if (!values.isArray()) throw new IllegalArgumentException();
                    for (var ref : values) {
                        // Validate the whole scoped ledger; a malformed edge cannot prove absence.
                        new ContextResources.Ref(
                                ref.path("resource_id").textValue(),
                                ref.path("revision").asLong(),
                                ref.path("sha256").textValue());
                        if (id.equals(ref.path("resource_id").asText())) {
                            edge = true;
                            explicit = true;
                            if (n(resource, "revision") != ref.path("revision").asLong()
                                    || !resource.get("sha256").equals(ref.path("sha256").asText()))
                                pin();
                        }
                    }
                    JsonNode comparison = JSON.readTree((String) e.get("comparison_json"));
                    if (!comparison.isObject()) throw new IllegalArgumentException();
                    edge |= mentions(comparison);
                }
            } catch (Exception malformed) {
                pin();
            }
            String event = (String) e.get("event_id");
            edge |= uploadKey("review-evidence:" + event);
            for (String field : List.of("base_sha", "head_sha"))
                edge |=
                        uploadKey(
                                "resource.snapshot."
                                        + ApiAccess.hash("review-resource:" + event + ":" + field));
            if (!edge) continue;
            // Only admitted Task/Workflow bindings select the one-hour terminal window.
            // A terminal preparation ledger without a Task remains an orphan (24-hour grace).
            snapshotAccounted |= explicit;
            latest = Math.max(latest, n(e, "updated_at"));
            if (!scope(e)
                    || e.get("import_id") != null
                    || n(e, "created_at") <= floor
                    || !EVENTS.contains(e.get("state"))
                    || n(e, "lease_until") > at
                    || n(e, "updated_at") <= 0
                    || n(e, "updated_at") > at) pin();
            if (!rows(
                            "SELECT event_id FROM agent_review_preparation_failure WHERE event_id=?"
                                    + " AND status<>'RESOLVED'",
                            event)
                    .isEmpty()) pin();
            if (!rows(
                            "SELECT event_id FROM agent_review_recovery WHERE event_id=? AND"
                                    + " status<>'RESOLVED'",
                            event)
                    .isEmpty()) pin();
            if (!rows(
                            "SELECT delivery_id FROM agent_review_delivery WHERE event_id=? AND"
                                    + " state<>'PUBLISHED'",
                            event)
                    .isEmpty()) pin();
            if (!rows(
                            "SELECT event_id FROM agent_review_followup WHERE event_id=? AND state"
                                + " NOT IN"
                                + " ('NOT_NEEDED','DEADLINE_LIMITED','SUPERSEDED','CI_REFRESHED','SOURCE_CLOSED','ENQUEUED','CANCELLED')",
                            event)
                    .isEmpty()) pin();
            if (e.get("work_id") != null) checkWork((String) e.get("work_id"));
            if (e.get("task_id") != null
                    && tasks.stream().noneMatch(t -> e.get("task_id").equals(t.get("task_id"))))
                pin();
            if (Set.of("DONE", "FAILED").contains(e.get("state")) && e.get("task_id") == null)
                pin();
            for (var x : rows("SELECT task_id FROM agent_review_execution WHERE event_id=?", event))
                if (tasks.stream()
                        .noneMatch(t -> Objects.equals(x.get("task_id"), t.get("task_id")))) pin();
        }
        // Unbound snapshot receipts may be half-prepared/HELD. Never infer orphanhood from age.
        if (!snapshots.isEmpty() && !snapshotAccounted) pin();
        // Archive is immutable independent evidence. Its body is never changed by this cleanup.
        for (var a :
                rows(
                        "SELECT a.*,e.event_id AS owner_event FROM agent_review_resource_archive a"
                                + " LEFT JOIN agent_review_event e ON e.event_id=a.event_id WHERE"
                                + " a.resource_id=?",
                        id)) pin(); // Independent immutable archive binding remains authoritative.
    }

    private boolean mentions(JsonNode node) {
        if (node.isTextual()) return id.equals(node.textValue());
        for (var child : node) if (mentions(child)) return true;
        return false;
    }

    private boolean uploadKey(String key) {
        String tenant = (String) resource.get("business_tenant"),
                subject = (String) resource.get("business_subject");
        String scoped = "context.upload\n" + key;
        if (!tenant.isEmpty())
            scoped =
                    "business-scope-v1\n"
                            + tenant.length()
                            + ":"
                            + tenant
                            + subject.length()
                            + ":"
                            + subject
                            + "\n"
                            + scoped;
        return ApiAccess.hash(scoped).equals(resource.get("idempotency_hash"));
    }

    private void checkTask(Map<String, Object> task) {
        String taskId = (String) task.get("task_id"), run = (String) task.get("run_id");
        if (taskId == null
                || !client.equals(task.get("client_id"))
                || n(task, "created_at") <= floor
                || n(task, "run_created_at") <= floor
                || run == null) {
            pin();
            return;
        }
        var scopes =
                rows(
                        "SELECT client_id,business_tenant,business_subject FROM"
                                + " agent_api_session_scope WHERE session_id=?",
                        task.get("session_id"));
        if (scopes.isEmpty()) {
            if (!"".equals(resource.get("business_tenant"))
                    || !"".equals(resource.get("business_subject"))) pin();
        } else if (scopes.size() != 1 || !scope(scopes.getFirst())) pin();
        for (var w :
                rows(
                        "SELECT w.* FROM agent_api_workflow_node n LEFT JOIN agent_api_workflow w"
                                + " ON w.workflow_id=n.workflow_id WHERE n.task_id=?",
                        taskId))
            if (!scope(w)
                    || !Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED")
                            .contains(w.get("status"))
                    || n(w, "finished_at") <= 0
                    || n(w, "created_at") <= floor) pin();
        for (var work :
                rows(
                        "SELECT work_id FROM agent_work_attempt WHERE task_id=? UNION SELECT"
                                + " work_id FROM agent_work_input WHERE task_id=?",
                        taskId,
                        taskId)) checkWork((String) work.get("work_id"));
        if (!rows(
                        "SELECT operation_id FROM agent_delivery_tool_call WHERE task_id=? AND"
                                + " status<>'COMPLETED'",
                        taskId)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT run_id FROM agent_tool_call WHERE run_id=? AND status NOT IN"
                                + " ('COMPLETED','FAILED','CANCELLED','REJECTED')",
                        run)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT run_id FROM agent_sandbox_execution WHERE run_id=? AND"
                                + " status<>'CLEANED'",
                        run)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT run_id FROM agent_run_attempt WHERE run_id=? AND (finished_at<=0 OR"
                                + " status NOT IN ('COMPLETED','FAILED','CANCELLED'))",
                        run)
                .isEmpty()) pin();
    }

    private void checkWork(String id) {
        var parents = rows("SELECT * FROM agent_work_item WHERE work_id=?", id);
        if (parents.size() != 1
                || !scope(parents.getFirst())
                || n(parents.getFirst(), "created_at") <= floor
                || !Set.of("OPEN", "ENDED").contains(parents.getFirst().get("status"))) {
            pin();
            return;
        }
        if (!rows(
                        "SELECT attention_id FROM agent_work_attention WHERE work_id=? AND state"
                                + " NOT IN ('RESOLVED','CANCELLED')",
                        id)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT input_id FROM agent_work_input WHERE work_id=? AND state NOT IN"
                                + " ('PROCESSED','IGNORED')",
                        id)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT work_id FROM agent_work_recovery WHERE work_id=? AND"
                                + " status<>'RESOLVED'",
                        id)
                .isEmpty()) pin();
        if (!rows(
                        "SELECT wakeup_id FROM agent_work_wakeup WHERE work_id=? AND status NOT IN"
                                + " ('CANCELLED','FIRED')",
                        id)
                .isEmpty()) pin();
        // Any unfinished/missing report or dangling task on a shared WorkItem pins all its bodies.
        if (!rows(
                        "SELECT a.attempt_id FROM agent_work_attempt a LEFT JOIN agent_api_task t"
                            + " ON t.task_id=a.task_id LEFT JOIN agent_run r ON r.run_id=t.run_id"
                            + " WHERE a.work_id=? AND (t.task_id IS NULL OR r.run_id IS NULL OR"
                            + " r.session_id<>t.session_id OR r.status NOT IN"
                            + " ('COMPLETED','FAILED','CANCELLED') OR r.finished_at<=0 OR"
                            + " r.lease_until>? OR NOT EXISTS(SELECT 1 FROM agent_work_report p"
                            + " WHERE p.attempt_id=a.attempt_id))",
                        id,
                        at)
                .isEmpty()) pin();
    }
}
