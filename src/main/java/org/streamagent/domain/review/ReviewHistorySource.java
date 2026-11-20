package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.access.*;

import java.util.*;

/** Immutable source evidence. Canonical JSON matches Python triage.encoded for these documents. */
final class ReviewHistorySource {
    private ReviewHistorySource() {}

    static List<JsonNode> rows(ReviewStore store, Map<String, Object> event, String table) {
        var batches =
                store.rows(
                        "SELECT manifest_json FROM agent_review_import WHERE import_id=? AND"
                                + " status='IMPORTED'",
                        event.get("import_id"));
        if (batches.size() != 1) throw new ApiProblem(409, "REVIEW_HISTORY_ARCHIVE_CHANGED");
        var expected =
                store.parse((String) batches.getFirst().get("manifest_json"))
                        .path("tables")
                        .path(table);
        var archived =
                store
                        .rows(
                                "SELECT `row_number`,row_json,row_hash FROM agent_review_archive"
                                        + " WHERE import_id=? AND table_name=? ORDER BY `row_number`",
                                event.get("import_id"),
                                table)
                        .stream()
                        .map(
                                row -> {
                                    String text = (String) row.get("row_json");
                                    int index = ((Number) row.get("row_number")).intValue();
                                    if (!ApiAccess.hash(text).equals(row.get("row_hash"))
                                            || index < 0
                                            || index >= expected.path("rows").size()
                                            || !row.get("row_hash")
                                                    .equals(
                                                            expected.path("rows")
                                                                    .get(index)
                                                                    .path("sha256")
                                                                    .asText()))
                                        throw new ApiProblem(409, "REVIEW_HISTORY_ARCHIVE_CHANGED");
                                    return store.parse(text);
                                })
                        .toList();
        if (archived.size() != expected.path("count").asInt(0))
            throw new ApiProblem(409, "REVIEW_HISTORY_ARCHIVE_CHANGED");
        return archived;
    }

    static List<JsonNode> eventRows(ReviewStore store, Map<String, Object> event, String table) {
        return rows(store, event, table).stream()
                .filter(
                        r ->
                                r.path("event_id").asLong(-1)
                                        == ((Number) event.get("legacy_id")).longValue())
                .toList();
    }

    static JsonNode one(List<JsonNode> rows, String code) {
        if (rows.size() != 1) throw new ApiProblem(409, code);
        return rows.getFirst();
    }

    static JsonNode plan(ReviewStore store, Map<String, Object> event) {
        var row = one(eventRows(store, event, "review_plans"), "REVIEW_HISTORY_PLAN_MISSING");
        if (!ApiAccess.hash(row.path("document").asText()).equals(row.path("digest").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_PLAN_HASH_MISMATCH");
        var plan = store.parse(row.path("document").asText());
        identity(event, plan);
        return plan;
    }

    static void identity(Map<String, Object> event, JsonNode document) {
        if (!event.get("repository").equals(document.path("repository").asText())
                || ((Number) event.get("item_number")).longValue()
                        != document.path("number").asLong()
                || !event.get("head_sha").equals(document.path("head_sha").asText())
                || !event.get("base_sha").equals(document.path("base_sha").asText()))
            throw new ApiProblem(409, "REVIEW_HISTORY_PLAN_IDENTITY_MISMATCH");
    }

    static String canonical(ReviewStore store, JsonNode value) {
        return store.encode(sorted(store, value));
    }

    private static JsonNode sorted(ReviewStore store, JsonNode value) {
        if (value.isObject()) {
            var result = store.json.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            names.forEach(key -> result.set(key, sorted(store, value.get(key))));
            return result;
        }
        if (value.isArray()) {
            var result = store.json.createArrayNode();
            value.forEach(item -> result.add(sorted(store, item)));
            return result;
        }
        return value;
    }
}
