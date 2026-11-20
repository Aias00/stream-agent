package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/**
 * Explicit offline import, never called during startup or schedule ticks. Source is never opened.
 */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewMigration {
    private final ReviewStore store;

    public ReviewMigration(ReviewStore store) {
        this.store = store;
    }

    public Map<String, Object> importSnapshot(
            ApiAccess.Principal p, JsonNode envelope, String expectedHash, String expectedOrigin) {
        String text = envelope.path("payload").asText(),
                hash = ApiAccess.hash(text),
                source = envelope.path("source_id").asText();
        if (!"stream-agent-review-export-v1".equals(envelope.path("format").asText())
                || text.length() > 32 * 1024 * 1024
                || !hash.equals(expectedHash)
                || !hash.equals(envelope.path("payload_sha256").asText())
                || source.isBlank()
                || source.length() > 128)
            throw new ApiProblem(400, "REVIEW_IMPORT_CHECKSUM_MISMATCH");
        if (!p.clientId().equals(envelope.path("client_id").asText())
                || !p.businessTenant().equals(envelope.path("business_tenant").asText())
                || !p.businessSubject().equals(envelope.path("business_subject").asText()))
            throw new ApiProblem(403, "REVIEW_IMPORT_SCOPE_MISMATCH");
        JsonNode payload = store.parse(text),
                binding = payload.path("binding"),
                tables = payload.path("tables");
        if (!binding.path("origin").asText().equals(expectedOrigin)
                || expectedOrigin == null
                || expectedOrigin.isBlank()
                || !binding.path("tenant").asText("").equals(p.businessTenant())
                || !binding.path("subject").asText("").equals(p.businessSubject())
                || !tables.isObject()
                || !tables.has("events")
                || !tables.has("items"))
            throw new ApiProblem(400, "REVIEW_IMPORT_BINDING_MISMATCH");
        String batch = ApiAccess.hash(ReviewStore.scope(p) + "\n" + source);
        return store.authorized(
                p,
                "reviews:migrate",
                () -> {
                    store.access.lockedClient(p.clientId());
                    var prior =
                            store.rows(
                                    "SELECT * FROM agent_review_import WHERE import_id=?", batch);
                    if (!prior.isEmpty()) {
                        if (!hash.equals(prior.getFirst().get("source_hash")))
                            throw new ApiProblem(409, "REVIEW_IMPORT_SOURCE_CHANGED");
                        if ("PURGED".equals(prior.getFirst().get("status"))) throw new ApiProblem(409,"REVIEW_IMPORT_HISTORY_PURGED");
                        if (!"IMPORTED".equals(prior.getFirst().get("status")))
                            throw new ApiProblem(409, "REVIEW_IMPORT_ROLLED_BACK");
                        return reconcile(p, batch);
                    }
                    // Preserve all tables/columns, including operations, usage, recovery, plans and
                    // policies.
                    int rowCount = 0;
                    var names = new TreeSet<String>();
                    tables.fieldNames().forEachRemaining(names::add);
                    for (String name : names) {
                        if (Set.of("sessions", "auth_binding")
                                .contains(name.toLowerCase(Locale.ROOT)))
                            throw new ApiProblem(400, "REVIEW_LEGACY_AUTH_NOT_MIGRATED");
                        if (!name.matches("[A-Za-z0-9_]{1,128}")
                                || !tables.path(name).path("rows").isArray())
                            throw new ApiProblem(400, "INVALID_REVIEW_IMPORT_TABLE");
                        JsonNode rows = tables.path(name).path("rows");
                        if (rows.size() != tables.path(name).path("count").asInt(-1))
                            throw new ApiProblem(400, "REVIEW_IMPORT_COUNT_MISMATCH");
                        int index = 0;
                        for (JsonNode row : rows) {
                            String raw = row.path("json").asText();
                            if (++rowCount > 100000
                                    || !ApiAccess.hash(raw).equals(row.path("sha256").asText())
                                    || !store.parse(raw).isObject())
                                throw new ApiProblem(400, "REVIEW_IMPORT_ROW_MISMATCH");
                            store.db.update(
                                    "INSERT INTO agent_review_archive VALUES(?,?,?,?,?)",
                                    batch,
                                    name,
                                    index++,
                                    ApiAccess.hash(raw),
                                    raw);
                        }
                    }
                    Map<String, JsonNode> items = new HashMap<>();
                    for (JsonNode item : decoded(tables, "items")) {
                        String repo = ReviewStore.repository(item.path("repo").asText());
                        var c = store.config(p, repo);
                        if ("JAVA".equals(store.lockConsumer(repo).get("owner")))
                            throw new ApiProblem(409, "REVIEW_IMPORT_REQUIRES_QUIESCENCE");
                        if (!binding.path("capability").asText().equals(c.get("capability_id")))
                            throw new ApiProblem(400, "REVIEW_IMPORT_CAPABILITY_MISMATCH");
                        items.put(repo + "#" + item.path("number").asLong(), item);
                    }
                    Map<Long, String> eventIds = new HashMap<>();
                    Map<Long, String> frozenPolicies = new HashMap<>();
                    for (JsonNode policy : decoded(tables, "review_integration_policy"))
                        frozenPolicies.put(
                                policy.path("event_id").asLong(), policy.path("document").asText());
                    Map<String, Integer> protocols = new HashMap<>();
                    for (JsonNode protocol : decoded(tables, "review_task_protocol"))
                        protocols.put(
                                protocol.path("task_id").asText(),
                                protocol.path("protocol").asInt(1));
                    int uncertain = 0;
                    for (JsonNode event : decoded(tables, "events")) {
                        String repo = ReviewStore.repository(event.path("repo").asText());
                        long number = event.path("number").asLong(),
                                legacy = event.path("id").asLong();
                        var item = items.get(repo + "#" + number);
                        if (item == null || legacy < 1 || eventIds.containsKey(legacy))
                            throw new ApiProblem(400, "REVIEW_IMPORT_EVENT_IDENTITY_INVALID");
                        JsonNode snapshot = store.parse(event.path("payload").asText());
                        if (!repo.equals(
                                        ReviewStore.repository(
                                                snapshot.path("repository").asText()))
                                || number != snapshot.path("number").asLong()
                                || !item.path("kind")
                                        .asText()
                                        .equals(snapshot.path("kind").asText()))
                            throw new ApiProblem(400, "REVIEW_IMPORT_EVENT_IDENTITY_INVALID");
                        String id =
                                UUID.nameUUIDFromBytes(
                                                (batch + ":event:" + legacy)
                                                        .getBytes(
                                                                java.nio.charset.StandardCharsets
                                                                        .UTF_8))
                                        .toString();
                        eventIds.put(legacy, id);
                        String eventKey = event.path("event_key").asText();
                        if (eventKey.isBlank() || eventKey.length() > 128)
                            throw new ApiProblem(400, "REVIEW_IMPORT_EVENT_KEY_INVALID");
                        String sourceEventIdentity =
                                ApiAccess.hash("legacy-event-key\n" + eventKey);
                        if (!store.rows(
                                        "SELECT event_id FROM agent_review_event WHERE scope_key=?"
                                                + " AND dedup_hash=?",
                                        ReviewStore.scope(p),
                                        sourceEventIdentity)
                                .isEmpty())
                            throw new ApiProblem(409, "REVIEW_IMPORT_EVENT_ALREADY_PRESENT");
                        String state = event.path("state").asText();
                        if (!state.matches("[A-Z_]{1,32}"))
                            throw new ApiProblem(400, "REVIEW_IMPORT_STATE_INVALID");
                        String baseline = baseline(event, item);
                        store.db.update(
                                "INSERT INTO"
                                    + " agent_review_event(event_id,scope_key,repository,item_number,kind,head_sha,base_sha,policy_hash,dedup_hash,event_key,source,snapshot_json,state,work_id,input_id,attempt_id,task_id,result_json,diagnostic,lease_until,lease_epoch,created_at,updated_at,legacy_id,import_id,baseline_hash,protocol_version)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,?,?,?,?,?,?)",
                                id,
                                ReviewStore.scope(p),
                                repo,
                                number,
                                item.path("kind").asText(),
                                snapshot.path("head_sha").asText(""),
                                snapshot.path("base_sha").asText(""),
                                ApiAccess.hash(
                                        store.encode(
                                                List.of(
                                                        binding,
                                                        frozenPolicies.getOrDefault(
                                                                legacy, "NO_FROZEN_POLICY")))),
                                sourceEventIdentity,
                                eventKey,
                                event.path("source").asText("GITHUB"),
                                event.path("payload").asText(),
                                state,
                                nullable(item, "work_id"),
                                nullable(event, "input_id"),
                                nullable(event, "attempt_id"),
                                nullable(event, "task_id"),
                                nullable(event, "result"),
                                "IMPORTED_READ_ONLY",
                                store.now(),
                                store.now(),
                                legacy,
                                batch,
                                baseline,
                                protocols.getOrDefault(event.path("task_id").asText(), 1));
                        store.db.update(
                                "UPDATE agent_review_event SET attention_id=? WHERE event_id=?",
                                nullable(event, "attention_id"),
                                id);
                    }
                    var deliveries =
                            decoded(
                                    tables,
                                    tables.has("github_review_deliveries")
                                            ? "github_review_deliveries"
                                            : "github_reviews");
                    for (JsonNode d : deliveries) {
                        String eventId = eventIds.get(d.path("event_id").asLong());
                        if (eventId == null)
                            throw new ApiProblem(400, "REVIEW_IMPORT_ORPHAN_DELIVERY");
                        var e = store.owned(p, eventId);
                        String state = d.path("state").asText(),
                                action = d.path("action").asText("COMMENT");
                        if (!Set.of("SUBMITTING", "UNKNOWN", "PUBLISHED").contains(state)
                                || !Set.of("COMMENT", "APPROVE", "REQUEST_CHANGES").contains(action)
                                || !Objects.equals(e.get("head_sha"), d.path("commit_sha").asText())
                                || d.path("author_id").asLong() < 1)
                            throw new ApiProblem(400, "REVIEW_IMPORT_DELIVERY_INVALID");
                        if (!"PUBLISHED".equals(state)) uncertain++;
                        if ("PUBLISHED".equals(state)
                                && (d.path("review_id").asLong() < 1
                                        || d.path("url").asText().isBlank()))
                            throw new ApiProblem(400, "REVIEW_IMPORT_RECEIPT_INCOMPLETE");
                        store.db.update(
                                "INSERT INTO"
                                    + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,review_id,url,import_id,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                UUID.randomUUID().toString(),
                                ReviewStore.scope(p),
                                e.get("repository"),
                                e.get("item_number"),
                                eventId,
                                d.path("commit_sha").asText(),
                                action,
                                d.path("body").asText(),
                                d.path("author_id").asLong(),
                                state,
                                d.path("review_id").isNull() || !d.has("review_id")
                                        ? null
                                        : d.path("review_id").asLong(),
                                nullable(d, "url"),
                                batch,
                                store.now());
                    }
                    Map<String, Object> manifest = new LinkedHashMap<>();
                    manifest.put("tables", tables);
                    manifest.put("events", eventIds.size());
                    manifest.put("deliveries", deliveries.size());
                    manifest.put("uncertain", uncertain);
                    manifest.put("target_hash", targetHash(batch));
                    manifest.put("source_files_sha256", envelope.path("source_files_sha256"));
                    manifest.put("excluded_tables", payload.path("excluded_tables"));
                    store.db.update(
                            "INSERT INTO agent_review_import VALUES(?,?,?,?,'IMPORTED',?,?,?)",
                            batch,
                            ReviewStore.scope(p),
                            source,
                            hash,
                            store.encode(manifest),
                            store.now(),
                            store.now());
                    store.audit(
                            p,
                            "IMPORT",
                            batch,
                            Map.of("source_hash", hash, "rows", rowCount, "uncertain", uncertain));
                    return reconcile(p, batch);
                });
    }

    private String nullable(JsonNode node, String field) {
        return node.path(field).isMissingNode() || node.path(field).isNull()
                ? null
                : node.path(field).asText();
    }

    private List<JsonNode> decoded(JsonNode tables, String name) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode row : tables.path(name).path("rows"))
            result.add(store.parse(row.path("json").asText()));
        return result;
    }

    private String baseline(JsonNode event, JsonNode item) {
        return ApiAccess.hash(store.encode(List.of(event, item)));
    }

    private Map<String, Object> owned(ApiAccess.Principal p, String batch) {
        var rows =
                store.rows(
                        "SELECT * FROM agent_review_import WHERE import_id=? AND scope_key=? FOR"
                                + " UPDATE",
                        batch,
                        ReviewStore.scope(p));
        if (rows.isEmpty()) throw new ApiProblem(404, "REVIEW_IMPORT_NOT_FOUND");
        return rows.getFirst();
    }

    private String targetHash(String batch) {
        var events =
                store.rows(
                        "SELECT * FROM agent_review_event WHERE import_id=? ORDER BY event_id",
                        batch);
        var deliveries =
                store.rows(
                        "SELECT * FROM agent_review_delivery WHERE import_id=? ORDER BY"
                                + " delivery_id",
                        batch);
        return ApiAccess.hash(store.encode(List.of(events, deliveries)));
    }

    public Map<String, Object> reconcile(ApiAccess.Principal p, String batch) {
        return store.authorized(
                p,
                "reviews:migrate",
                () -> {
                    var imported = owned(p, batch);
                    if("PURGED".equals(imported.get("status"))) return Map.of("import_id",batch,"status","PURGED","source_hash",imported.get("source_hash"),"history_available",false,"dedup_and_delivery_identity_retained",true);
                    JsonNode manifest = store.parse((String) imported.get("manifest_json"));
                    List<Map<String, Object>> mismatches = new ArrayList<>();
                    int rows = 0;
                    var names = manifest.path("tables").fieldNames();
                    while (names.hasNext()) {
                        String name = names.next();
                        var archived =
                                store.rows(
                                        "SELECT row_hash,row_json FROM agent_review_archive WHERE"
                                            + " import_id=? AND table_name=? ORDER BY `row_number`",
                                        batch,
                                        name);
                        if (archived.size()
                                != manifest.path("tables").path(name).path("count").asInt())
                            mismatches.add(Map.of("table", name, "reason", "COUNT_MISMATCH"));
                        for (var row : archived) {
                            rows++;
                            if (!ApiAccess.hash((String) row.get("row_json"))
                                    .equals(row.get("row_hash")))
                                mismatches.add(
                                        Map.of("table", name, "reason", "ROW_HASH_MISMATCH"));
                        }
                        for (int i = 0;
                                i < archived.size()
                                        && i
                                                < manifest.path("tables")
                                                        .path(name)
                                                        .path("rows")
                                                        .size();
                                i++) {
                            if (!manifest.path("tables")
                                    .path(name)
                                    .path("rows")
                                    .get(i)
                                    .path("sha256")
                                    .asText()
                                    .equals(archived.get(i).get("row_hash")))
                                mismatches.add(
                                        Map.of(
                                                "table",
                                                name,
                                                "reason",
                                                "SOURCE_ROW_HASH_MISMATCH"));
                        }
                    }
                    if (!manifest.path("target_hash").asText().equals(targetHash(batch)))
                        mismatches.add(Map.of("reason", "TARGET_CHANGED"));
                    return Map.of(
                            "import_id",
                            batch,
                            "status",
                            imported.get("status"),
                            "source_hash",
                            imported.get("source_hash"),
                            "rows",
                            rows,
                            "events",
                            manifest.path("events").asInt(),
                            "deliveries",
                            manifest.path("deliveries").asInt(),
                            "uncertain",
                            manifest.path("uncertain").asInt(),
                            "matched",
                            mismatches.isEmpty(),
                            "mismatches",
                            mismatches);
                });
    }

    public Map<String, Object> rollback(ApiAccess.Principal p, String batch) {
        return store.authorized(
                p,
                "reviews:migrate",
                () -> {
                    var row = owned(p, batch);
                    if ("PURGED".equals(row.get("status"))) throw new ApiProblem(409,"REVIEW_PURGED_HISTORY_NOT_ROLLBACKABLE");
                    if ("ROLLED_BACK".equals(row.get("status")))
                        return Map.of(
                                "import_id", batch, "status", "ROLLED_BACK", "replayed", true);
                    for (var e :
                            store.rows(
                                    "SELECT DISTINCT repository FROM agent_review_event WHERE"
                                            + " import_id=? ORDER BY repository",
                                    batch)) {
                        var fence = store.lockConsumer((String) e.get("repository"));
                        if ("JAVA".equals(fence.get("owner")))
                            throw new ApiProblem(409, "REVIEW_ROLLBACK_REQUIRES_INACTIVE_CONSUMER");
                    }
                    if (!Boolean.TRUE.equals(reconcile(p, batch).get("matched")))
                        throw new ApiProblem(409, "REVIEW_ROLLBACK_TARGET_CHANGED");
                    if (!store.rows(
                                    "SELECT h.event_id FROM agent_review_history_settlement h JOIN"
                                            + " agent_review_event e ON e.event_id=h.event_id WHERE"
                                            + " e.import_id=?",
                                    batch)
                            .isEmpty())
                        throw new ApiProblem(409, "REVIEW_ROLLBACK_HAS_SETTLED_HISTORY");
                    // Removing an unchanged imported uncertain intent is safe only while Java is
                    // fenced.
                    // The source copy and original receipts remain intact; audit/manifest are
                    // retained.
                    store.db.update(
                            "DELETE FROM agent_review_history_node WHERE event_id IN (SELECT"
                                    + " event_id FROM agent_review_event WHERE import_id=?)",
                            batch);
                    store.db.update(
                            "DELETE FROM agent_review_history_workflow WHERE event_id IN (SELECT"
                                    + " event_id FROM agent_review_event WHERE import_id=?)",
                            batch);
                    store.db.update("DELETE FROM agent_review_delivery WHERE import_id=?", batch);
                    store.db.update("DELETE FROM agent_review_event WHERE import_id=?", batch);
                    store.db.update("DELETE FROM agent_review_archive WHERE import_id=?", batch);
                    store.db.update(
                            "UPDATE agent_review_import SET status='ROLLED_BACK',updated_at=? WHERE"
                                    + " import_id=?",
                            store.now(),
                            batch);
                    store.audit(
                            p,
                            "IMPORT_ROLLBACK",
                            batch,
                            Map.of("source_modified", false, "external_effects_reverted", false));
                    return Map.of("import_id", batch, "status", "ROLLED_BACK", "replayed", false);
                });
    }
}
