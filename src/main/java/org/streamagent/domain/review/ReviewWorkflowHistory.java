package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Observe original platform batches without submit, retry, cancel, scan or repartition. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewWorkflowHistory {
    private final ReviewStore store;
    private final ApiTasks tasks;

    @Autowired(required = false)
    private ApiWorkflows workflows;

    public ReviewWorkflowHistory(ReviewStore store, ApiTasks tasks) {
        this.store = store;
        this.tasks = tasks;
    }

    public Map<String, Object> reconcile(ApiAccess.Principal p, String id) {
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
                    if (workflows == null)
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOWS_UNAVAILABLE");
                    var backend =
                            ReviewHistorySource.one(
                                    eventRows(e, "review_workflow_backend"),
                                    "REVIEW_HISTORY_PLATFORM_BINDING_MISSING");
                    if (!"platform".equals(backend.path("backend").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_NOT_PLATFORM_WORKFLOW");
                    String workflow = backend.path("workflow_id").asText("");
                    // A missing response never licenses a new submission or replay of an old
                    // intent.
                    if (workflow.isBlank())
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ACCEPTANCE_UNKNOWN");
                    var plan = ReviewHistorySource.plan(store, e);
                    String key = e.get("event_key") + ".platform-review.create";
                    var operation =
                            ReviewHistorySource.one(
                                    rows(e, "operations").stream()
                                            .filter(r -> key.equals(r.path("op_key").asText()))
                                            .toList(),
                                    "REVIEW_HISTORY_WORKFLOW_REQUEST_MISSING");
                    if (!"/api/v2/workflows/batches".equals(operation.path("path").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_REQUEST_MISMATCH");
                    var request = store.parse(operation.path("body").asText());
                    var reference = request.path("business_reference");
                    if (!e.get("repository").equals(reference.path("repository").asText())
                            || !e.get("item_number")
                                    .toString()
                                    .equals(reference.path("number").asText())
                            || !e.get("event_key").equals(reference.path("event").asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_REQUEST_MISMATCH");
                    if (!operation.path("receipt").asText("").isBlank()
                            && !workflow.equals(
                                    store.parse(operation.path("receipt").asText())
                                            .path("id")
                                            .asText()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ACCEPTANCE_CONFLICT");
                    var frozen = WorkflowBatch.compile(request);
                    if (!frozen.equals(workflows.frozenBatchPlan(p, workflow)))
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_REQUEST_MISMATCH");
                    var view = store.json.valueToTree(workflows.view(p, workflow));
                    var leaves = leaves(e, plan, request.path("items").size());
                    var nodePlans = new TreeMap<String, WorkflowPlan.Node>();
                    frozen.nodes().forEach(n -> nodePlans.put(n.id(), n));
                    var nodes = new TreeMap<String, JsonNode>();
                    for (var n : view.path("nodes")) {
                        String name = n.path("id").asText();
                        if (!nodePlans.containsKey(name) || nodes.put(name, n) != null)
                            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_NODE_CONFLICT");
                    }
                    if (!nodes.keySet().equals(nodePlans.keySet()))
                        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_NODE_CONFLICT");
                    var attempts = attempts(p, e, view, nodePlans, frozen.batch().maxAttempts());
                    var results = new TreeMap<String, JsonNode>();
                    var projection = new ArrayList<Map<String, Object>>();
                    for (var n : nodes.values()) {
                        String name = n.path("id").asText(), task = n.path("task_id").asText("");
                        var out = new LinkedHashMap<String, Object>();
                        out.put("node", name);
                        out.put("state", n.path("status").asText());
                        out.put("task_id", task);
                        out.put("attempt", n.path("attempt").asInt());
                        out.put("protocol", n.path("protocol_version").asInt());
                        if (!task.isBlank()
                                && !task.equals(
                                        attempts.get(name + ":" + n.path("attempt").asInt())))
                            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ATTEMPT_CONFLICT");
                        if ("COMPLETED".equals(n.path("status").asText())) {
                            var result = completed(p, e, n, nodePlans.get(name));
                            results.put(name, result);
                            out.put("result", result);
                        }
                        projection.add(out);
                    }
                    validateArchivedNodes(e, nodes, results, attempts);
                    String state = view.path("status").asText();
                    if ("COMPLETED".equals(state)) {
                        if (results.size() != nodes.size())
                            throw new ApiProblem(409, "REVIEW_HISTORY_COVERAGE_INCOMPLETE");
                        var root = store.json.valueToTree(workflows.result(p, workflow));
                        if (!Objects.equals(results.get(frozen.resultNode()), root.path("data")))
                            throw new ApiProblem(409, "REVIEW_HISTORY_RESULT_CONFLICT");
                    }
                    String fingerprint = fingerprint(view);
                    validatePriorProjection(
                            backend.path("projection_json").asText(""), view, fingerprint);
                    if (!backend.path("terminal_json").asText("").isBlank()) {
                        var terminal = store.parse(backend.path("terminal_json").asText());
                        if (!workflow.equals(terminal.path("id").asText())
                                || !state.equals(terminal.path("status").asText())
                                || view.path("revision").asLong()
                                        < terminal.path("revision").asLong())
                            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_TERMINAL_CONFLICT");
                    }
                    var receipt = new LinkedHashMap<String, Object>();
                    receipt.put("event_id", id);
                    receipt.put("workflow_id", workflow);
                    receipt.put("revision", view.path("revision").asLong());
                    receipt.put("state", state);
                    receipt.put("fingerprint", fingerprint);
                    receipt.put("result_node", frozen.resultNode());
                    receipt.put(
                            "plan_hash",
                            eventRows(e, "review_plans").getFirst().path("digest").asText());
                    receipt.put("nodes", projection);
                    receipt.put("attempts", attempts);
                    receipt.put(
                            "coverage_verified",
                            wholeFileCoverage(plan, leaves) && leafBindings(e, frozen, leaves));
                    receipt.put("all_nodes_completed", results.size() == nodes.size());
                    receipt.put(
                            "all_parts_passed",
                            results.size() == nodes.size()
                                    && results.values().stream()
                                            .allMatch(
                                                    r ->
                                                            "PASS"
                                                                    .equals(
                                                                            r.path("review_verdict")
                                                                                    .asText())));
                    receipt.put("new_tasks", 0);
                    receipt.put("publication_enabled", false);
                    String sourceHash = sourceHash(e), encoded = store.encode(receipt);
                    var old =
                            store.rows(
                                    "SELECT * FROM agent_review_history_workflow WHERE event_id=?",
                                    id);
                    if (!old.isEmpty()) {
                        var prior = old.getFirst();
                        if (!sourceHash.equals(prior.get("source_hash"))
                                || !workflow.equals(prior.get("workflow_id")))
                            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_SOURCE_CONFLICT");
                        var previous = store.parse((String) prior.get("receipt_json"));
                        validatePriorProjection(
                                (String) prior.get("receipt_json"), view, fingerprint);
                        for (var field : previous.path("attempts").properties())
                            if (!field.getValue().asText().equals(attempts.get(field.getKey())))
                                throw new ApiProblem(
                                        409, "REVIEW_HISTORY_WORKFLOW_ATTEMPT_CONFLICT");
                        validateCompleted(previous.path("nodes"), nodes, results);
                        if (previous.equals(store.parse(encoded)))
                            return store.access.decode(
                                    (String) prior.get("receipt_json"), Map.class);
                        if (!Set.of("QUEUED", "RUNNING").contains(previous.path("state").asText()))
                            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_TERMINAL_CONFLICT");
                        store.db.update(
                                "UPDATE agent_review_history_workflow SET"
                                        + " receipt_json=?,checked_at=? WHERE event_id=?",
                                encoded,
                                store.now(),
                                id);
                    } else
                        store.db.update(
                                "INSERT INTO agent_review_history_workflow VALUES(?,?,?,?,?)",
                                id,
                                workflow,
                                sourceHash,
                                encoded,
                                store.now());
                    store.audit(
                            p,
                            "HISTORICAL_WORKFLOW_RECONCILIATION",
                            id,
                            Map.of(
                                    "workflow_id",
                                    workflow,
                                    "revision",
                                    view.path("revision").asLong(),
                                    "new_tasks",
                                    0));
                    return store.access.decode(encoded, Map.class);
                });
    }

    private List<JsonNode> rows(Map<String, Object> e, String table) {
        return ReviewHistorySource.rows(store, e, table);
    }

    /**
     * Qualify an already accepted final Task against the original completed batch and attachment.
     */
    Map<String, Object> verifyFinal(ApiAccess.Principal p, Map<String, Object> e) {
        var reconciled = reconcile(p, (String) e.get("event_id"));
        if (!"COMPLETED".equals(reconciled.get("state"))
                || !Boolean.TRUE.equals(reconciled.get("all_nodes_completed"))
                || !Boolean.TRUE.equals(reconciled.get("coverage_verified")))
            throw new ApiProblem(409, "REVIEW_HISTORY_COVERAGE_INCOMPLETE");
        var plan = ReviewHistorySource.plan(store, e);
        var operation =
                ReviewHistorySource.one(
                        rows(e, "operations").stream()
                                .filter(
                                        r ->
                                                (e.get("event_key") + ".review-evidence")
                                                        .equals(r.path("op_key").asText()))
                                .toList(),
                        "REVIEW_HISTORY_FINAL_EVIDENCE_MISSING");
        if (!"/api/v1/context-resources".equals(operation.path("path").asText())
                || operation.path("receipt").asText("").isBlank())
            throw new ApiProblem(409, "REVIEW_HISTORY_FINAL_EVIDENCE_MISSING");
        var body = store.parse(operation.path("body").asText());
        String text = body.path("text").asText();
        var ref = store.parse(operation.path("receipt").asText());
        if (!ApiAccess.hash(text).equals(ref.path("sha256").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_FINAL_EVIDENCE_HASH_MISMATCH");
        var document = store.parse(text);
        ReviewHistorySource.identity(e, document);
        var receipt = store.json.valueToTree(reconciled);
        var batch = document.path("batch_review");
        if (!"FINAL".equals(document.path("scope").asText())
                || !reconciled.get("plan_hash").equals(batch.path("plan_digest").asText())
                || batch.path("nodes").asInt() != receipt.path("nodes").size()
                || batch.path("partitions").asInt() != planLeafCount(e)
                || document.path("all_parts_passed").asBoolean()
                        != Boolean.TRUE.equals(reconciled.get("all_parts_passed"))
                || document.path("complete_diff").asBoolean()
                        != plan.path("complete_diff").asBoolean())
            throw new ApiProblem(409, "REVIEW_HISTORY_FINAL_COVERAGE_MISMATCH");
        var root =
                java.util.stream.StreamSupport.stream(receipt.path("nodes").spliterator(), false)
                        .filter(n -> reconciled.get("result_node").equals(n.path("node").asText()))
                        .findFirst()
                        .orElseThrow();
        var result = root.path("result");
        var expected =
                store.json
                        .createObjectNode()
                        .put("node", "platform-" + root.path("node").asText())
                        .put("task_id", root.path("task_id").asText());
        for (String field :
                List.of("summary", "review_verdict", "review_reason", "blocking_findings"))
            expected.set(field, result.path(field));
        if (!document.path("reviews").equals(store.json.createArrayNode().add(expected)))
            throw new ApiProblem(409, "REVIEW_HISTORY_FINAL_RESULT_MISMATCH");
        // The caller's original Task must actually have consumed these exact bytes. No upload or
        // substitute attachment is allowed, and the Task ownership gate precedes this internal
        // read.
        tasks.view(p, (String) e.get("task_id"), ((Number) e.get("protocol_version")).intValue());
        if (store.rows(
                                "SELECT resource_id FROM agent_api_task_context WHERE task_id=? AND"
                                        + " resource_id=? AND revision=? AND sha256=?",
                                e.get("task_id"),
                                ref.path("resource_id").asText(),
                                ref.path("revision").asLong(),
                                ref.path("sha256").asText())
                        .size()
                != 1) throw new ApiProblem(409, "REVIEW_HISTORY_FINAL_ATTACHMENT_MISMATCH");
        return Map.of(
                "workflow_id",
                reconciled.get("workflow_id"),
                "plan_hash",
                reconciled.get("plan_hash"),
                "coverage_verified",
                true,
                "all_parts_passed",
                reconciled.get("all_parts_passed"));
    }

    private int planLeafCount(Map<String, Object> e) {
        return (int)
                eventRows(e, "review_nodes").stream()
                        .filter(n -> n.path("level").asInt(-1) == 0)
                        .count();
    }

    private boolean leafBindings(
            Map<String, Object> e, WorkflowPlan frozen, List<JsonNode> leaves) {
        var allOperations = rows(e, "operations");
        for (int i = 0; i < leaves.size(); i++) {
            var leaf = leaves.get(i);
            String key = e.get("event_key") + ".platform-review.evidence.part-" + i;
            var operations =
                    allOperations.stream()
                            .filter(r -> key.equals(r.path("op_key").asText()))
                            .toList();
            if (operations.size() != 1) return false;
            var operation = operations.getFirst();
            if (!"/api/v1/context-resources".equals(operation.path("path").asText())
                    || operation.path("receipt").asText("").isBlank()) return false;
            var receipt = store.parse(operation.path("receipt").asText());
            var document = store.parse(leaf.path("document").asText());
            String rendered = renderPartition(document);
            if (!rendered.equals(store.parse(operation.path("body").asText()).path("text").asText())
                    || !ApiAccess.hash(rendered).equals(receipt.path("sha256").asText()))
                return false;
            var refs = frozen.batch().contexts().getOrDefault("item-" + i, List.of());
            if (refs.size() != 1
                    || !refs.getFirst()
                            .equals(
                                    new ContextResources.Ref(
                                            receipt.path("resource_id").asText(),
                                            receipt.path("revision").asLong(),
                                            receipt.path("sha256").asText()))) return false;
        }
        return true;
    }

    private String renderPartition(JsonNode document) {
        var header = document.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) header)
                .remove(List.of("files", "evidence_render"));
        var sections = new ArrayList<String>();
        sections.add(ReviewHistorySource.canonical(store, header));
        boolean compact = "compact-audit-v1".equals(document.path("evidence_render").asText());
        for (var file : document.path("files")) {
            var metadata = (com.fasterxml.jackson.databind.node.ObjectNode) file.deepCopy();
            metadata.remove(List.of("patch", "neighbor_context"));
            if (compact)
                metadata.remove(
                        List.of(
                                "source_span",
                                "github_additions",
                                "github_deletions",
                                "patch_source",
                                "diff_base_sha"));
            sections.add("FILE " + ReviewHistorySource.canonical(store, metadata));
            sections.add("```diff\n" + file.path("patch").asText() + "\n```");
            file.path("neighbor_context")
                    .fields()
                    .forEachRemaining(
                            entry -> {
                                if (!entry.getValue().asText().isEmpty())
                                    sections.add(
                                            "Adjacent context "
                                                    + entry.getKey()
                                                    + " (supplementary):\n```diff\n"
                                                    + entry.getValue().asText()
                                                    + "\n```");
                            });
        }
        return String.join("\n\n", sections);
    }

    private List<JsonNode> eventRows(Map<String, Object> e, String table) {
        return ReviewHistorySource.eventRows(store, e, table);
    }

    private String sourceHash(Map<String, Object> e) {
        var source = new TreeMap<String, Object>();
        for (String table :
                List.of(
                        "review_plans",
                        "review_nodes",
                        "review_node_attempts",
                        "review_task_protocol",
                        "review_workflow_backend",
                        "review_workflow_submissions",
                        "operations")) source.put(table, rows(e, table));
        return ApiAccess.hash(store.encode(source));
    }

    private List<JsonNode> leaves(Map<String, Object> e, JsonNode plan, int expected) {
        var original =
                eventRows(e, "review_nodes").stream()
                        .filter(n -> n.path("level").asInt(-1) == 0)
                        .toList();
        if (original.stream().anyMatch(n -> !n.path("node").asText().matches("part-[0-9]{1,3}")))
            throw new ApiProblem(409, "REVIEW_HISTORY_COVERAGE_INCOMPLETE");
        var leaves =
                original.stream()
                        .sorted(
                                Comparator.comparingInt(
                                        n ->
                                                Integer.parseInt(
                                                        n.path("node").asText().substring(5))))
                        .toList();
        if (leaves.size() != expected)
            throw new ApiProblem(409, "REVIEW_HISTORY_COVERAGE_INCOMPLETE");
        for (int i = 0; i < expected; i++) {
            var n = leaves.get(i);
            if (!("part-" + i).equals(n.path("node").asText()))
                throw new ApiProblem(409, "REVIEW_HISTORY_COVERAGE_INCOMPLETE");
            ReviewHistorySource.identity(e, store.parse(n.path("document").asText()));
        }
        return leaves;
    }

    private TreeMap<String, String> attempts(
            ApiAccess.Principal p,
            Map<String, Object> e,
            JsonNode view,
            Map<String, WorkflowPlan.Node> plans,
            int maxAttempts) {
        var result = new TreeMap<String, String>();
        var seen = new HashSet<String>();
        var protocols = rows(e, "review_task_protocol");
        for (var a : view.path("attempts")) {
            String node = a.path("node_id").asText(), task = a.path("task_id").asText();
            int retry = a.path("attempt_no").asInt(-1);
            if (!plans.containsKey(node)
                    || retry < 0
                    || retry >= maxAttempts
                    || task.isBlank()
                    || !seen.add(task)
                    || result.put(node + ":" + retry, task) != null)
                throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ATTEMPT_CONFLICT");
            int protocol =
                    java.util.stream.StreamSupport.stream(view.path("nodes").spliterator(), false)
                            .filter(n -> node.equals(n.path("id").asText()))
                            .findFirst()
                            .orElseThrow()
                            .path("protocol_version")
                            .asInt();
            var accepted = tasks.view(p, task, protocol);
            var frozen = plans.get(node);
            if (!frozen.capabilityId().equals(accepted.get("capability_id"))
                    || !frozen.capabilityVersion().equals(accepted.get("capability_version")))
                throw new ApiProblem(409, "REVIEW_HISTORY_FROZEN_POLICY_MISMATCH");
            for (var recorded : protocols)
                if (task.equals(recorded.path("task_id").asText())
                        && protocol != recorded.path("protocol").asInt())
                    throw new ApiProblem(409, "REVIEW_HISTORY_PROTOCOL_UNSUPPORTED");
        }
        for (var a : eventRows(e, "review_node_attempts")) {
            String node = platformNode(a.path("node").asText());
            if (!a.path("task_id")
                    .asText()
                    .equals(result.get(node + ":" + a.path("attempt").asInt())))
                throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ATTEMPT_CONFLICT");
        }
        return result;
    }

    private String platformNode(String name) {
        if (name.matches("part-[0-9]+")) return "item-" + name.substring(5);
        if (name.matches("platform-reduce-[0-9]+-[0-9]+")) return name.substring(9);
        throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_NODE_CONFLICT");
    }

    private JsonNode completed(
            ApiAccess.Principal p, Map<String, Object> e, JsonNode node, WorkflowPlan.Node frozen) {
        var result =
                (JsonNode)
                        tasks.result(
                                        p,
                                        node.path("task_id").asText(),
                                        node.path("protocol_version").asInt())
                                .get("data");
        ReviewPolicy.validate(result);
        if (!e.get("head_sha").equals(result.path("reviewed_head").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_REVIEWED_HEAD_MISMATCH");
        return result;
    }

    private void validateArchivedNodes(
            Map<String, Object> e,
            Map<String, JsonNode> nodes,
            Map<String, JsonNode> results,
            Map<String, String> attempts) {
        for (var n : eventRows(e, "review_nodes")) {
            String name = platformNode(n.path("node").asText());
            if (!nodes.containsKey(name))
                throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_NODE_CONFLICT");
            String task = n.path("task_id").asText("");
            if (!task.isBlank() && !task.equals(attempts.get(name + ":" + n.path("retry").asInt())))
                throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_ATTEMPT_CONFLICT");
            if ("DONE".equals(n.path("state").asText())
                    && (!task.equals(nodes.get(name).path("task_id").asText())
                            || !store.parse(n.path("result").asText()).equals(results.get(name))))
                throw new ApiProblem(409, "REVIEW_HISTORY_RESULT_CONFLICT");
        }
    }

    private void validateCompleted(
            JsonNode previous, Map<String, JsonNode> nodes, Map<String, JsonNode> results) {
        for (var n : previous)
            if ("COMPLETED".equals(n.path("state").asText())
                    && (!n.path("result").equals(results.get(n.path("node").asText()))
                            || !n.path("task_id")
                                    .equals(nodes.get(n.path("node").asText()).path("task_id"))
                            || n.path("attempt").asInt()
                                    != nodes.get(n.path("node").asText()).path("attempt").asInt()))
                throw new ApiProblem(409, "REVIEW_HISTORY_RESULT_CONFLICT");
    }

    private void validatePriorProjection(String text, JsonNode view, String fingerprint) {
        if (text.isBlank()) return;
        var old = store.parse(text);
        if (old.has("workflow_id") && !old.path("workflow_id").equals(view.path("id")))
            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_PROJECTION_CONFLICT");
        String state = old.path("status").asText(old.path("state").asText());
        if (Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED").contains(state)
                && !state.equals(view.path("status").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_TERMINAL_CONFLICT");
        if (view.path("revision").asLong() < old.path("revision").asLong())
            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_STALE");
        if (view.path("revision").asLong() == old.path("revision").asLong()
                && !fingerprint.equals(old.path("fingerprint").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_WORKFLOW_PROJECTION_CONFLICT");
    }

    private String fingerprint(JsonNode view) {
        var nodes = store.json.createArrayNode();
        java.util.stream.StreamSupport.stream(view.path("nodes").spliterator(), false)
                .sorted(Comparator.comparing(n -> n.path("id").asText()))
                .forEach(
                        n -> {
                            var node = nodes.addObject();
                            for (String key :
                                    List.of("id", "status", "task_id", "attempt", "error"))
                                node.set(key, n.has(key) ? n.get(key) : store.json.nullNode());
                        });
        var attempts = store.json.createArrayNode();
        java.util.stream.StreamSupport.stream(view.path("attempts").spliterator(), false)
                .sorted(
                        Comparator.comparing((JsonNode n) -> n.path("node_id").asText())
                                .thenComparingInt(n -> n.path("attempt_no").asInt()))
                .forEach(
                        a ->
                                attempts.addArray()
                                        .add(a.path("node_id").asText())
                                        .add(a.path("attempt_no").asInt())
                                        .add(a.path("task_id").asText()));
        var identity =
                store.json
                        .createObjectNode()
                        .put("status", view.path("status").asText())
                        .put("result_node", view.path("result_node").asText());
        identity.set("nodes", nodes);
        identity.set("attempts", attempts);
        return ApiAccess.hash(ReviewHistorySource.canonical(store, identity));
    }

    /**
     * Conservative coverage qualification: whole original files, no inferred fragment boundaries.
     */
    private boolean wholeFileCoverage(JsonNode plan, List<JsonNode> leaves) {
        if (!plan.path("files").isArray() || plan.path("files").isEmpty()) return false;
        var expected = new TreeMap<String, JsonNode>();
        for (var file : plan.path("files"))
            if (file.path("path").asText().isBlank()
                    || expected.put(file.path("path").asText(), file) != null) return false;
        var actual = new TreeMap<String, JsonNode>();
        for (var leaf : leaves) {
            var doc = store.parse(leaf.path("document").asText());
            if (!"PARTITION".equals(doc.path("scope").asText())) return false;
            for (var file : doc.path("files"))
                if (actual.put(file.path("path").asText(), file) != null) return false;
        }
        return expected.equals(actual);
    }
}
