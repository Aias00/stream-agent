package org.streamagent.domain.review;

import org.streamagent.domain.access.ApiProblem;

import java.util.*;

/** Read-only, allowlisted projections. Never reads free-form ledger messages or claims work. */
public final class ReviewReadOnlyStatus {
    private ReviewReadOnlyStatus() {}

    public static final Set<String> STATES =
            Set.of(
                    "PENDING",
                    "DISPATCHING",
                    "RUNNING",
                    "RECOVERING",
                    "UNKNOWN",
                    "PREPARATION_HELD",
                    "SUPERSEDED",
                    "DONE",
                    "FAILED",
                    "ANSWERED",
                    "MERGED",
                    "STOPPED",
                    "WAITING",
                    "WAITING_INPUT",
                    "BLOCKED",
                    "COMPLETED",
                    "CANCELLED",
                    "PROCESSING",
                    "SUBMITTING",
                    "SUBMITTED",
                    "DELIVERED",
                    "IGNORED");
    private static final Set<String> SUPERSESSION =
            Set.of("NEWER_EVIDENCE", "SOURCE_CLOSED", "SOURCE_MERGED", "OTHER");
    private static final Set<String> PREPARATION = Set.of("RETRY", "HELD", "READY");
    private static final Set<String> RECONCILIATION =
            Set.of("PENDING", "HELD", "EXHAUSTED", "RECONCILED");
    private static final Set<String> PREPARATION_CODES =
            Set.of(
                    "REVIEW_SOURCE_CACHE_BUSY",
                    "REVIEW_SOURCE_FETCH_TIMEOUT",
                    "REVIEW_SOURCE_FETCH_FAILED",
                    "REVIEW_GITHUB_HTTP_FAILURE",
                    "REVIEW_GITHUB_INTERRUPTED",
                    "RATE_LIMITED",
                    "REQUEST_LIMITED",
                    "CONTEXT_STORAGE_LIMITED",
                    "REVIEW_EVIDENCE_BUDGET_EXCEEDED",
                    "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                    "REVIEW_PINNED_RESOURCE_REQUIRED",
                    "REVIEW_SOURCE_SCOPE_DENIED",
                    "REVIEW_FROZEN_SOURCE_NOT_PREPARABLE",
                    "REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE",
                    "REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED",
                    "REVIEW_SOURCE_PATH_UNSAFE",
                    "REVIEW_SOURCE_IDENTITY_UNSAFE",
                    "REVIEW_SOURCE_CLOSED",
                    "REVIEW_SOURCE_DRAFT",
                    "REVIEW_EXPECTED_HEAD_MISMATCH",
                    "REVIEW_EXPECTED_BASE_MISMATCH",
                    "REVIEW_INVALID_SOURCE_STATUS",
                    "REVIEW_HEAD_ALREADY_PUBLISHED",
                    "REVIEW_SOURCE_NOT_BARE",
                    "REVIEW_SOURCE_CACHE_UNAVAILABLE",
                    "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                    "REVIEW_SOURCE_CONFIG_UNSAFE",
                    "REVIEW_SOURCE_OBJECTS_INCOMPLETE",
                    "REVIEW_SOURCE_COMMAND_FAILED",
                    "RESOURCE_SOURCE_NOT_FOUND",
                    "RESOURCE_SOURCE_UNAVAILABLE",
                    "RESOURCE_SOURCE_MISMATCH",
                    "RESOURCE_COMPARISON_TOO_LARGE",
                    "REVIEW_GITHUB_FORBIDDEN",
                    "REVIEW_GITHUB_RESPONSE_TOO_LARGE",
                    "REVIEW_GITHUB_INVALID_JSON",
                    "RESOURCE_OUTPUT_TOO_LARGE",
                    "RESOURCE_COMMAND_FAILED",
                    "RESOURCE_READ_TEMPORARILY_UNAVAILABLE",
                    "RESOURCE_INVALID_ARGUMENT");
    private static final Set<String> RECONCILIATION_CODES =
            Set.of(
                    "RECEIPT_RECORDED",
                    "RECONCILED",
                    "DELIVERY_NOT_STARTED",
                    "INVALID_DELIVERY_REQUEST",
                    "DELIVERY_TOOL_MISMATCH",
                    "RECONCILIATION_HELD",
                    "DELIVERY_REMOTE_NOT_FOUND",
                    "RECONCILIATION_RETRY_LATER",
                    "RECONCILIATION_UNAVAILABLE",
                    "REVIEW_DELIVERY_NOT_FOUND",
                    "REVIEW_DELIVERY_AMBIGUOUS",
                    "IMPORTED_REVIEW_IS_READ_ONLY",
                    "REVIEW_INTENT_QUARANTINED",
                    "REVIEW_CONSUMER_NOT_JAVA",
                    "REVIEW_RESOURCE_MISMATCH",
                    "REVIEW_PUBLISHED_RECEIPT_MISSING",
                    "REVIEW_DELIVERY_STATE_UNEXPECTED",
                    "REVIEW_INVALID_ACTOR",
                    "REVIEW_RECONCILIATION_ACTOR_MISMATCH",
                    "REVIEW_INVALID_RECONCILIATION_RESPONSE",
                    "REVIEW_RECONCILIATION_INCOMPLETE",
                    "REVIEW_MULTIPLE_MATCHING_RECEIPTS",
                    "REVIEW_REMOTE_NOT_FOUND",
                    "INVALID_DELIVERY_RECEIPT",
                    "REVIEW_GITHUB_HTTP_FAILURE",
                    "REVIEW_GITHUB_FORBIDDEN",
                    "RATE_LIMITED");

