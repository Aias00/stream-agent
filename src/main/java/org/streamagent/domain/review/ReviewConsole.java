package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;

import java.util.*;

/** Console authority is checked by AdminSecurity on every request; never fabricates API keys. */
@Component
@ConditionalOnProperty(name = "agent.api.review-business-enabled", havingValue = "true")
public final class ReviewConsole {
    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean normalExecution;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.local-execution.publication.enabled:false}")
    private boolean publicationEnabled;

    private final ReviewStore store;
    private final org.streamagent.domain.security.TenantGovernance governance;

    public ReviewConsole(
            ReviewStore store, org.streamagent.domain.security.TenantGovernance governance) {
        this.store = store;
        this.governance = governance;
    }

    public Map<String, Object> repositories() {
        return Map.of(
                "implementation",
                "java-platform",
                "repositories",
                store.rows(
                        "SELECT"
                            + " r.scope_key,r.repository,r.client_id,r.business_tenant,r.business_subject,r.capability_id,r.capability_version,r.publication,c.owner,c.epoch"
                            + " FROM agent_review_repository r JOIN agent_api_client a ON"
                            + " a.client_id=r.client_id JOIN agent_review_consumer c ON"
                            + " c.repository=r.repository WHERE r.enabled=TRUE AND a.enabled=TRUE"
                            + " ORDER BY r.repository,r.scope_key"),
                "outbound_enabled",
                normalExecution,
                "automatic_collection",
                normalExecution,
                "publication_enabled",
                publicationEnabled,
                "unavailable",
                normalExecution
                        ? publicationEnabled
                                ? List.of(
                                        "Publication requires original repository ACL and future"
                                            + " gated event; imports and advice-only events remain"
                                            + " held")
                                : List.of(
                                        "Publication remains gated",
                                        "Imported execution history is read-only; unknown admission"
                                                + " is not retried")
                        : List.of(
                                "Normal execution not activated",
                                "Imported execution history is read-only"));
    }

    public Map<String, Object> repository(String scope, String repo) {
        var rows =
                store.rows(
                        "SELECT r.* FROM agent_review_repository r JOIN agent_api_client c ON"
                            + " c.client_id=r.client_id WHERE r.scope_key=? AND r.repository=? AND"
                            + " r.enabled=TRUE AND c.enabled=TRUE",
                        scope,
                        ReviewStore.repository(repo));
        if (rows.isEmpty()) throw new ApiProblem(404, "REVIEW_REPOSITORY_NOT_FOUND");
        return rows.getFirst();
    }

    public Map<String, Object> list(String scope, String repo, long before, int limit) {
        return list(scope, repo, before, limit, ReviewReadOnlyStatus.Filters.none());
    }

    public Map<String, Object> list(
            String scope,
            String repo,
            long before,
            int limit,
            ReviewReadOnlyStatus.Filters filters) {
        var configuration = repository(scope, repo);
        repo = ReviewStore.repository(repo);
        if (limit < 1 || limit > 100 || before < 1)
            throw new ApiProblem(400, "INVALID_REVIEW_PAGE");
        var args = new ArrayList<Object>(List.of(scope, repo, before));
        String statusWhere = ReviewReadOnlyStatus.where(filters, args);
        args.add(limit);
        var rows =
                store.rows(
                        "SELECT"
                            + " e.event_id,e.legacy_id,e.item_number,e.kind,e.head_sha,e.state,e.work_id,e.task_id,e.input_id,e.attempt_id,e.diagnostic,e.created_at,e.updated_at,e.import_id"
                            + " AS summary_import_id,COALESCE(e.legacy_id,e.created_at) AS"
                            + " page_position,COALESCE(p.revision,0) AS"
                            + " revision,COALESCE(p.paused,FALSE) AS paused FROM agent_review_event"
                            + " e LEFT JOIN agent_review_runtime_policy p ON p.event_id=e.event_id"
                            + " AND p.scope_key=e.scope_key WHERE e.scope_key=? AND e.repository=?"
                            + " AND (e.import_id IS NULL OR e.import_id NOT IN (SELECT import_id"
                            + " FROM agent_review_import WHERE status='PURGED')) AND"
                            + " COALESCE(e.legacy_id,e.created_at)<?"
                                + statusWhere
                                + " ORDER BY COALESCE(e.legacy_id,e.created_at) DESC,e.event_id"
                                + " LIMIT ?",
                        args.toArray());
        executionSummaries(rows, configuration);
        ReviewReadOnlyStatus.enrich(store, rows, scope, repo);
        return Map.of(
                "implementation",
                "java-platform",
                "items",
                rows,
                "next_before",
                rows.size() == limit ? rows.getLast().get("page_position") : 0);
    }

    /** One bounded read for the page, using frozen task metadata, never current Agent settings. */
    private void executionSummaries(
            List<Map<String, Object>> events, Map<String, Object> configuration) {
        var ids = new LinkedHashSet<String>();
        var eligible =
                Collections.newSetFromMap(new IdentityHashMap<Map<String, Object>, Boolean>());
        for (var event : events) {
            Object imported = event.remove("summary_import_id");
            if (imported == null) imported = event.get("import_id");
            event.put("execution", Map.of());
            if (imported == null && event.get("task_id") instanceof String id && !id.isBlank()) {
                ids.add(id);
                eligible.add(event);
            }
        }
        if (ids.isEmpty()) return;
        var args = new ArrayList<Object>();
        args.add(configuration.get("client_id"));
        args.add(configuration.get("business_tenant"));
        args.add(configuration.get("business_subject"));
        args.addAll(ids);
        var summaries =
                store.rows(
                        "SELECT t.task_id,t.created_at AS"
                            + " task_created_at,t.capability_id,t.capability_version,t.definition_json,s.agent_id,r.run_id,r.status"
                            + " AS run_status,r.started_at,r.finished_at FROM agent_api_task t JOIN"
                            + " agent_api_session_scope b ON b.session_id=t.session_id AND"
                            + " b.client_id=t.client_id JOIN agent_session s ON"
                            + " s.session_id=t.session_id LEFT JOIN agent_run r ON"
                            + " r.run_id=t.run_id AND r.session_id=t.session_id WHERE t.client_id=?"
                            + " AND b.business_tenant=? AND b.business_subject=? AND t.task_id IN ("
                                + String.join(",", Collections.nCopies(ids.size(), "?"))
                                + ")",
                        args.toArray());
        var byId = new HashMap<String, Map<String, Object>>();
        for (var row : summaries) {
            Object frozen = row.remove("definition_json");
            row.put("agent_name", null);
            row.put("agent_revision", null);
            if (frozen instanceof String definition)
                try {
                    var agent = store.json.readTree(definition).path("agent");
                    var name = agent.path("name");
                    if (name.isTextual() && agent.path("id").asText().equals(row.get("agent_id")))
                        row.put("agent_name", name.asText());
                    var revision = agent.path("revision");
                    if (revision.isIntegralNumber()) row.put("agent_revision", revision.asLong());
                } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                    // Broken historical snapshots cannot fabricate a role or hide the rest of the
                    // page.
                }
            byId.put((String) row.get("task_id"), row);
        }
        for (var event : events)
            if (byId.containsKey(event.get("task_id")) && eligible.contains(event))
                event.put("execution", byId.get(event.get("task_id")));
    }

    private Map<String, Object> event(String scope, String id) {
        var r =
                store.rows(
                        "SELECT * FROM agent_review_event WHERE scope_key=? AND event_id=?",
                        scope,
                        id);
        if (r.isEmpty()) throw new ApiProblem(404, "REVIEW_EVENT_NOT_FOUND");
        if (r.getFirst().get("import_id") != null
                && !store.rows(
                                "SELECT import_id FROM agent_review_import WHERE import_id=? AND"
                                        + " status='PURGED'",
                                r.getFirst().get("import_id"))
                        .isEmpty()) throw new ApiProblem(410, "REVIEW_HISTORY_PURGED");
        repository(scope, (String) r.getFirst().get("repository"));
        return r.getFirst();
    }

    public Map<String, Object> view(String scope, String id) {
        var e = new LinkedHashMap<>(event(scope, id));
        e.remove("lease_hash");
        e.put("implementation", "java-platform");
        executionSummaries(List.of(e), repository(scope, (String) e.get("repository")));
        e.put(
                "deliveries",
                store.rows(
                        "SELECT d.delivery_id,d.action,d.state,d.review_id,d.url,d.head_sha,"
                                + ReviewQuarantine.HELD
                                + " AS quarantined FROM agent_review_delivery d WHERE d.event_id=?"
                                + " AND d.scope_key=?",
                        id,
                        scope));
        e.put(
                "runtime_policy",
                store.rows(
                        "SELECT revision,paused,note,actor,updated_at FROM"
                                + " agent_review_runtime_policy WHERE event_id=? AND scope_key=?",
                        id,
                        scope));
        e.put(
                "audit",
                store.rows(
                        "SELECT action,detail_json,actor,created_at FROM agent_review_audit WHERE"
                                + " scope_key=? AND entity_id=? ORDER BY created_at DESC LIMIT 100",
                        scope,
                        id));
        // Original IDs link into existing shared platform resources. No reconstructed runs/usage.
        e.put(
                "work",
                store.rows(
                        "SELECT"
                            + " work_id,client_id,business_tenant,business_subject,status,revision,goal"
                            + " FROM agent_work_item WHERE work_id=? AND client_id=? AND"
                            + " business_tenant=? AND business_subject=?",
                        e.get("work_id"),
                        repository(scope, (String) e.get("repository")).get("client_id"),
                        repository(scope, (String) e.get("repository")).get("business_tenant"),
                        repository(scope, (String) e.get("repository")).get("business_subject")));
        e.put(
                "historical_rows",
                store.rows(
                        "SELECT table_name,`row_number`,row_hash,row_json FROM agent_review_archive"
                                + " WHERE import_id=? AND (table_name='events' AND"
                                + " JSON_EXTRACT(row_json,'$.id')=? OR table_name='task_usage' AND"
                                + " JSON_UNQUOTE(JSON_EXTRACT(row_json,'$.task_id'))=? OR"
                                + " table_name='github_review_deliveries' AND"
                                + " JSON_EXTRACT(row_json,'$.event_id')=?) ORDER BY"
                                + " table_name,`row_number`",
                        e.get("import_id"),
                        e.get("legacy_id"),
                        e.get("task_id"),
                        e.get("legacy_id")));
        ReviewReadOnlyStatus.enrich(store, List.of(e), scope, (String) e.get("repository"));
        return e;
    }

    public Map<String, Object> policy(
            String scope, String id, long revision, boolean paused, String note, String actor) {
        if (note == null || note.isBlank() || note.length() > 2000 || revision < 0)
            throw new ApiProblem(400, "REVIEW_REASON_REQUIRED");
        var original = event(scope, id);
        var configuration = repository(scope, (String) original.get("repository"));
        return governance.tenant(
                org.streamagent.domain.access.ApiAccess.tenant(
                        (String) configuration.get("client_id")),
                () ->
                        store.tx.execute(
                                status -> {
                                    var enabled =
                                            store.access.lockedClient(
                                                    (String) configuration.get("client_id"));
                                    if (!enabled.enabled())
                                        throw new ApiProblem(403, "CLIENT_DISABLED");
                                    var e = event(scope, id);
                                    var consumer = store.lockConsumer((String) e.get("repository"));
                                    if (!"JAVA".equals(consumer.get("owner"))
                                            || !scope.equals(consumer.get("scope_key")))
                                        throw new ApiProblem(409, "REVIEW_CONSUMER_FENCED");
                                    if (!store.rows(
                                                    "SELECT delivery_id FROM agent_review_delivery"
                                                        + " WHERE repository=? AND item_number=?"
                                                        + " AND (state IN ('SUBMITTING','UNKNOWN')"
                                                        + " OR delivery_id IN (SELECT delivery_id"
                                                        + " FROM agent_review_delivery_hold))",
                                                    e.get("repository"),
                                                    e.get("item_number"))
                                            .isEmpty())
                                        throw new ApiProblem(409, "REVIEW_INTENT_QUARANTINED");
                                    if (((Number) e.get("lease_until")).longValue() > store.now())
                                        throw new ApiProblem(409, "REVIEW_ACTIVE_LEASE");
                                    var old =
                                            store.rows(
                                                    "SELECT revision FROM"
                                                        + " agent_review_runtime_policy WHERE"
                                                        + " event_id=? AND scope_key=? FOR UPDATE",
                                                    id,
                                                    scope);
                                    long current =
                                            old.isEmpty()
                                                    ? 0
                                                    : ((Number) old.getFirst().get("revision"))
                                                            .longValue();
                                    if (current != revision)
                                        throw new ApiProblem(409, "REVIEW_REVISION_CONFLICT");
                                    if (old.isEmpty())
                                        store.db.update(
                                                "INSERT INTO agent_review_runtime_policy"
                                                        + " VALUES(?,?,1,?,?,?,?)",
                                                id,
                                                scope,
                                                paused,
                                                note,
                                                actor,
                                                store.now());
                                    else
                                        store.db.update(
                                                "UPDATE agent_review_runtime_policy SET"
                                                    + " revision=revision+1,paused=?,note=?,actor=?,updated_at=?"
                                                    + " WHERE event_id=? AND scope_key=?",
                                                paused,
                                                note,
                                                actor,
                                                store.now(),
                                                id,
                                                scope);
                                    store.db.update(
                                            "INSERT INTO agent_review_audit VALUES(?,?,?,?,?,?,?)",
                                            UUID.randomUUID().toString(),
                                            scope,
                                            actor,
                                            "CONSOLE_RUNTIME_POLICY",
                                            id,
                                            store.encode(
                                                    Map.of(
                                                            "expected_revision",
                                                            revision,
                                                            "paused",
                                                            paused,
                                                            "note",
                                                            note)),
                                            store.now());
                                    return Map.of(
                                            "revision",
                                            revision + 1,
                                            "paused",
                                            paused,
                                            "outbound_triggered",
                                            false);
                                }));
    }
}
