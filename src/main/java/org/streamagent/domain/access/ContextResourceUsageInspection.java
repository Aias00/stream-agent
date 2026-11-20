package org.streamagent.domain.access;

import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Shared platform proofs, independent of review schema/providers. Missing or unrecognised edges
 * pin. Caller owns tenant/client/resource gates. LIMIT+1 rejects overflow instead of truncating
 * proof.
 */
final class ContextResourceUsageInspection {
    private static final int LIMIT = 4096;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final Set<String> WORKFLOWS =
            Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED");
    private final JdbcTemplate db;
    private final Map<String, Object> row;
    private final Resource resource;
    private final long at, floor;
    private long refs, blocked, latest;
    private int edges;
    private int outcomes;
    private final Set<String> tasks = new HashSet<>(),
            works = new HashSet<>(),
            workflows = new HashSet<>();

    private ContextResourceUsageInspection(
            JdbcTemplate db, Map<String, Object> resource, long at, long floor) {
        this.db = db;
        this.row = resource;
        this.resource = Resource.from(resource);
        this.at = at;
        this.floor = floor;
    }

    static Proof inspect(
            JdbcTemplate db,
            Map<String, Object> row,
            long at,
            long floor,
            ContextRetentionPolicies policies,
            ContextRetentionPolicy policy) {
        var p = new ContextResourceUsageInspection(db, row, at, floor);
        p.inspect();
        p.references(policies, policy);
        var proof = new Proof(p.refs, p.blocked, p.latest, p.outcomes, false);
        if (policy != null) proof = proof.plus(policies.inspect(policy, p.resource, at, floor));
        // Source snapshots are only safe when the registered adapter proves every source receipt.
        var snapshots =
                p.rows(
                        "SELECT * FROM agent_resource_snapshot WHERE resource_id=?",
                        p.resource.id());
        if (!snapshots.isEmpty()
                && (!proof.snapshotsAccounted()
                        || snapshots.stream()
                                .anyMatch(
                                        r ->
                                                !p.resource.client().equals(r.get("client_id"))
                                                        || !s(r, "source_fingerprint")
                                                                .matches("[a-f0-9]{64}")
                                                        || s(r, "source_id").isBlank()
                                                        || s(r, "source_kind").isBlank()
                                                        || s(r, "source_version").isBlank())))
            proof = proof.plus(new Proof(0, 1, 0, 0, false));
        return proof;
    }

    static Proof references(
            JdbcTemplate db,
            Map<String, Object> row,
            long at,
            long floor,
            ContextRetentionPolicies policies) {
        var policy = policies.policy((String) row.get("client_id"));
        var p =
                new ContextResourceUsageInspection(
                        db, row, at, Math.max(floor, policy == null ? 0 : policy.createdAfter()));
        p.references(policies, policy);
        return new Proof(p.refs, p.blocked, p.latest, p.outcomes, false);
    }

    private List<Map<String, Object>> rows(String sql, Object... args) {
        var rows = db.queryForList(sql + " LIMIT " + (LIMIT + 1), args);
        if ((edges += rows.size()) > LIMIT)
            throw new IllegalStateException("context proof overflow");
        return rows;
    }

    private static long n(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number v ? v.longValue() : 0;
    }

