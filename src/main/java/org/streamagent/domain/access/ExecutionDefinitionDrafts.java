package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.DecimalNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Editable administrator drafts; only checked immutable publications can become executable
 * versions.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ExecutionDefinitionDrafts {
    private static final String GATE = "api-control:executions",
            SCOPE = "execution-definition-drafts";
    private static final long MAX_REVISION = 9007199254740991L;
    private static final int MAX_BYTES = 131072,
            MAX_DEPTH = 24,
            MAX_DRAFTS = 256,
            MAX_CHANGES = 128,
            MAX_DIFF_PATH_BYTES = 4096;
    private static final String COLUMNS =
            "draft_id,revision,status,publication_json,published_definition_hash,created_at,updated_at";

    public record Draft(
            String id,
            long revision,
            String status,
            JsonNode publication,
            String publishedDefinitionHash,
            long createdAt,
            long updatedAt) {
        public Draft {
            publication = Objects.requireNonNull(publication).deepCopy();
        }

        @Override
        public JsonNode publication() {
            return publication.deepCopy();
        }
    }

    public record Preflight(
            String draftId,
            long revision,
            String definitionHash,
            String capabilityId,
            String version,
            ExecutionDefinitions.Mode mode) {}

    private final JdbcTemplate db;
    private final ExecutionDefinitions definitions;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final AdminAudit audit;

    public ExecutionDefinitionDrafts(
            JdbcTemplate db,
            ExecutionDefinitions definitions,
            TenantGovernance governance,
            ObjectMapper json,
            AdminAudit audit) {
        this.db = db;
        this.definitions = definitions;
        this.governance = governance;
        this.json =
                json.copy()
                        .enable(
                                com.fasterxml.jackson.databind.DeserializationFeature
                                        .USE_BIG_DECIMAL_FOR_FLOATS)
                        .configure(
                                com.fasterxml.jackson.databind.cfg.JsonNodeFeature
                                        .STRIP_TRAILING_BIGDECIMAL_ZEROES,
                                false);
        this.audit = audit;
    }

    public Draft save(String id, long expectedRevision, JsonNode publication, String actor) {
        identity(id);
        revision(expectedRevision);
        JsonNode frozen = publication(publication);
        String encoded = encode(frozen);
        return governance.tenant(
                GATE,
                () -> {
                    requireTransaction();
                    Draft current = find(id, true);
                    long now = DatabaseClock.now(db);
                    if (current == null) {
                        if (expectedRevision != 0) throw new ApiProblem(409, "REVISION_CONFLICT");
                        // A locking read avoids a stale outer MySQL snapshot after waiting for the
                        // governance gate.
                        if (db.queryForList(
                                                "SELECT draft_id FROM"
                                                        + " agent_execution_definition_draft WHERE"
                                                        + " status='DRAFT' FOR UPDATE",
                                                String.class)
                                        .size()
                                >= MAX_DRAFTS) throw new ApiProblem(429, "EXECUTION_DRAFT_LIMITED");
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_definition_draft(draft_id,revision,status,publication_json,created_at,updated_at)"
                                    + " VALUES(?,1,'DRAFT',?,?,?)",
                                id,
                                encoded,
                                now,
                                now);
                    } else {
                        editable(current, expectedRevision);
                        db.update(
                                "UPDATE agent_execution_definition_draft SET"
                                    + " revision=revision+1,publication_json=?,updated_at=? WHERE"
                                    + " draft_id=?",
                                encoded,
                                now,
                                id);
                    }
                    var result = find(id, true);
                    record(
                            actor,
                            "execution_draft_saved",
                            result,
                            Map.of("publication_hash", digest(frozen)));
                    return result;
                });
    }

    public Draft view(String id) {
        identity(id);
        return required(id, false);
    }

    public CatalogPage<Map<String, Object>> page(int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        var position = CatalogPage.position(cursor, SCOPE, 1);
        var parameters = new ArrayList<Object>();
        if (position != null) {
            if (!isId(position[0])) throw new ApiProblem(400, "INVALID_PAGE_CURSOR");
            parameters.add(position[0]);
        }
        parameters.add(limit + 1);
        // Summaries deliberately do not fetch publication_json, which can contain
        // incomplete/private draft text.
        var rows =
                db.query(
                        "SELECT"
                            + " draft_id,revision,status,published_definition_hash,created_at,updated_at"
                            + " FROM agent_execution_definition_draft"
                                + (position == null ? "" : " WHERE draft_id>?")
                                + " ORDER BY draft_id LIMIT ?",
                        (row, n) -> {
                            var value = new LinkedHashMap<String, Object>();
                            value.put("id", row.getString("draft_id"));
                            value.put("revision", row.getLong("revision"));
                            value.put("status", row.getString("status"));
                            value.put(
                                    "publishedDefinitionHash",
                                    row.getString("published_definition_hash"));
                            value.put("createdAt", row.getLong("created_at"));
                            value.put("updatedAt", row.getLong("updated_at"));
                            return (Map<String, Object>) value;
                        },
                        parameters.toArray());
        return CatalogPage.of(
                rows, limit, row -> CatalogPage.cursor(SCOPE, (String) row.get("id")));
    }

    /**
     * Advisory and strictly read-only. Publication repeats every check under the governance gate.
     */
    public Preflight preflight(String id, long expectedRevision) {
        identity(id);
        revision(expectedRevision);
        var draft = required(id, false);
        editable(draft, expectedRevision);
        var prepared = definitions.prepare(definitions.request(draft.publication()));
        absentVersion(prepared.publication(), false);
        return preflight(draft, prepared);
    }

    public Draft publish(String id, long expectedRevision, String definitionHash, String actor) {
        identity(id);
        revision(expectedRevision);
        hash(definitionHash);
        return governance.tenant(
                GATE,
                () -> {
                    requireTransaction();
                    var draft = required(id, true);
                    if (draft.status().equals("PUBLISHED")) {
                        if (draft.revision() != expectedRevision + 1)
                            throw new ApiProblem(409, "REVISION_CONFLICT");
                        if (!definitionHash.equals(draft.publishedDefinitionHash()))
                            throw new ApiProblem(409, "EXECUTION_PREFLIGHT_MISMATCH");
                        return draft;
                    }
                    editable(draft, expectedRevision);
                    var prepared = definitions.prepare(definitions.request(draft.publication()));
                    if (!definitionHash.equals(prepared.definitionHash()))
                        throw new ApiProblem(409, "EXECUTION_PREFLIGHT_MISMATCH");
                    absentVersion(prepared.publication(), true);
                    definitions.registerPrepared(prepared, actor);
                    db.update(
                            "UPDATE agent_execution_definition_draft SET"
                                + " revision=revision+1,status='PUBLISHED',published_definition_hash=?,updated_at=?"
                                + " WHERE draft_id=?",
                            definitionHash,
                            DatabaseClock.now(db),
                            id);
                    var result = required(id, true);
                    var p = prepared.publication();
                    record(
                            actor,
                            "execution_draft_published",
                            result,
                            Map.of(
                                    "definition_id",
                                    p.id(),
                                    "version",
                                    p.version(),
                                    "definition_hash",
                                    definitionHash));
                    return result;
                });
    }

    public Draft archive(String id, long expectedRevision, String actor) {
        identity(id);
        revision(expectedRevision);
        return governance.tenant(
                GATE,
                () -> {
                    requireTransaction();
                    var current = required(id, true);
                    editable(current, expectedRevision);
                    db.update(
                            "UPDATE agent_execution_definition_draft SET"
                                    + " revision=revision+1,status='ARCHIVED',updated_at=? WHERE"
                                    + " draft_id=?",
                            DatabaseClock.now(db),
                            id);
                    var result = required(id, true);
                    record(actor, "execution_draft_archived", result, Map.of());
                    return result;
                });
    }

    public Map<String, Object> diff(String id, String baseVersion) {
        var draft = view(id);
        var publication = draft.publication();
        JsonNode name = publication.get("id");
        if (name == null
                || !name.isTextual()
                || !name.asText().matches("[A-Za-z0-9_.-]{1,100}")
                || baseVersion == null
                || !baseVersion.matches("[A-Za-z0-9_.-]{1,32}")) throw invalid();
        var base = definitions.definition(name.asText(), baseVersion, false).publication();
        // Complete drafts use record defaults, so omitted null mode fields are not spurious
        // removals.
        // Incomplete/invalid drafts still expose their raw field edits without pretending to pass
        // preflight.
        JsonNode comparable = publication;
        try {
            comparable = json.valueToTree(definitions.request(publication));
        } catch (ApiProblem invalidDraft) {
            /* Keep the editable raw JSON. */
        }
        JsonNode before = canonical(json.valueToTree(base)), after = canonical(comparable);
        var changes = new ArrayList<Map<String, Object>>();
        var truncated = new boolean[1];
        var value = new LinkedHashMap<String, Object>();
        value.put("draftId", id);
        value.put("revision", draft.revision());
        value.put("baseVersion", baseVersion);
        value.put("changes", changes);
        value.put("truncated", false);
        // Reserve the exact envelope and count each encoded change, including JSON escaping/commas.
        var encodedBytes = new int[] {encode(value).getBytes(StandardCharsets.UTF_8).length};
        compare("", before, after, changes, truncated, encodedBytes);
        value.put("changes", List.copyOf(changes));
        value.put("truncated", truncated[0]);
        return value;
    }

    private void compare(
            String path,
            JsonNode before,
            JsonNode after,
            List<Map<String, Object>> changes,
            boolean[] truncated,
            int[] encodedBytes) {
        if (Objects.equals(before, after) || truncated[0]) return;
        if (path.getBytes(StandardCharsets.UTF_8).length > MAX_DIFF_PATH_BYTES) {
            truncated[0] = true;
            return;
        }
        if (before != null && after != null && before.isObject() && after.isObject()) {
            var names = new TreeSet<String>();
            before.fieldNames().forEachRemaining(names::add);
            after.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                compare(
                        path + "/" + name.replace("~", "~0").replace("/", "~1"),
                        before.get(name),
                        after.get(name),
                        changes,
                        truncated,
                        encodedBytes);
                if (truncated[0]) break;
            }
            return;
        }
        // Arrays are replaced as a whole; no raw value or frozen prompt is exposed in the diff.
        if (changes.size() == MAX_CHANGES) {
            truncated[0] = true;
            return;
        }
        var change = new LinkedHashMap<String, Object>();
        change.put("path", path);
        change.put("kind", before == null ? "add" : after == null ? "remove" : "replace");
        change.put("beforeHash", before == null ? null : digest(before));
        change.put("afterHash", after == null ? null : digest(after));
        int extra =
                encode(change).getBytes(StandardCharsets.UTF_8).length
                        + (changes.isEmpty() ? 0 : 1);
        if (encodedBytes[0] + extra > MAX_BYTES) {
            truncated[0] = true;
            return;
        }
        encodedBytes[0] += extra;
        changes.add(change);
    }

    private Preflight preflight(Draft draft, ExecutionDefinitions.Definition prepared) {
        var p = prepared.publication();
        return new Preflight(
                draft.id(),
                draft.revision(),
                prepared.definitionHash(),
                p.id(),
                p.version(),
                p.mode());
    }

    private void absentVersion(ExecutionDefinitions.Publication publication, boolean lock) {
        if (!db.queryForList(
                        "SELECT definition_id FROM agent_execution_definition WHERE definition_id=?"
                                + " AND version=?"
                                + (lock ? " FOR UPDATE" : ""),
                        String.class,
                        publication.id(),
                        publication.version())
                .isEmpty()) throw new ApiProblem(409, "EXECUTION_VERSION_EXISTS");
    }

    private Draft required(String id, boolean lock) {
        var value = find(id, lock);
        if (value == null) throw new ApiProblem(404, "EXECUTION_DRAFT_NOT_FOUND");
        return value;
    }

    private Draft find(String id, boolean lock) {
        var values =
                db.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM agent_execution_definition_draft WHERE draft_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (row, n) -> {
                            try {
                                return new Draft(
                                        row.getString("draft_id"),
                                        row.getLong("revision"),
                                        row.getString("status"),
                                        json.readTree(row.getString("publication_json")),
                                        row.getString("published_definition_hash"),
                                        row.getLong("created_at"),
                                        row.getLong("updated_at"));
                            } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
                                throw new IllegalStateException(
                                        "invalid stored execution draft", failure);
                            }
                        },
                        id);
        return values.isEmpty() ? null : values.getFirst();
    }

    private void record(String actor, String action, Draft draft, Map<String, ?> details) {
        var safe = new LinkedHashMap<String, Object>();
        safe.put("draft_id", draft.id());
        safe.put("revision", draft.revision());
        safe.put("status", draft.status());
        safe.putAll(details);
        audit.record(actor, "", "", action, safe);
    }

    private static void editable(Draft draft, long expectedRevision) {
        if (draft.revision() != expectedRevision) throw new ApiProblem(409, "REVISION_CONFLICT");
        if (!draft.status().equals("DRAFT"))
            throw new ApiProblem(409, "EXECUTION_DRAFT_NOT_EDITABLE");
    }

    private static void identity(String id) {
        if (!isId(id)) throw invalid();
    }

    private static boolean isId(String id) {
        return id != null && id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    private static void revision(long revision) {
        if (revision < 0 || revision >= MAX_REVISION) throw invalid();
    }

    private static void hash(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw invalid();
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_EXECUTION_DRAFT");
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "execution draft writes require governance transactions");
    }

    private JsonNode publication(JsonNode value) {
        if (value == null || !value.isObject()) throw invalid();
        depth(value, 0);
        if (encode(value).getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid();
        return value.deepCopy();
    }

    private static void depth(JsonNode value, int level) {
        if (level > MAX_DEPTH
                || value.isMissingNode()
                || value.isPojo()
                || value.isBinary()
                || (value.isDouble() || value.isFloat()) && !Double.isFinite(value.doubleValue()))
            throw invalid();
        for (var child : value) depth(child, level + 1);
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var object = json.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) object.set(name, canonical(value.get(name)));
            return object;
        }
        if (value.isArray()) {
            var array = json.createArrayNode();
            value.forEach(child -> array.add(canonical(child)));
            return array;
        }
        if (value.isNumber()) return DecimalNode.valueOf(value.decimalValue().stripTrailingZeros());
        return value.deepCopy();
    }

    private String digest(JsonNode value) {
        return ApiAccess.hash(encode(canonical(value)));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw invalid();
        }
    }
}