    public record Filters(
            String state,
            String supersession,
            String preparation,
            String reconciliation,
            String continuation) {
        public Filters(
                String state, String supersession, String preparation, String reconciliation) {
            this(state, supersession, preparation, reconciliation, null);
        }

        public Filters {
            validate(state, STATES);
            validate(supersession, SUPERSESSION);
            validate(preparation, PREPARATION);
            validate(reconciliation, RECONCILIATION);
            validate(continuation, Set.of("OPEN"));
        }

        public static Filters none() {
            return new Filters(null, null, null, null);
        }

        private static void validate(String value, Set<String> choices) {
            if (value != null && !choices.contains(value))
                throw new ApiProblem(400, "INVALID_REVIEW_STATUS_FILTER");
        }
    }

    // Both filtering and enrichment use exactly this association path. In particular, neither a
    // foreign operation reference nor a matching client alone establishes business/event ownership.
    private static final String RECON_JOINS =
            " JOIN agent_delivery_tool_call o ON o.operation_id=d.operation_id JOIN agent_api_task"
                + " t ON t.task_id=o.task_id AND t.task_id=e.task_id LEFT JOIN"
                + " agent_api_session_scope b ON b.session_id=t.session_id JOIN"
                + " agent_review_repository c ON c.scope_key=e.scope_key AND"
                + " c.repository=e.repository AND c.client_id=t.client_id AND ((b.session_id IS"
                + " NULL AND c.business_tenant='' AND c.business_subject='') OR"
                + " (b.client_id=t.client_id AND c.business_tenant=b.business_tenant AND"
                + " c.business_subject=b.business_subject)) JOIN agent_delivery_reconciliation q ON"
                + " q.operation_id=o.operation_id AND q.client_id=t.client_id";
    private static final String RECON_MATCH =
            "d.event_id=e.event_id AND d.scope_key=e.scope_key AND d.repository=e.repository AND"
                + " d.item_number=e.item_number AND d.head_sha=e.head_sha AND d.import_id IS NULL"
                + " AND e.import_id IS NULL";
    private static final String RECON_FROM =
            " FROM agent_review_delivery d" + RECON_JOINS + " WHERE " + RECON_MATCH + " ";
    private static final String UNSTARTED =
            "e.import_id IS NULL AND e.task_id IS NULL AND e.work_id IS NULL AND e.input_id IS NULL"
                + " AND e.attempt_id IS NULL AND NOT EXISTS (SELECT 1 FROM agent_review_execution x"
                + " WHERE x.event_id=e.event_id)";

    private static String active(String value) {
        return UNSTARTED
                + ("RETRY".equals(value)
                        ? " AND e.state='PENDING' AND e.diagnostic='PREPARATION_RETRY_WAIT'"
                        : " AND e.state='PREPARATION_HELD'");
    }

