package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.access.ContextResources;
import org.streamagent.domain.access.ResourceDiffCoverage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Continuation of a validated recommendation, with a separate event and execution. */
final class ReviewInconclusiveContinuation {
    static final String LINEAGE = "review_continuation";
    static final String ACTION = "NATIVE_INCONCLUSIVE_CONTINUE";
    static final int MAX_SAME_HEAD = 2;
    static final long COOLDOWN_MS = 30 * 60 * 1000;
    private static final Set<String> SOURCES = Set.of("GITHUB", "WAKEUP");
    private static final String CURRENT_NATIVE_PR =
            "e.kind='PR' AND e.import_id IS NULL AND e.state='DONE' AND e.source IN"
                + " ('GITHUB','WAKEUP') AND NOT EXISTS (SELECT 1 FROM agent_review_event n WHERE"
                + " n.scope_key=e.scope_key AND n.repository=e.repository AND"
                + " n.item_number=e.item_number AND n.created_at>e.created_at)";
    private static final String SCOPED_TASK =
            " FROM agent_review_execution x JOIN agent_api_task t ON t.task_id=x.task_id"
                    + " JOIN agent_review_repository cfg ON cfg.client_id=t.client_id"
                    + " LEFT JOIN agent_api_session_scope b ON b.session_id=t.session_id"
                    + " JOIN agent_run r ON r.run_id=t.run_id AND r.session_id=t.session_id";
    private static final String SCOPED_COMPLETION =
            "cfg.scope_key=e.scope_key AND cfg.repository=e.repository AND x.event_id=e.event_id"
                + " AND x.task_id=e.task_id AND x.attempt_id=e.attempt_id AND x.input_id=e.input_id"
                + " AND t.result_status='VALIDATED' AND r.status='COMPLETED' AND"
                + " t.protocol_version=2 AND ((b.session_id IS NULL AND cfg.business_tenant='' AND"
                + " cfg.business_subject='') OR (b.client_id=t.client_id AND"
                + " b.business_tenant=cfg.business_tenant AND"
                + " b.business_subject=cfg.business_subject))";
    private static final String FAILED_READ =
            "c.is_write=0 AND c.status='FAILED' AND c.tool_name IN "
                    + "('resource_diff','resource_list','resource_read','resource_search') AND"
                    + " LOWER(c.error_code) IN ('tool_execution_failed','resource_command_failed',"
                    + "'resource_source_not_found','resource_source_unavailable',"
                    + "'resource_access_unavailable',"
                    + "'resource_read_temporarily_unavailable','resource_version_unavailable',"
                    + "'resource_comparison_too_large','resource_output_too_large')";

    enum Cause {
        CODE_RESOURCE_BLOCKED,
        CODE_COVERAGE_INCOMPLETE,
        CI_EVIDENCE_PENDING,
        ANALYSIS_INCOMPLETE
    }

    private final ReviewStore store;
    private final ReviewCollector collector;
    private final ReviewBusiness business;
    private final ContextResources resources;

    ReviewInconclusiveContinuation(
            ReviewStore store,
            ReviewCollector collector,
            ReviewBusiness business,
            ContextResources resources) {
        this.store = store;
        this.collector = collector;
        this.business = business;
        this.resources = resources;
    }

    private record Completed(Map<String, Object> event, JsonNode snapshot, String run, long epoch) {
        String id() {
            return (String) event.get("event_id");
        }

        String repository() {
            return (String) event.get("repository");
        }

        long number() {
            return ((Number) event.get("item_number")).longValue();
        }
    }

    private record Check(Map<String, Object> prior, Completed completed, String alreadyAdmitted) {}

    record Admission(Map<String, Object> receipt, long epoch, boolean advance) {}

