package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Reattach existing accepted identities. No new Task, input, v9 plan or publication is created. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewHistory {
    private final ReviewStore store;
    private final WorkItems work;
    private final ApiTasks tasks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReviewWorkflowHistory workflowHistory;

    public ReviewHistory(ReviewStore store, WorkItems work, ApiTasks tasks) {
        this.store = store;
        this.work = work;
        this.tasks = tasks;
    }

    public Map<String, Object> reconcileWorkflow(ApiAccess.Principal p, String id) {
        if (workflowHistory == null)
            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOWS_UNAVAILABLE");
        return workflowHistory.reconcile(p, id);
    }

    private List<JsonNode> archived(Map<String, Object> e, String table) {
        return ReviewHistorySource.rows(store, e, table);
    }

    /** Resume observation of accepted legacy partition tasks; never repartition or submit. */
    public Map<String, Object> reconcileNodes(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:migrate",
                () -> {
                    var e = store.owned(p, id);
                    store.access.requireKey(p, "tasks:read");
                    store.requireJava(p, (String) e.get("repository"));
                    store.noUncertain(
                            (String) e.get("repository"),
                            ((Number) e.get("item_number")).longValue());
                    if (e.get("import_id") == null)
                        throw new ApiProblem(409, "REVIEW_NOT_IMPORTED");
                    long legacy = ((Number) e.get("legacy_id")).longValue();
                    var plans =
                            archived(e, "review_plans").stream()
                                    .filter(r -> r.path("event_id").asLong() == legacy)
                                    .toList();
                    if (plans.size() != 1) throw new ApiProblem(409, "REVIEW_HISTORY_PLAN_MISSING");
                    var plan = plans.getFirst();
                    String document = plan.path("document").asText();
                    if (!ApiAccess.hash(document).equals(plan.path("digest").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_PLAN_HASH_MISMATCH");
                    var frozen = store.parse(document);
                    validateIdentity(e, frozen);
                    for (var backend : archived(e, "review_workflow_backend"))
                        if (backend.path("event_id").asLong() == legacy
                                && "platform".equals(backend.path("backend").asText()))
                            throw new ApiProblem(
                                    409,
                                    "REVIEW_HISTORY_PLATFORM_WORKFLOW_REQUIRES_RECONCILIATION");
                    String version = null;
                    for (var policy : archived(e, "review_integration_policy"))
                        if (policy.path("event_id").asLong() == legacy)
                            version =
                                    store.parse(policy.path("document").asText())
                                            .path("_execution_version")
                                            .asText();
                    if (version == null || version.isBlank())
                        throw new ApiProblem(409, "REVIEW_HISTORY_FROZEN_POLICY_MISMATCH");
                    var nodes =
                            archived(e, "review_nodes").stream()
                                    .filter(r -> r.path("event_id").asLong() == legacy)
                                    .toList();
                    if (nodes.isEmpty() || nodes.size() > 512)
                        throw new ApiProblem(409, "REVIEW_HISTORY_NODE_LIMIT");
                    var attempts = archived(e, "review_node_attempts");
                    var seen = new HashSet<String>();
                    var receipts = new ArrayList<Map<String, Object>>();
                    for (var node : nodes) {
                        String name = node.path("node").asText(),
                                task = node.path("task_id").asText("");
                        if (!name.matches("[A-Za-z0-9_.:-]{1,128}") || !seen.add(name))
                            throw new ApiProblem(409, "REVIEW_HISTORY_NODE_IDENTITY_CONFLICT");
                        validateIdentity(e, store.parse(node.path("document").asText()));
                        if (task.isBlank()) {
                            receipts.add(
                                    Map.of(
                                            "node",
                                            name,
                                            "state",
                                            "UNACCEPTED_HELD",
                                            "new_tasks",
                                            0));
                            continue;
                        }
                        int retry = node.path("retry").asInt();
                        var lineage =
                                attempts.stream()
                                        .filter(
                                                a ->
                                                        a.path("event_id").asLong() == legacy
                                                                && name.equals(
                                                                        a.path("node").asText())
                                                                && a.path("attempt").asInt()
                                                                        == retry)
                                        .toList();
                        if (lineage.size() != 1
                                || !task.equals(lineage.getFirst().path("task_id").asText()))
                            throw new ApiProblem(409, "REVIEW_HISTORY_NODE_LINEAGE_MISMATCH");
                        int protocol = protocol(e, task);
                        if (protocol != 1 && protocol != 2)
                            throw new ApiProblem(409, "REVIEW_HISTORY_PROTOCOL_UNSUPPORTED");
                        var accepted = tasks.view(p, task, protocol);
                        if (!version.equals(accepted.get("capability_version"))
                                || !store.config(p, (String) e.get("repository"))
                                        .get("capability_id")
                                        .equals(accepted.get("capability_id")))
                            throw new ApiProblem(409, "REVIEW_HISTORY_FROZEN_POLICY_MISMATCH");
                        String sourceHash =
                                ApiAccess.hash(
                                        store.encode(
                                                List.of(
                                                        plan,
                                                        node,
                                                        lineage.getFirst(),
                                                        protocol,
                                                        version)));
                        var old =
                                store.rows(
                                        "SELECT source_hash,receipt_json FROM"
                                                + " agent_review_history_node WHERE event_id=? AND"
                                                + " node_id=?",
                                        id,
                                        name);
                        if (!old.isEmpty() && !sourceHash.equals(old.getFirst().get("source_hash")))
                            throw new ApiProblem(409, "REVIEW_HISTORY_NODE_IDENTITY_CONFLICT");
                        Map<String, Object> receipt = new LinkedHashMap<>();
                        receipt.put("node", name);
                        receipt.put("task_id", task);
                        receipt.put("attempt", retry);
                        receipt.put("protocol", protocol);
                        receipt.put("state", accepted.get("status"));
                        receipt.put("new_tasks", 0);
                        if ("COMPLETED".equals(accepted.get("status"))) {
                            JsonNode result =
                                    (JsonNode) tasks.result(p, task, protocol).get("data");
                            ReviewPolicy.validate(result);
                            if (!e.get("head_sha").equals(result.path("reviewed_head").asText()))
                                throw new ApiProblem(409, "REVIEW_HISTORY_REVIEWED_HEAD_MISMATCH");
                            if (node.path("result").isTextual()
                                    && !node.path("result").asText().isBlank()
                                    && !result.equals(store.parse(node.path("result").asText())))
                                throw new ApiProblem(409, "REVIEW_HISTORY_RESULT_CONFLICT");
                            receipt.put("result", result);
                        }
                        if (!old.isEmpty()) {
                            var previous = store.parse((String) old.getFirst().get("receipt_json"));
                            if ("COMPLETED".equals(previous.path("state").asText())
                                    && !previous.equals(store.json.valueToTree(receipt)))
                                throw new ApiProblem(409, "REVIEW_HISTORY_RESULT_CONFLICT");
                            store.db.update(
                                    "UPDATE agent_review_history_node SET"
                                            + " receipt_json=?,checked_at=? WHERE event_id=? AND"
                                            + " node_id=?",
                                    store.encode(receipt),
                                    store.now(),
                                    id,
                                    name);
                        } else
                            store.db.update(
                                    "INSERT INTO agent_review_history_node VALUES(?,?,?,?,?,?)",
                                    id,
                                    name,
                                    task,
                                    sourceHash,
                                    store.encode(receipt),
                                    store.now());
                        receipts.add(receipt);
                    }
                    store.audit(
                            p,
                            "HISTORICAL_NODE_RECONCILIATION",
                            id,
                            Map.of(
                                    "nodes",
                                    receipts.size(),
                                    "plan_hash",
                                    ApiAccess.hash(document),
                                    "new_tasks",
                                    0));
                    return Map.of(
                            "event_id",
                            id,
                            "nodes",
                            receipts,
                            "new_tasks",
                            0,
                            "repartitioned",
                            false,
                            "publication_enabled",
                            false,
                            "final_settlement_enabled",
                            false);
                });
    }

    private void validateIdentity(Map<String, Object> e, JsonNode document) {
        if (!e.get("repository").equals(document.path("repository").asText())
                || ((Number) e.get("item_number")).longValue() != document.path("number").asLong()
                || !e.get("head_sha").equals(document.path("head_sha").asText())
                || !e.get("base_sha").equals(document.path("base_sha").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_PLAN_IDENTITY_MISMATCH");
    }

    private int protocol(Map<String, Object> e, String task) {
        for (var row : archived(e, "review_task_protocol"))
            if (task.equals(row.path("task_id").asText())) return row.path("protocol").asInt(-1);
        return task.equals(e.get("task_id")) ? ((Number) e.get("protocol_version")).intValue() : 1;
    }

    public Map<String, Object> inspect(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:read",
                () -> {
                    var e = store.owned(p, id);
                    store.access.requireKey(p, "tasks:read");
                    if (e.get("import_id") == null)
                        throw new ApiProblem(409, "REVIEW_NOT_IMPORTED");
                    Map<String, Map<String, Object>> references = new LinkedHashMap<>();
                    if (e.get("task_id") != null)
                        references.put(
                                (String) e.get("task_id"),
                                Map.of("kind", "ROOT", "task_id", e.get("task_id")));
                    var plans = new ArrayList<Map<String, Object>>();
                    for (String table :
                            List.of(
                                    "event_execution_attempts",
                                    "review_nodes",
                                    "review_node_attempts",
                                    "review_plans",
                                    "review_workflow_backend")) {
                        for (var row : archived(e, table)) {
                            if (row.path("event_id").asLong()
                                    != ((Number) e.get("legacy_id")).longValue()) continue;
                            if (!row.path("task_id").asText().isBlank()) {
                                String task = row.path("task_id").asText();
                                references.putIfAbsent(
                                        task,
                                        Map.of(
                                                "kind",
                                                table,
                                                "task_id",
                                                task,
                                                "node",
                                                row.path("node").asText(),
                                                "attempt",
                                                row.path("attempt")
                                                        .asInt(row.path("retry").asInt())));
                            }
                            if (table.equals("review_plans")
                                    || table.equals("review_workflow_backend"))
                                plans.add(
                                        Map.of(
                                                "table",
                                                table,
                                                "source_row_sha256",
                                                ApiAccess.hash(store.encode(row)),
                                                "workflow_id",
                                                row.path("workflow_id").asText(),
                                                "repartitioned",
                                                false));
                        }
                    }
                    var checked = new ArrayList<Map<String, Object>>();
                    for (var reference : references.values()) {
                        String task = (String) reference.get("task_id");
                        int protocol = protocol(e, task);
                        var status = new LinkedHashMap<String, Object>(reference);
                        status.put("protocol", protocol);
                        if (protocol != 1 && protocol != 2)
                            status.put("state", "UNSUPPORTED_PROTOCOL");
                        else
                            try {
                                var accepted = tasks.view(p, task, protocol);
                                status.put("state", accepted.get("status"));
                                status.put("capability_id", accepted.get("capability_id"));
                                status.put(
                                        "capability_version", accepted.get("capability_version"));
                            } catch (ApiProblem missing) {
                                if (missing.status == 401 || missing.status == 403) throw missing;
                                status.put("state", "REFERENCE_UNAVAILABLE");
                                status.put("error_code", missing.code);
                            }
                        checked.add(status);
                    }
                    return Map.of(
                            "event_id",
                            id,
                            "legacy_id",
                            e.get("legacy_id"),
                            "source_state",
                            e.get("state"),
                            "references",
                            checked,
                            "plans",
                            plans,
                            "derived_observations",
                            Map.of(
                                    "workflow",
                                    store
                                            .rows(
                                                    "SELECT receipt_json FROM"
                                                            + " agent_review_history_workflow WHERE"
                                                            + " event_id=?",
                                                    id)
                                            .stream()
                                            .map(r -> store.parse((String) r.get("receipt_json")))
                                            .toList(),
                                    "settlement",
                                    store
                                            .rows(
                                                    "SELECT report_json FROM"
                                                        + " agent_review_history_settlement WHERE"
                                                        + " event_id=? AND scope_key=?",
                                                    id,
                                                    ReviewStore.scope(p))
                                            .stream()
                                            .map(r -> store.parse((String) r.get("report_json")))
                                            .toList()),
                            "new_tasks",
                            0,
                            "read_only",
                            true);
                });
    }

    /**
     * Resume settlement of one already accepted root Task, with exact original WorkItem lineage.
     */
    public Map<String, Object> settle(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:migrate",
                () -> {
                    var e = store.owned(p, id);
                    store.access.requireKey(p, "tasks:read");
                    store.requireJava(p, (String) e.get("repository"));
                    e = store.owned(p, id);
                    store.noUncertain(
                            (String) e.get("repository"),
                            ((Number) e.get("item_number")).longValue());
                    if (e.get("import_id") == null)
                        throw new ApiProblem(409, "REVIEW_NOT_IMPORTED");
                    var old =
                            store.rows(
                                    "SELECT report_json FROM agent_review_history_settlement WHERE"
                                            + " event_id=? AND scope_key=?",
                                    id,
                                    ReviewStore.scope(p));
                    if (!old.isEmpty())
                        return store.access.decode(
                                (String) old.getFirst().get("report_json"), Map.class);
                    if (e.get("task_id") == null
                            || e.get("work_id") == null
                            || e.get("input_id") == null
                            || e.get("attempt_id") == null)
                        throw new ApiProblem(409, "REVIEW_HISTORY_IDENTITY_INCOMPLETE");
                    long legacy = ((Number) e.get("legacy_id")).longValue();
                    boolean hasPlan = false;
                    for (String table :
                            List.of("review_plans", "review_nodes", "review_workflow_backend"))
                        if (archived(e, table).stream()
                                .anyMatch(row -> row.path("event_id").asLong() == legacy))
                            hasPlan = true;
                    if (hasPlan
                            && (workflowHistory == null
                                    || archived(e, "review_workflow_backend").stream()
                                            .noneMatch(
                                                    row ->
                                                            row.path("event_id").asLong() == legacy
                                                                    && "platform"
                                                                            .equals(
                                                                                    row.path(
                                                                                                    "backend")
                                                                                            .asText()))))
                        throw new ApiProblem(409, "REVIEW_HISTORICAL_PLAN_REQUIRES_RECONCILIATION");
                    String taskId = (String) e.get("task_id"), workId = (String) e.get("work_id");
                    int protocol = protocol(e, taskId);
                    if (protocol != 1 && protocol != 2)
                        throw new ApiProblem(409, "REVIEW_HISTORY_PROTOCOL_UNSUPPORTED");
                    var task = tasks.view(p, taskId, protocol);
                    if (!"COMPLETED".equals(task.get("status")))
                        return Map.of(
                                "event_id",
                                id,
                                "task_id",
                                taskId,
                                "state",
                                task.get("status"),
                                "new_tasks",
                                0);
                    String version = null;
                    for (var policy : archived(e, "review_integration_policy"))
                        if (policy.path("event_id").asLong() == legacy)
                            version =
                                    store.parse(policy.path("document").asText())
                                            .path("_execution_version")
                                            .asText();
                    if (version == null
                            || version.isBlank()
                            || !version.equals(task.get("capability_version"))
                            || !store.config(p, (String) e.get("repository"))
                                    .get("capability_id")
                                    .equals(task.get("capability_id")))
                        throw new ApiProblem(409, "REVIEW_HISTORY_FROZEN_POLICY_MISMATCH");
                    Map<String, Object> coverage =
                            hasPlan ? workflowHistory.verifyFinal(p, e) : Map.of();
                    var view = work.view(p, workId);
                    JsonNode executions = store.json.valueToTree(view.get("executions"));
                    if (executions.isEmpty())
                        throw new ApiProblem(409, "REVIEW_HISTORY_LINEAGE_MISMATCH");
                    JsonNode last = executions.get(executions.size() - 1);
                    if (!taskId.equals(last.path("task_id").asText())
                            || !e.get("input_id").equals(last.path("input_id").asText())
                            || !e.get("attempt_id").equals(last.path("attempt_id").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_LINEAGE_MISMATCH");
                    JsonNode result = (JsonNode) tasks.result(p, taskId, protocol).get("data");
                    ReviewPolicy.validate(result);
                    if ("PR".equals(e.get("kind"))
                            && result.has("reviewed_head")
                            && !e.get("head_sha").equals(result.path("reviewed_head").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_REVIEWED_HEAD_MISMATCH");
                    boolean waiting = "NEEDS_INPUT".equals(result.path("decision").asText());
                    String inputState =
                            (String) work.input(p, workId, (String) e.get("input_id")).get("state");
                    if (!Set.of("DISPATCHED", "PROCESSED").contains(inputState))
                        throw new ApiProblem(409, "REVIEW_HISTORY_LINEAGE_MISMATCH");
                    boolean alreadyProcessed = "PROCESSED".equals(inputState);
                    var report =
                            alreadyProcessed
                                    ? originalReport(e, view, result, waiting)
                                    : work.report(
                                            p,
                                            workId,
                                            "review-history:" + id,
                                            ((Number) view.get("revision")).longValue(),
                                            (String) e.get("attempt_id"),
                                            waiting ? "WAITING_INPUT" : "READY",
                                            result.path(waiting ? "question" : "summary").asText());
                    var receipt = new LinkedHashMap<String, Object>(report);
                    receipt.put("event_id", id);
                    receipt.put("task_id", taskId);
                    receipt.put("legacy_id", legacy);
                    receipt.put("state", waiting ? "WAITING" : "DONE");
                    receipt.put("new_tasks", 0);
                    receipt.put("publication_enabled", false);
                    if (!coverage.isEmpty()) receipt.put("coverage", coverage);
                    receipt.put("original_report_reconciled", alreadyProcessed);
                    store.db.update(
                            "INSERT INTO agent_review_history_settlement VALUES(?,?,?,?,?,?)",
                            id,
                            ReviewStore.scope(p),
                            taskId,
                            store.encode(result),
                            store.encode(receipt),
                            store.now());
                    store.audit(
                            p,
                            "HISTORICAL_TASK_SETTLEMENT",
                            id,
                            Map.of(
                                    "task_id",
                                    taskId,
                                    "legacy_id",
                                    legacy,
                                    "protocol",
                                    protocol,
                                    "new_tasks",
                                    0));
                    return store.access.decode(store.encode(receipt), Map.class);
                });
    }

    private Map<String, Object> originalReport(
            Map<String, Object> e, Map<String, Object> view, JsonNode result, boolean waiting) {
        var original =
                ReviewHistorySource.one(
                        ReviewHistorySource.rows(store, e, "events").stream()
                                .filter(
                                        r ->
                                                r.path("id").asLong()
                                                        == ((Number) e.get("legacy_id"))
                                                                .longValue())
                                .toList(),
                        "REVIEW_HISTORY_ALREADY_SETTLED_REQUIRES_RECONCILIATION");
        var operation =
                ReviewHistorySource.one(
                        ReviewHistorySource.rows(store, e, "operations").stream()
                                .filter(
                                        r ->
                                                (e.get("event_key") + ".report")
                                                        .equals(r.path("op_key").asText()))
                                .toList(),
                        "REVIEW_HISTORY_ALREADY_SETTLED_REQUIRES_RECONCILIATION");
        if (original.path("result").asText("").isBlank()
                || original.path("report_body").asText("").isBlank()
                || operation.path("receipt").asText("").isBlank()
                || !("/api/v1/work-items/" + e.get("work_id") + "/reports")
                        .equals(operation.path("path").asText())
                || !result.equals(store.parse(original.path("result").asText())))
            throw new ApiProblem(409, "REVIEW_HISTORY_ORIGINAL_REPORT_MISMATCH");
        var body = store.parse(operation.path("body").asText());
        var receipt = store.parse(operation.path("receipt").asText());
        if (!body.equals(store.parse(original.path("report_body").asText()))
                || !e.get("attempt_id").equals(body.path("attempt_id").asText())
                || !(waiting ? "WAITING_INPUT" : "READY").equals(body.path("kind").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_ORIGINAL_REPORT_MISMATCH");
        var reports = store.json.valueToTree(view.get("reports"));
        for (var report : reports)
            if (receipt.path("report_id").asText().equals(report.path("report_id").asText())
                    && body.path("attempt_id").equals(report.path("attempt_id"))
                    && body.path("kind").equals(report.path("kind"))
                    && body.path("summary").equals(report.path("summary")))
                return Map.of(
                        "report_id",
                        receipt.path("report_id").asText(),
                        "kind",
                        body.path("kind").asText(),
                        "attention_id",
                        waiting ? receipt.path("report_id").asText() : "");
        throw new ApiProblem(409, "REVIEW_HISTORY_ORIGINAL_REPORT_MISMATCH");
    }
}