    private static String s(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    private void pin() {
        blocked++;
    }

    private boolean scope(Map<String, Object> r) {
        return resource.client().equals(r.get("client_id"))
                && resource.tenant().equals(r.get("business_tenant"))
                && resource.subject().equals(r.get("business_subject"))
                && (!r.containsKey("tenant_hash")
                        || ApiAccess.hash(resource.tenant()).equals(r.get("tenant_hash")))
                && (!r.containsKey("subject_hash")
                        || ApiAccess.hash(resource.subject()).equals(r.get("subject_hash")));
    }

    private void finish(String status, long finished) {
        if (finished <= 0 || finished > at) pin();
        latest = Math.max(latest, Math.max(0, finished));
        outcomes |= Proof.outcome(status);
    }

    private void inspect() {
        if (!ApiAccess.hash(resource.tenant()).equals(row.get("tenant_hash"))
                || !ApiAccess.hash(resource.subject()).equals(row.get("subject_hash"))
                || resource.createdAt() <= floor) pin();
        if (row.get("body") != null) {
            if (!(row.get("body") instanceof String)) pin();
            else {
                String body = (String) row.get("body");
                if (!resource.sha256().equals(ApiAccess.hash(body))
                        || n(row, "byte_count")
                                != body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        || n(row, "character_count")
                                != org.streamagent.domain.context.TextTerms.characters(body)) pin();
            }
        }
        for (var b :
                rows("SELECT * FROM agent_api_task_context WHERE resource_id=?", resource.id())) {
            refs++;
            if (n(b, "revision") != resource.revision()
                    || !resource.sha256().equals(b.get("sha256"))) pin();
            task(s(b, "task_id"));
        }
        for (var b :
                rows(
                        "SELECT * FROM agent_api_workflow_context WHERE resource_id=?",
                        resource.id())) {
            refs++;
            if (n(b, "revision") != resource.revision()
                    || !resource.sha256().equals(b.get("sha256"))) pin();
            workflow(s(b, "workflow_id"));
        }
        for (var run :
                rows(
                        "SELECT c.run_id FROM agent_run_context c WHERE c.provenance LIKE ?",
                        "%" + resource.id() + "%"))
            if (rows(
                            "SELECT t.task_id FROM agent_api_task t JOIN agent_api_task_context b"
                                + " ON b.task_id=t.task_id WHERE t.run_id=? AND b.resource_id=?",
                            run.get("run_id"),
                            resource.id())
                    .isEmpty()) pin();
        for (var w :
                rows(
                        "SELECT workflow_id FROM agent_api_workflow WHERE plan_json LIKE ? OR"
                                + " execution_input_json LIKE ?",
                        "%" + resource.id() + "%",
                        "%" + resource.id() + "%")) {
            refs++;
            workflow(s(w, "workflow_id"));
            if (rows(
                            "SELECT workflow_id FROM agent_api_workflow_context WHERE workflow_id=?"
                                    + " AND resource_id=?",
                            w.get("workflow_id"),
                            resource.id())
                    .isEmpty()) pin();
        }
    }

    private void references(ContextRetentionPolicies policies, ContextRetentionPolicy policy) {
        for (var b :
                rows("SELECT * FROM agent_context_reference WHERE resource_id=?", resource.id())) {
            refs++;
            if (!resource.client().equals(b.get("client_id"))
                    || !ApiAccess.hash(resource.tenant()).equals(b.get("tenant_hash"))
                    || !ApiAccess.hash(resource.subject()).equals(b.get("subject_hash"))
                    || n(b, "revision") != resource.revision()
                    || !resource.sha256().equals(b.get("sha256"))
                    || n(b, "created_at") <= floor) pin();
            var reference =
                    new Reference(
                            s(b, "provider_id"),
                            Kind.valueOf(s(b, "owner_kind")),
                            s(b, "owner_id"),
                            n(b, "owner_revision"),
                            s(b, "owner_fingerprint"));
            if (policy == null || !policy.usageProviders().contains(reference.provider())) {
                pin();
                continue;
            }
            var owner =
                    Objects.requireNonNull(
                            policies.provider(reference.provider()).owner(resource, reference, at));
            if (!owner.matches(resource, reference, floor)
                    || owner.state() == null
                    || owner.state() == State.ACTIVE
                    || owner.state() == State.UNKNOWN
                    || owner.leaseUntil() > at
                    || owner.createdAt() > at
                    || owner.finishedAt() < owner.createdAt()) pin();
            finish(owner.state() == null ? "UNKNOWN" : owner.state().name(), owner.finishedAt());
            switch (reference.kind()) {
                case TASK -> task(reference.ownerId());
                case RUN -> {
                    var tasks =
                            rows(
                                    "SELECT task_id FROM agent_api_task WHERE run_id=?",
                                    reference.ownerId());
                    if (tasks.size() != 1) pin();
                    else task(s(tasks.getFirst(), "task_id"));
                }
                case WORKFLOW -> workflow(reference.ownerId());
                default -> {
                    /* Artifact/tool/action owner is re-resolved by its deployment SPI. */
                }
            }
        }
    }

    private void task(String id) {
        if (!tasks.add(id)) return;
        var found =
                rows(
                        "SELECT t.*,r.created_at AS run_created_at,r.status AS"
                            + " run_status,r.finished_at,r.lease_until,r.session_id AS"
                            + " run_session,r.owner_id,r.execution_epoch FROM agent_api_task t LEFT"
                            + " JOIN agent_run r ON r.run_id=t.run_id WHERE t.task_id=?",
                        id);
        if (found.size() != 1) {
            pin();
            return;
        }
        var t = found.getFirst();
        String run = s(t, "run_id");
        if (!resource.client().equals(t.get("client_id"))
                || n(t, "created_at") <= floor
                || n(t, "run_created_at") <= floor
                || run.isEmpty()
                || !Objects.equals(t.get("session_id"), t.get("run_session"))) {
            pin();
            return;
        }
        var scopes =
                rows(
                        "SELECT * FROM agent_api_session_scope WHERE session_id=?",
                        t.get("session_id"));
        if (scopes.isEmpty()
                ? !resource.tenant().isEmpty() || !resource.subject().isEmpty()
                : scopes.size() != 1 || !scope(scopes.getFirst())) pin();
        if (!TERMINAL.contains(s(t, "run_status"))
                || t.get("lease_until") == null
                || n(t, "lease_until") > at) pin();
        finish(s(t, "run_status"), n(t, "finished_at"));
        for (var a : rows("SELECT * FROM agent_run_attempt WHERE run_id=?", run)) {
            if (!TERMINAL.contains(s(a, "status"))
                    || s(a, "owner_id").isEmpty()
                    || n(a, "execution_epoch") > n(t, "execution_epoch")) pin();
            finish(s(a, "status"), n(a, "finished_at"));
        }
        if (n(t, "execution_epoch") > 0
                && rows(
                                "SELECT run_id FROM agent_run_attempt WHERE run_id=? AND"
                                        + " execution_epoch=? AND owner_id=? AND status=? AND"
                                        + " finished_at>0",
                                run,
                                t.get("execution_epoch"),
                                t.get("owner_id"),
                                t.get("run_status"))
                        .isEmpty()) {
            // Cancellation fences the old owner by incrementing the Run epoch; it does not
            // invent an execution attempt at that fencing epoch. Require both durable receipts.
            long prior = n(t, "execution_epoch") - 1;
            var fence =
                    rows(
                            "SELECT from_status FROM agent_run_transition WHERE run_id=? AND"
                                + " to_status='CANCELLED' AND execution_epoch=? AND from_status IN"
                                + " ('CREATED','RUNNING')",
                            run,
                            t.get("execution_epoch"));
            boolean decision =
                    !rows(
                                    "SELECT run_id FROM agent_run_recovery_decision WHERE run_id=?"
                                            + " AND execution_epoch=? AND stage='TERMINAL' AND"
                                            + " terminal=TRUE AND action<>'RECONCILE'",
                                    run,
                                    prior)
                            .isEmpty();
            boolean attempt =
                    !rows(
                                    "SELECT run_id FROM agent_run_attempt WHERE run_id=? AND"
                                        + " execution_epoch=? AND owner_id=? AND status='CANCELLED'"
                                        + " AND finished_at>0",
                                    run,
                                    prior,
                                    t.get("owner_id"))
                            .isEmpty();
            boolean unstarted =
                    rows("SELECT run_id FROM agent_run_attempt WHERE run_id=?", run).isEmpty()
                            && fence.stream().anyMatch(f -> "CREATED".equals(f.get("from_status")));
            if (!"CANCELLED".equals(t.get("run_status"))
                    || fence.isEmpty()
                    || !decision
                    || (!attempt && !unstarted)) pin();
        }
        if (!rows("SELECT call_id FROM agent_model_permit WHERE run_id=?", run).isEmpty()
                || !rows("SELECT call_id FROM agent_tool_permit WHERE run_id=?", run).isEmpty())
            pin();
        for (var r :
                rows("SELECT status,finished_at FROM agent_result_repair WHERE run_id=?", run)) {
            if (!TERMINAL.contains(s(r, "status"))) pin();
            finish(s(r, "status"), n(r, "finished_at"));
        }
        if (!rows(
                        "SELECT run_id FROM agent_run_recovery_decision WHERE run_id=? AND (action"
                                + " IN ('RECONCILE','ATTENTION') OR attention=TRUE OR"
                                + " category='UNKNOWN_EXTERNAL_EFFECT')",
                        run)
                .isEmpty()) pin();
        for (var tool : rows("SELECT * FROM agent_tool_call WHERE run_id=?", run)) {
            if (!Set.of("COMPLETED", "FAILED", "CANCELLED", "REJECTED").contains(s(tool, "status"))
                    || !Objects.equals(t.get("session_id"), tool.get("session_id"))
                    || n(tool, "execution_epoch") > n(t, "execution_epoch")
                    || !s(tool, "arguments_hash").matches("[a-f0-9]{64}")
                    || !s(tool, "schema_hash").matches("[a-f0-9]{64}")) pin();
            if (n(tool, "finished_at") <= 0 || n(tool, "finished_at") > at) pin();
            latest = Math.max(latest, n(tool, "finished_at"));
        }
        for (var intent : rows("SELECT * FROM agent_delivery_tool_call WHERE task_id=?", id)) {
            if (!"COMPLETED".equals(intent.get("status"))
                    || intent.get("receipt_json") == null
                    || n(intent, "updated_at") <= 0
                    || n(intent, "updated_at") > at) pin();
            try {
                String request = s(intent, "request_json"), receipt = s(intent, "receipt_json");
                if (request.length() > 262144
                        || receipt.length() > 8192
                        || !ApiAccess.hash(request).equals(intent.get("request_hash"))
                        || !s(intent, "idempotency_hash").matches("[a-f0-9]{64}")) pin();
                var value = receipt.length() > 8192 ? null : JSON.readTree(receipt);
                if (value == null
                        || !value.isObject()
                        || !value.path("external_id").isTextual()
                        || !value.path("external_id").asText().matches("[A-Za-z0-9_.:-]{1,128}"))
                    pin();
            } catch (java.io.IOException malformed) {
                pin();
            }
            latest = Math.max(latest, n(intent, "updated_at"));
        }
        for (var physical : rows("SELECT * FROM agent_sandbox_execution WHERE run_id=?", run)) {
            if (!"CLEANED".equals(physical.get("status"))
                    || !Objects.equals(t.get("session_id"), physical.get("session_id"))
                    || n(physical, "execution_epoch") <= 0
                    || n(physical, "execution_epoch") > n(t, "execution_epoch")
                    || n(physical, "cleanup_lease_until") > at
                    || !s(physical, "cleanup_error").isEmpty()
                    || s(physical, "cleanup_actor").isBlank()
                    || s(physical, "cleanup_reason").isBlank()
                    || s(physical, "backend_id").isBlank()
                    || s(physical, "container_name").isBlank()
                    || rows(
                                    "SELECT run_id FROM agent_run_attempt WHERE run_id=? AND"
                                        + " execution_epoch=? AND owner_id=? AND finished_at>0 AND"
                                        + " status IN ('COMPLETED','FAILED','CANCELLED')",
                                    run,
                                    physical.get("execution_epoch"),
                                    physical.get("owner_id"))
                            .isEmpty()) pin();
            if (n(physical, "updated_at") <= 0 || n(physical, "updated_at") > at) pin();
            latest = Math.max(latest, n(physical, "updated_at"));
        }
        for (var w : rows("SELECT workflow_id FROM agent_api_workflow_node WHERE task_id=?", id))
            workflow(s(w, "workflow_id"));
        for (var w :
                rows(
                        "SELECT work_id FROM agent_work_attempt WHERE task_id=? UNION SELECT"
                                + " work_id FROM agent_work_input WHERE task_id=?",
                        id,
                        id)) work(s(w, "work_id"));
    }

    private void workflow(String id) {
        if (!workflows.add(id)) return;
        var found = rows("SELECT * FROM agent_api_workflow WHERE workflow_id=?", id);
        if (found.size() != 1) {
            pin();
            return;
        }
        var w = found.getFirst();
        if (!scope(w) || n(w, "created_at") <= floor || !WORKFLOWS.contains(s(w, "status"))) pin();
        finish(s(w, "status"), n(w, "finished_at"));
        for (var node :
                rows(
                        "SELECT status,task_id FROM agent_api_workflow_node WHERE workflow_id=?",
                        id)) {
            if (!Set.of("COMPLETED", "FAILED", "CANCELLED", "SKIPPED").contains(s(node, "status")))
                pin();
            if (node.get("task_id") != null) task(s(node, "task_id"));
        }
    }

    private void work(String id) {
        if (!works.add(id)) return;
        var found = rows("SELECT * FROM agent_work_item WHERE work_id=?", id);
        if (found.size() != 1) {
            pin();
            return;
        }
        var w = found.getFirst();
        if (!scope(w)
                || n(w, "created_at") <= floor
                || !Set.of("OPEN", "ENDED").contains(s(w, "status"))) pin();
        if (!rows(
                                "SELECT attention_id FROM agent_work_attention WHERE work_id=? AND"
                                        + " state NOT IN ('RESOLVED','CANCELLED')",
                                id)
                        .isEmpty()
                || !rows(
                                "SELECT input_id FROM agent_work_input WHERE work_id=? AND state"
                                        + " NOT IN ('PROCESSED','IGNORED')",
                                id)
                        .isEmpty()
                || !rows(
                                "SELECT work_id FROM agent_work_recovery WHERE work_id=? AND"
                                        + " status<>'RESOLVED'",
                                id)
                        .isEmpty()
                || !rows(
                                "SELECT wakeup_id FROM agent_work_wakeup WHERE work_id=? AND status"
                                        + " NOT IN ('CANCELLED','FIRED')",
                                id)
                        .isEmpty()) pin();
        for (var a :
                rows("SELECT attempt_id,task_id FROM agent_work_attempt WHERE work_id=?", id)) {
            if (rows(
                            "SELECT report_id FROM agent_work_report WHERE attempt_id=? AND"
                                    + " work_id=?",
                            a.get("attempt_id"),
                            id)
                    .isEmpty()) pin();
            task(s(a, "task_id"));
        }
    }
}