    Map<String, Object> resume(
            ApiAccess.Principal p,
            String id,
            String key,
            String reason,
            String expectedHead,
            Boolean sourceReady,
            String expectedBase,
            Runnable verifyKey) {
        ReviewControls.validate(key, reason);
        ReviewStore.sha(expectedHead);
        if (sourceReady == null
                || sourceReady && expectedBase == null
                || !sourceReady && expectedBase != null)
            throw new ApiProblem(400, "REVIEW_INVALID_SOURCE_PROOF");
        if (expectedBase != null) ReviewStore.sha(expectedBase);
        String command = ApiAccess.hash("review-control:" + ACTION + ":" + key);
        String request =
                ApiAccess.hash(
                        store.encode(
                                List.of(
                                        id,
                                        ACTION,
                                        reason,
                                        expectedHead,
                                        sourceReady,
                                        expectedBase == null ? "" : expectedBase)));
        var initial =
                store.authorized(
                        p, "reviews:write", () -> check(p, id, command, request, expectedHead));
        if (initial.prior() != null) return response(p, initial.prior());

        var parent = initial.completed();
        var old = parent.snapshot();
        boolean changedHead = !expectedHead.equals(old.path("head_sha").asText());
        String liveBase =
                collector.requireOpenHead(parent.repository(), parent.number(), expectedHead);
        if (sourceReady && !expectedBase.equals(liveBase))
            throw new ApiProblem(409, "REVIEW_EXPECTED_BASE_MISMATCH");
        JsonNode fresh = null;
        if (initial.alreadyAdmitted() == null) {
            // A proven repair can reuse the exact original evidence when both PR commits match.
            var cause = changedHead ? null : cause(store, parent.event(), old, parent.run());
            if (isSourceCause(cause) && !sourceReady)
                throw new ApiProblem(409, "REVIEW_CONTINUATION_SOURCE_PROOF_REQUIRED");
            boolean reuse =
                    isSourceCause(cause)
                            && sourceReady
                            && !flag(old, "draft")
                            && liveBase.equals(old.path("base_sha").asText())
                            && sameHeadAttempts(old) == 0;
            fresh = reuse ? old : collect(p, parent, expectedHead, liveBase);
        }
        var snapshot = fresh;
        var accepted =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            verifyKey.run();
                            var current = check(p, id, command, request, expectedHead);
                            if (current.prior() != null)
                                return new Admission(current.prior(), 0, false);
                            var sealed = current.completed();
                            if (parent.epoch() != sealed.epoch()
                                    || !parent.event().equals(sealed.event()))
                                throw new ApiProblem(409, "REVIEW_CONTINUATION_PARENT_CHANGED");
                            String target = current.alreadyAdmitted();
                            String mode = "HEAD_ALREADY_ADMITTED";
                            boolean advance = target == null;
                            if (advance) {
                                if (snapshot == null)
                                    throw new ApiProblem(409, "REVIEW_CONTINUATION_PARENT_CHANGED");
                                if (!changedHead) requireProgress(sealed, snapshot, sourceReady);
                                var lineage =
                                        store.json
                                                .createObjectNode()
                                                .put("parent_event_id", id)
                                                .put(
                                                        "same_head_attempt",
                                                        changedHead ? 0 : sameHeadAttempts(old) + 1)
                                                .put("source_ready", sourceReady);
                                if (!changedHead)
                                    lineage.put(
                                            "root_event_id",
                                            old.path(LINEAGE).path("root_event_id").asText(id));
                                target =
                                        store.insertContinuation(
                                                p, snapshot, sealed.event(), lineage);
                                store.audit(p, "CONTINUATION_ADMIT", target, lineage);
                                mode = changedHead ? "CHANGED_HEAD" : "SAME_HEAD";
                            }
                            var receipt =
                                    Map.<String, Object>of(
                                            "original_event_id",
                                            id,
                                            "target_event_id",
                                            target,
                                            "expected_head",
                                            expectedHead,
                                            "mode",
                                            mode,
                                            "state",
                                            advance ? "PENDING" : "SKIPPED");
                            ReviewControls.record(
                                    store, p, id, ACTION, reason, command, request, receipt);
                            return new Admission(receipt, sealed.epoch(), advance);
                        });

        if (accepted.advance()) {
            var claim =
                    store.authorized(
                            p,
                            "reviews:write",
                            () -> {
                                verifyKey.run();
                                if (store.requireJava(p, parent.repository()) != accepted.epoch())
                                    throw new ApiProblem(409, "REVIEW_CONSUMER_CHANGED");
                                String target = (String) accepted.receipt().get("target_event_id");
                                var event = store.owned(p, target);
                                if (!"PENDING".equals(event.get("state"))
                                        || event.get("lease_hash") != null
                                        || !store.latest(p, event)) return null;
                                return store.claim(p, target, 90000);
                            });
            if (claim != null) business.advanceClaimed(p, claim, verifyKey);
        }
        return response(p, accepted.receipt());
    }

    private Map<String, Object> response(ApiAccess.Principal p, Map<String, Object> receipt) {
        return Map.of(
                "continuation",
                receipt,
                "event",
                store.view(p, (String) receipt.get("target_event_id")));
    }

    private Check check(
            ApiAccess.Principal p, String id, String command, String request, String head) {
        var owned = store.owned(p, id);
        String repo = (String) owned.get("repository");
        long epoch = store.requireJava(p, repo);
        var event =
                store.rows(
                                "SELECT * FROM agent_review_event WHERE scope_key=? AND event_id=?"
                                        + " FOR UPDATE",
                                ReviewStore.scope(p),
                                id)
                        .getFirst();
        if (!inconclusive(store, event))
            throw new ApiProblem(409, "REVIEW_NOT_COMPLETED_INCONCLUSIVE");
        var snapshot = store.parse((String) event.get("snapshot_json"));
        var frozen = snapshot.path("review_configuration");
        var client = store.access.lockedClient(p.clientId());
        store.access.requireGrant(
                client,
                frozen.path("capability_id").asText(),
                frozen.path("capability_version").asText());
        var task = completedTask(store, event);
        if (task == null
                || !store.parse((String) event.get("result_json"))
                        .equals(store.parse((String) task.get("task_result")))
                || !frozen.path("capability_id").asText().equals(task.get("capability_id"))
                || !frozen.path("capability_version")
                        .asText()
                        .equals(task.get("capability_version")))
            throw new ApiProblem(409, "REVIEW_CONTINUATION_UNPROVEN");
        var bound =
                store.rows(
                        "SELECT resource_id,revision,sha256 FROM agent_api_task_context"
                                + " WHERE task_id=? ORDER BY ordinal",
                        event.get("task_id"));
        var refs =
                ContextResources.parseRefs(store.json.valueToTree(Map.of("context_refs", bound)));
        var stored = store.rows("SELECT refs_json FROM agent_review_evidence WHERE event_id=?", id);
        if (refs.isEmpty()
                || stored.size() != 1
                || !refs.equals(
                        ContextResources.parseRefs(
                                store.json
                                        .createObjectNode()
                                        .set(
                                                "context_refs",
                                                store.parse(
                                                        (String)
                                                                stored.getFirst()
                                                                        .get("refs_json"))))))
            throw new ApiProblem(409, "REVIEW_CONTINUATION_CONTEXT_UNPROVEN");
        resources.freeze(p, refs);
        var prior = ReviewControls.replay(store, p, command, request);
        if (prior != null) return new Check(prior, null, null);

        var completed = new Completed(event, snapshot, (String) task.get("run_id"), epoch);
        if (!repo.equals(snapshot.path("repository").asText())
                || completed.number() < 1
                || completed.number() > Integer.MAX_VALUE
                || completed.number() != snapshot.path("number").asLong()
                || !"PR".equals(snapshot.path("kind").asText())
                || !"open".equals(snapshot.path("state").asText())
                || flag(snapshot, "merged")
                || !event.get("head_sha").equals(snapshot.path("head_sha").asText())
                || !event.get("base_sha").equals(snapshot.path("base_sha").asText())
                || snapshot.path("history_expired").asBoolean()
                || !"OPEN".equals(task.get("work_status"))
                || event.get("attention_id") != null
                || event.get("lease_hash") != null
                || ((Number) event.get("lease_until")).longValue() > store.now())
            throw new ApiProblem(409, "REVIEW_CONTINUATION_UNSAFE");
        ReviewStore.sha(snapshot.path("head_sha").asText());
        ReviewStore.sha(snapshot.path("base_sha").asText());
        store.requireUnpaused(p, id);
        appliedEffects(store, p, repo, completed.number(), head);

        boolean changed = !head.equals(event.get("head_sha"));
        if (changed) {
            var matching =
                    store.rows(
                            "SELECT event_id FROM agent_review_event WHERE scope_key=? AND"
                                    + " repository=? AND item_number=? AND kind='PR' AND head_sha=?"
                                    + " ORDER BY created_at DESC,event_id DESC LIMIT 1",
                            ReviewStore.scope(p),
                            repo,
                            completed.number(),
                            head);
            if (!matching.isEmpty())
                return new Check(null, completed, (String) matching.getFirst().get("event_id"));
        }
        if (!store.latest(p, event)) throw new ApiProblem(409, "REVIEW_SUPERSEDED");
        if (!changed) {
            if (sameHeadAttempts(snapshot) >= MAX_SAME_HEAD)
                throw new ApiProblem(409, "REVIEW_CONTINUATION_EXHAUSTED");
            if (cooldownUntil(event, snapshot) > store.now())
                throw new ApiProblem(409, "REVIEW_CONTINUATION_COOLDOWN");
        }
        return new Check(null, completed, null);
    }

    static void appliedEffects(
            ReviewStore store, ApiAccess.Principal p, String repo, long number, String head) {
        store.requireNoUncertainEffects(p, repo, number);
        if (!store.rows(
                        "SELECT delivery_id FROM agent_review_delivery WHERE repository=?"
                                + " AND item_number=? AND head_sha=? AND state='PUBLISHED' LIMIT 1",
                        repo,
                        number,
                        head)
                .isEmpty()) throw new ApiProblem(409, "REVIEW_HEAD_ALREADY_PUBLISHED");
    }

    private JsonNode collect(ApiAccess.Principal p, Completed parent, String head, String base) {
        var fresh =
                store.normalize(p, collector.snapshot(parent.repository(), parent.number(), "PR"));
        if (!"open".equals(fresh.path("state").asText()) || fresh.path("merged").asBoolean())
            throw new ApiProblem(409, "REVIEW_SOURCE_CLOSED");
        if (fresh.path("draft").asBoolean()) throw new ApiProblem(409, "REVIEW_SOURCE_DRAFT");
        if (!head.equals(fresh.path("head_sha").asText())
                || !base.equals(fresh.path("base_sha").asText())
                || !base.equals(
                        collector.requireOpenHead(parent.repository(), parent.number(), head)))
            throw new ApiProblem(409, "REVIEW_HEAD_CHANGED_DURING_COLLECTION");
        return fresh;
    }

    private void requireProgress(Completed parent, JsonNode fresh, boolean sourceReady) {
        var old = parent.snapshot();
        var cause = cause(store, parent.event(), old, parent.run());
        boolean changed = !codeEvidence(old).equals(codeEvidence(fresh));
        if (isSourceCause(cause)) {
            if (!sourceReady)
                throw new ApiProblem(409, "REVIEW_CONTINUATION_SOURCE_PROOF_REQUIRED");
            if (sameHeadAttempts(old) == 0 || changed) return;
        } else if (changed && inlineComplete(fresh)) return;
        else if (cause == Cause.CI_EVIDENCE_PENDING
                && flag(fresh.path("ci"), "complete")
                && flag(fresh.path("ci"), "passed")
                && !flag(fresh.path("ci"), "pending")) return;
        throw new ApiProblem(409, "REVIEW_CONTINUATION_EVIDENCE_UNCHANGED");
    }

    static boolean inconclusive(ReviewStore store, Map<String, Object> event) {
        if (!"DONE".equals(event.get("state"))
                || event.get("import_id") != null
                || !"PR".equals(event.get("kind"))
                || !SOURCES.contains(event.get("source"))
                || event.get("task_id") == null
                || !(event.get("result_json") instanceof String raw)) return false;
        return inconclusiveResult(store.parse(raw));
    }

    static boolean inconclusiveResult(JsonNode result) {
        if (!"INCONCLUSIVE".equals(result.path("review_verdict").asText())
                || !"RECOMMENDATION".equals(result.path("decision").asText())) return false;
        try {
            ReviewPolicy.validate(result);
            return true;
        } catch (ApiProblem invalid) {
            return false;
        }
    }

    static String openFilter() {
        return " AND "
                + CURRENT_NATIVE_PR
                + " AND JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.decision'))='RECOMMENDATION'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.review_verdict'))='INCONCLUSIVE'"
                + " AND EXISTS (SELECT 1"
                + SCOPED_TASK
                + " WHERE "
                + SCOPED_COMPLETION
                + ")";
    }

    /**
     * A current unfinished native review remains visible even when automatic intake deduplicates.
     */
    static Map<Object, Map<String, Object>> projections(
            ReviewStore store, List<Map<String, Object>> events, String scope, String repo) {
        var ids =
                events.stream()
                        .filter(
                                e ->
                                        "DONE".equals(e.get("state"))
                                                && "PR".equals(e.get("kind"))
                                                && e.get("import_id") == null
                                                && e.get("task_id") != null)
                        .map(e -> e.get("event_id"))
                        .toList();
        if (ids.isEmpty()) return Map.of();
        var args = new ArrayList<Object>(List.of(scope, repo));
        args.addAll(ids);
        var result = new HashMap<Object, Map<String, Object>>();
        for (var row :
                store.rows(
                        "SELECT e.event_id,e.result_json,e.updated_at,a.detail_json AS analysis,"
                                + " l.detail_json AS lineage,CASE WHEN EXISTS(SELECT 1 FROM"
                                + " agent_tool_call c WHERE c.run_id=t.run_id AND"
                                + " c.session_id=t.session_id AND "
                                + FAILED_READ
                                + ") THEN 1 ELSE 0 END AS source_failure,CASE WHEN EXISTS(SELECT 1"
                                + " FROM agent_review_runtime_policy p WHERE"
                                + " p.scope_key=e.scope_key AND p.event_id=e.event_id AND"
                                + " p.paused=TRUE) THEN 1 ELSE 0 END AS paused FROM"
                                + " agent_review_event e JOIN agent_review_repository cfg ON"
                                + " cfg.scope_key=e.scope_key AND cfg.repository=e.repository JOIN"
                                + " agent_review_execution x ON x.event_id=e.event_id AND"
                                + " x.task_id=e.task_id AND x.attempt_id=e.attempt_id AND"
                                + " x.input_id=e.input_id JOIN agent_api_task t ON"
                                + " t.task_id=x.task_id AND t.client_id=cfg.client_id LEFT JOIN"
                                + " agent_api_session_scope b ON b.session_id=t.session_id JOIN"
                                + " agent_run r ON r.run_id=t.run_id AND r.session_id=t.session_id"
                                + " LEFT JOIN agent_review_audit a ON a.scope_key=e.scope_key AND"
                                + " a.entity_id=e.event_id AND a.action='CONTINUATION_REQUIRED'"
                                + " LEFT JOIN agent_review_audit l ON l.scope_key=e.scope_key AND"
                                + " l.entity_id=e.event_id AND l.action='CONTINUATION_ADMIT' WHERE"
                                + " e.scope_key=? AND e.repository=? AND"
                                + " t.result_status='VALIDATED' AND r.status='COMPLETED' AND"
                                + " t.protocol_version=2 AND ((b.session_id IS NULL AND"
                                + " cfg.business_tenant='' AND cfg.business_subject='') OR"
                                + " (b.client_id=t.client_id AND"
                                + " b.business_tenant=cfg.business_tenant AND"
                                + " b.business_subject=cfg.business_subject)) AND e.event_id IN ("
                                + String.join(",", Collections.nCopies(ids.size(), "?"))
                                + ") AND "
                                + CURRENT_NATIVE_PR,
                        args.toArray())) {
            if (!(row.get("result_json") instanceof String raw)
                    || !inconclusiveResult(store.parse(raw))) continue;
            Cause cause = Cause.ANALYSIS_INCOMPLETE;
            if (((Number) row.get("source_failure")).intValue() == 1)
                cause = Cause.CODE_RESOURCE_BLOCKED;
            else if (row.get("analysis") instanceof String diagnostic) {
                String recorded = store.parse(diagnostic).path("cause").asText();
                for (var candidate : Cause.values())
                    if (candidate.name().equals(recorded)) cause = candidate;
            }
            int attempts =
                    row.get("lineage") instanceof String lineage
                            ? store.parse(lineage).path("same_head_attempt").asInt()
                            : 0;
            long eligibleAt =
                    attempts == 0 ? 0 : ((Number) row.get("updated_at")).longValue() + COOLDOWN_MS;
            String status =
                    ((Number) row.get("paused")).intValue() == 1
                            ? "PAUSED"
                            : attempts >= MAX_SAME_HEAD
                                    ? "EXHAUSTED"
                                    : eligibleAt > store.now() ? "COOLDOWN" : "ACTION_REQUIRED";
            String action =
                    switch (status) {
                        case "PAUSED" -> "RESOLVE_PAUSE";
                        case "EXHAUSTED" -> "REVIEW_MANUALLY";
                        case "COOLDOWN" -> "WAIT_FOR_COOLDOWN";
                        default ->
                                switch (cause) {
                                    case CODE_RESOURCE_BLOCKED -> "VERIFY_RUNTIME_SOURCE_READINESS";
                                    case CODE_COVERAGE_INCOMPLETE -> "VERIFY_COMPLETE_DIFF";
                                    case CI_EVIDENCE_PENDING -> "VERIFY_UPDATED_CI";
                                    case ANALYSIS_INCOMPLETE ->
                                            "PROVIDE_NEW_EVIDENCE_OR_REVIEW_MANUALLY";
                                };
                    };
            result.put(
                    row.get("event_id"),
                    Map.of(
                            "status",
                            status,
                            "cause",
                            cause.name(),
                            "action",
                            action,
                            "same_head_attempts",
                            attempts,
                            "same_head_limit",
                            MAX_SAME_HEAD,
                            "next_eligible_at",
                            "COOLDOWN".equals(status) ? eligibleAt : 0));
        }
        return result;
    }

    /** Exact accepted attempt, task, run and WorkItem scope. */
    static Map<String, Object> completedTask(ReviewStore store, Map<String, Object> event) {
        var rows =
                store.rows(
                        "SELECT r.run_id,t.result_json AS"
                            + " task_result,t.capability_id,t.capability_version,w.status AS"
                            + " work_status FROM agent_review_event e JOIN agent_review_repository"
                            + " c ON c.scope_key=e.scope_key AND c.repository=e.repository JOIN"
                            + " agent_review_execution x ON x.event_id=e.event_id AND"
                            + " x.input_id=e.input_id AND x.attempt_id=e.attempt_id AND"
                            + " x.task_id=e.task_id AND x.attempt_no=(SELECT MAX(y.attempt_no) FROM"
                            + " agent_review_execution y WHERE y.event_id=e.event_id) JOIN"
                            + " agent_api_task t ON t.task_id=x.task_id AND t.client_id=c.client_id"
                            + " JOIN agent_run r ON r.run_id=t.run_id AND r.session_id=t.session_id"
                            + " LEFT JOIN agent_api_session_scope b ON b.session_id=t.session_id"
                            + " JOIN agent_work_item w ON w.work_id=e.work_id AND"
                            + " w.client_id=c.client_id AND w.business_tenant=c.business_tenant AND"
                            + " w.business_subject=c.business_subject JOIN agent_work_attempt a ON"
                            + " a.attempt_id=x.attempt_id AND a.work_id=w.work_id AND"
                            + " a.input_id=x.input_id AND a.task_id=t.task_id JOIN agent_work_input"
                            + " i ON i.input_id=a.input_id AND i.work_id=w.work_id AND"
                            + " i.task_id=t.task_id WHERE e.event_id=? AND e.scope_key=? AND"
                            + " r.status='COMPLETED' AND t.result_status='VALIDATED' AND"
                            + " t.protocol_version=2 AND ((b.session_id IS NULL AND"
                            + " c.business_tenant='' AND c.business_subject='') OR"
                            + " (b.client_id=t.client_id AND b.business_tenant=c.business_tenant"
                            + " AND b.business_subject=c.business_subject))",
                        event.get("event_id"),
                        event.get("scope_key"));
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    static Cause cause(
            ReviewStore store, Map<String, Object> event, JsonNode snapshot, String run) {
        if (!store.rows(
                        "SELECT c.call_id FROM agent_tool_call c WHERE c.run_id=? AND "
                                + FAILED_READ
                                + " LIMIT 1",
                        run)
                .isEmpty()) return Cause.CODE_RESOURCE_BLOCKED;
        var rows =
                store.rows(
                        "SELECT comparison_json FROM agent_review_evidence WHERE event_id=?",
                        event.get("event_id"));
        if (rows.isEmpty()) return Cause.CODE_COVERAGE_INCOMPLETE;
        var expected = store.parse((String) rows.getFirst().get("comparison_json"));
        if (!expected.isEmpty()
                && !ReviewEvidence.delivered(
                        expected, store.json.valueToTree(ResourceDiffCoverage.read(store.db, run))))
            return Cause.CODE_COVERAGE_INCOMPLETE;
        var result = store.parse((String) event.get("result_json"));
        if (inlineComplete(snapshot)
                && snapshot.path("head_sha").asText().equals(result.path("reviewed_head").asText())
                && pendingCiOnly(snapshot.path("ci"))) return Cause.CI_EVIDENCE_PENDING;
        return inlineComplete(snapshot) || !expected.isEmpty()
                ? Cause.ANALYSIS_INCOMPLETE
                : Cause.CODE_COVERAGE_INCOMPLETE;
    }

    static boolean isSourceCause(Cause cause) {
        return cause == Cause.CODE_RESOURCE_BLOCKED || cause == Cause.CODE_COVERAGE_INCOMPLETE;
    }

    private static boolean inlineComplete(JsonNode snapshot) {
        if (!flag(snapshot, "complete_diff")
                || !snapshot.path("files").isArray()
                || snapshot.path("files").isEmpty()) return false;
        for (var file : snapshot.path("files")) if (!ReviewPolicy.completePatch(file)) return false;
        return true;
    }

    private static boolean pendingCiOnly(JsonNode ci) {
        if (!flag(ci, "pending")
                || !flag(ci, "complete")
                || flag(ci, "passed")
                || !ci.path("details").isArray()
                || !ci.path("failed_checks").isArray()
                || !ci.path("failed_checks").isEmpty()) return false;
        for (var check : ci.path("details"))
            if (!Set.of("pending", "queued", "in_progress", "requested", "waiting")
                    .contains(check.path("status").asText())) return false;
        return true;
    }

    /** Legacy inline reviews retain their reuse path. A pinned review needs matching tool pages. */
    static boolean pinnedDiffDelivered(ReviewStore store, Map<String, Object> event) {
        var rows =
                store.rows(
                        "SELECT comparison_json FROM agent_review_evidence WHERE event_id=?",
                        event.get("event_id"));
        if (rows.isEmpty()) return true;
        var expected = store.parse((String) rows.getFirst().get("comparison_json"));
        if (expected.isEmpty()) return true;
        var task = completedTask(store, event);
        return task != null
                && ReviewEvidence.delivered(
                        expected,
                        store.json.valueToTree(
                                ResourceDiffCoverage.read(store.db, (String) task.get("run_id"))));
    }

    private static boolean flag(JsonNode object, String name) {
        return object.path(name).isBoolean() && object.path(name).booleanValue();
    }

    private static JsonNode codeEvidence(JsonNode snapshot) {
        var code = (ObjectNode) snapshot.deepCopy();
        code.retain(
                List.of(
                        "base_sha",
                        "head_sha",
                        "files",
                        "complete_diff",
                        "body",
                        "discussion",
                        "reviews",
                        "review_comments"));
        return code;
    }

    static int sameHeadAttempts(JsonNode snapshot) {
        return snapshot.path(LINEAGE).path("same_head_attempt").asInt();
    }

    static long cooldownUntil(Map<String, Object> event, JsonNode snapshot) {
        return sameHeadAttempts(snapshot) == 0
                ? 0
                : ((Number) event.get("updated_at")).longValue() + COOLDOWN_MS;
    }
}