    /** Append only static SQL; user values are always bound parameters, before LIMIT. */
    static String where(Filters f, List<Object> args) {
        String sql = "";
        if (f.state() != null) {
            sql += " AND e.state=?";
            args.add(f.state());
        }
        if (f.supersession() != null) {
            sql += " AND e.state='SUPERSEDED'";
            if ("OTHER".equals(f.supersession()))
                sql +=
                        " AND (e.diagnostic IS NULL OR e.diagnostic NOT IN"
                                + " ('NEWER_EVIDENCE','SOURCE_CLOSED','SOURCE_MERGED'))";
            else {
                sql += " AND e.diagnostic=?";
                args.add(f.supersession());
            }
        }
        if (f.preparation() != null) {
            sql +=
                    " AND e.import_id IS NULL AND EXISTS (SELECT 1 FROM"
                            + " agent_review_preparation_failure p WHERE p.event_id=e.event_id AND"
                            + " p.scope_key=e.scope_key AND p.status=?";
            args.add(f.preparation());
            if (!"READY".equals(f.preparation())) sql += " AND " + active(f.preparation());
            sql += ")";
        }
        if (f.reconciliation() != null) {
            sql += " AND EXISTS (SELECT 1" + RECON_FROM + " AND q.state=?)";
            args.add(f.reconciliation());
        }
        if (f.continuation() != null) sql += ReviewInconclusiveContinuation.openFilter();
        return sql;
    }

    private static String safe(Object code, Set<String> allow, String fallback) {
        return code instanceof String s && allow.contains(s) ? s : fallback;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0;
    }

    private static String preparationSummary(String status, boolean active) {
        if (!active) return "READY".equals(status) ? "准备已恢复；保留失败历史。" : "准备失败历史记录；当前未处于准备失败等待。";
        return "RETRY".equals(status) ? "准备暂时失败，等待重试。" : "准备需要人工关注。";
    }

    private static String reconciliationSummary(String status) {
        return switch (status) {
            case "PENDING" -> "等待核实发布回执。";
            case "HELD" -> "回执核实需要人工关注。";
            case "EXHAUSTED" -> "回执核实次数已用尽。";
            case "RECONCILED" -> "已核实发布回执。";
            default -> "回执核实状态未知。";
        };
    }

    private static String preparationReason(String code) {
        return switch (code) {
            case "REVIEW_EVIDENCE_BUDGET_EXCEEDED",
                    "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                    "RESOURCE_OUTPUT_TOO_LARGE",
                    "RESOURCE_COMPARISON_TOO_LARGE",
                    "CONTEXT_STORAGE_LIMITED" ->
                    "证据或上下文超过安全预算。";
            case "REVIEW_SOURCE_CACHE_BUSY",
                    "REVIEW_SOURCE_FETCH_TIMEOUT",
                    "REVIEW_SOURCE_FETCH_FAILED",
                    "REVIEW_GITHUB_HTTP_FAILURE",
                    "REVIEW_GITHUB_INTERRUPTED",
                    "RATE_LIMITED",
                    "REQUEST_LIMITED",
                    "RESOURCE_READ_TEMPORARILY_UNAVAILABLE" ->
                    "证据读取暂时不可用或受到限流。";
            case "REVIEW_PINNED_RESOURCE_REQUIRED",
                    "REVIEW_SOURCE_SCOPE_DENIED",
                    "REVIEW_FROZEN_SOURCE_NOT_PREPARABLE",
                    "REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED",
                    "REVIEW_SOURCE_PATH_UNSAFE",
                    "REVIEW_SOURCE_NOT_BARE",
                    "REVIEW_SOURCE_IDENTITY_UNSAFE",
                    "REVIEW_SOURCE_CONFIG_UNSAFE",
                    "RESOURCE_SOURCE_MISMATCH",
                    "RESOURCE_INVALID_ARGUMENT",
                    "REVIEW_GITHUB_FORBIDDEN" ->
                    "资源来源或读取权限未通过安全校验。";
            case "REVIEW_GITHUB_RESPONSE_TOO_LARGE",
                    "REVIEW_GITHUB_INVALID_JSON",
                    "REVIEW_INVALID_SOURCE_STATUS" ->
                    "外部证据返回内容未通过格式或大小校验。";
            case "REVIEW_SOURCE_CLOSED",
                    "REVIEW_SOURCE_DRAFT",
                    "REVIEW_EXPECTED_HEAD_MISMATCH",
                    "REVIEW_EXPECTED_BASE_MISMATCH" ->
                    "拉取请求状态或提交发生变化，需要重新核对当前版本。";
            case "REVIEW_HEAD_ALREADY_PUBLISHED" -> "当前提交已有发布回执，需要核对现有审阅记录。";
            case "REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE",
                    "REVIEW_SOURCE_CACHE_UNAVAILABLE",
                    "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                    "REVIEW_SOURCE_OBJECTS_INCOMPLETE",
                    "REVIEW_SOURCE_COMMAND_FAILED",
                    "RESOURCE_SOURCE_NOT_FOUND",
                    "RESOURCE_SOURCE_UNAVAILABLE",
                    "RESOURCE_COMMAND_FAILED" ->
                    "准备所需的代码或资源不可用。";
            default -> "暂无可公开的失败原因说明。";
        };
    }

    private static String reconciliationReason(Object rawCode) {
        String code = safe(rawCode, RECONCILIATION_CODES, "RECONCILIATION_UNAVAILABLE");
        return switch (code) {
            case "RECEIPT_RECORDED", "RECONCILED" -> "已记录匹配的发布回执。";
            case "DELIVERY_REMOTE_NOT_FOUND",
                    "REVIEW_DELIVERY_NOT_FOUND",
                    "REVIEW_REMOTE_NOT_FOUND",
                    "REVIEW_PUBLISHED_RECEIPT_MISSING" ->
                    "暂未找到匹配的发布回执。";
            case "REVIEW_DELIVERY_AMBIGUOUS", "REVIEW_MULTIPLE_MATCHING_RECEIPTS" ->
                    "存在多条候选回执，需要人工核实。";
            case "REVIEW_GITHUB_HTTP_FAILURE",
                    "REVIEW_GITHUB_FORBIDDEN",
                    "RATE_LIMITED",
                    "RECONCILIATION_RETRY_LATER" ->
                    "外部回执读取暂时不可用。";
            case "RECONCILIATION_UNAVAILABLE" -> "暂无可公开的对账原因说明。";
            default -> "对账安全检查尚未确认交付结果，需要人工核实。";
        };
    }

    /** Bounded batch reads per page (max 100 events), never an event-by-event ledger query. */
    static void enrich(
            ReviewStore store, List<Map<String, Object>> events, String scope, String repo) {
        if (events.isEmpty()) return;
        var args = new ArrayList<Object>(List.of(scope, repo));
        events.forEach(e -> args.add(e.get("event_id")));
        String selected =
                "e.scope_key=? AND e.repository=? AND e.event_id IN ("
                        + String.join(",", Collections.nCopies(events.size(), "?"))
                        + ")";
        var preparation =
                store.rows(
                        "SELECT"
                            + " p.event_id,p.status,p.attempts,p.due_at,p.error_code,p.updated_at,CASE"
                            + " WHEN p.status='RETRY' AND "
                                + active("RETRY")
                                + " OR p.status='HELD' AND "
                                + active("HELD")
                                + " THEN TRUE ELSE FALSE END AS active FROM agent_review_event e"
                                + " JOIN agent_review_preparation_failure p ON"
                                + " p.event_id=e.event_id AND p.scope_key=e.scope_key WHERE"
                                + " e.import_id IS NULL AND "
                                + selected,
                        args.toArray());
        // A correlated EXISTS is used for filtering; batch enrichment returns one row per eligible
        // delivery, preserving mixed operation states without multiplying event page rows.
        var reconciliations =
                store.rows(
                        "SELECT"
                            + " e.event_id,d.delivery_id,q.state,q.attempts,q.next_check_at,q.last_code,q.hold_reason"
                            + " FROM agent_review_event e JOIN agent_review_delivery d ON"
                            + " d.event_id=e.event_id"
                                + RECON_JOINS
                                + " WHERE "
                                + RECON_MATCH
                                + " AND "
                                + selected
                                + " ORDER BY d.delivery_id",
                        args.toArray());
        var byPreparation = new HashMap<Object, Map<String, Object>>();
        var continuations = ReviewInconclusiveContinuation.projections(store, events, scope, repo);
        var legacy = new HashMap<Object, List<Map<String, Object>>>();
        for (var row : preparation) {
            String status = safe(row.get("status"), PREPARATION, "UNKNOWN");
            boolean current = Boolean.TRUE.equals(row.get("active"));
            String code = safe(row.get("error_code"), PREPARATION_CODES, "PREPARATION_UNAVAILABLE");
            String summary = preparationSummary(status, current) + " " + preparationReason(code);
            long retry = current && "RETRY".equals(status) ? number(row.get("due_at")) : 0;
            var projection = new LinkedHashMap<String, Object>();
            projection.put("status", status);
            projection.put("active", current);
            projection.put("code", code);
            projection.put("summary", summary);
            projection.put("attempts", row.get("attempts"));
            projection.put("next_retry_at", retry);
            byPreparation.put(row.get("event_id"), projection);
            legacy.put(
                    row.get("event_id"),
                    List.of(
                            Map.of(
                                    "status",
                                    status,
                                    "attempts",
                                    row.get("attempts"),
                                    "due_at",
                                    retry,
                                    "error_code",
                                    code,
                                    "reason",
                                    summary,
                                    "updated_at",
                                    row.get("updated_at"))));
        }
        var byEvent = new HashMap<Object, List<Map<String, Object>>>();
        var byDelivery = new HashMap<Object, Map<String, Object>>();
        for (var row : reconciliations) {
            String status = safe(row.get("state"), RECONCILIATION, "UNKNOWN");
            var projection =
                    Map.<String, Object>of(
                            "status",
                            status,
                            "attempts",
                            row.get("attempts"),
                            "next_check_at",
                            "PENDING".equals(status) ? number(row.get("next_check_at")) : 0L,
                            "code",
                            safe(
                                    row.get("last_code"),
                                    RECONCILIATION_CODES,
                                    "RECONCILIATION_UNAVAILABLE"),
                            "hold_code",
                            safe(
                                    row.get("hold_reason"),
                                    RECONCILIATION_CODES,
                                    "RECONCILIATION_UNAVAILABLE"),
                            "summary",
                            reconciliationSummary(status)
                                    + " "
                                    + reconciliationReason(row.get("last_code"))
                                    + (row.get("hold_reason") == null
                                            ? ""
                                            : " " + reconciliationReason(row.get("hold_reason"))));
            byDelivery.put(row.get("delivery_id"), projection);
            var operation = new LinkedHashMap<>(projection);
            operation.put("delivery_id", row.get("delivery_id"));
            byEvent.computeIfAbsent(row.get("event_id"), k -> new ArrayList<>()).add(operation);
        }
        for (var event : events) {
            Map<String, Object> supersession = Map.of();
            if ("SUPERSEDED".equals(event.get("state"))) {
                String code = safe(event.get("diagnostic"), SUPERSESSION, "OTHER");
                String summary =
                        switch (code) {
                            case "NEWER_EVIDENCE" -> "已有更新的审阅证据，此事件已被取代。";
                            case "SOURCE_CLOSED" -> "来源事项已关闭，此事件已被取代。";
                            case "SOURCE_MERGED" -> "来源事项已合并，此事件已被取代。";
                            default -> "此事件已被取代。";
                        };
                supersession = Map.of("code", code, "summary", summary);
            }
            var operations = byEvent.getOrDefault(event.get("event_id"), List.of());
            event.put(
                    "read_only_status",
                    Map.of(
                            "supersession",
                            supersession,
                            "preparation",
                            byPreparation.getOrDefault(event.get("event_id"), Map.of()),
                            "continuation",
                            continuations.getOrDefault(event.get("event_id"), Map.of()),
                            "reconciliation",
                            Map.of(
                                    "states",
                                    operations.stream()
                                            .map(o -> o.get("status"))
                                            .distinct()
                                            .sorted()
                                            .toList(),
                                    "operations",
                                    operations)));
            if (event.containsKey("preparation_failure"))
                event.put(
                        "preparation_failure",
                        legacy.getOrDefault(event.get("event_id"), List.of()));
            if (event.get("deliveries") instanceof List<?> deliveries)
                for (var delivery : deliveries)
                    if (delivery instanceof Map<?, ?> map) {
                        @SuppressWarnings("unchecked")
                        var d = (Map<String, Object>) map;
                        d.put(
                                "reconciliation",
                                byDelivery.getOrDefault(d.get("delivery_id"), Map.of()));
                    }
        }
    }
}
