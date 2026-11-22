package org.streamagent.domain.access;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Immutable application-owned text. Frozen references are input data, never execution authority.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ContextResources {
    public static final int MAX_CHARACTERS = 64000, MAX_BYTES = 256 * 1024, MAX_REFS = 4;
    public static final int CLIENT_BODIES = 256,
            CLIENT_BYTES = 16 * 1024 * 1024,
            SCOPE_BODIES = 64,
            SCOPE_BYTES = 4 * 1024 * 1024;
    public static final int CLIENT_RECORDS = 4096, SCOPE_RECORDS = 1024;
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(4)
                                                    .maxStringLength(MAX_CHARACTERS * 2)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public record Ref(String resource_id, long revision, String sha256) {
        public Ref {
            if (resource_id == null
                    || !resource_id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    || revision < 1
                    || revision == Long.MAX_VALUE
                    || sha256 == null
                    || !sha256.matches("[a-f0-9]{64}"))
                throw new ApiProblem(400, "INVALID_CONTEXT_REF");
        }
    }

    public record Upload(String name, String media_type, String text) {
        public Upload {
            if (name == null
                    || name.isBlank()
                    || name.length() > 200
                    || name.codePoints().anyMatch(Character::isISOControl)
                    || media_type == null
                    || !Set.of("text/plain", "text/markdown").contains(media_type)
                    || text == null
                    || text.isBlank()) throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
            unicode(name);
            unicode(text);
            if (TextTerms.characters(text) > MAX_CHARACTERS
                    || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
                throw new ApiProblem(413, "CONTEXT_RESOURCE_TOO_LARGE");
        }
    }

    public record Attachment(
            Ref ref, String name, String mediaType, String text, int characters, int bytes) {
        public Map<String, Object> content() {
            return Map.of(
                    "resource_id",
                    ref.resource_id(),
                    "revision",
                    ref.revision(),
                    "sha256",
                    ref.sha256(),
                    "name",
                    name,
                    "media_type",
                    mediaType,
                    "text",
                    text);
        }

        public Map<String, Object> provenance() {
            return Map.of(
                    "resource_id",
                    ref.resource_id(),
                    "revision",
                    ref.revision(),
                    "sha256",
                    ref.sha256(),
                    "characters",
                    characters,
                    "bytes",
                    bytes);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.resources.ResourceSnapshots>
            versionedResources;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextStoragePolicy storagePolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextHistoryRetention historyRetention;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextRetentionPolicies retentionPolicies =
            new ContextRetentionPolicies(List.of(), List.of());

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final DurableStore store;
    private final TenantGovernance governance;

    public ContextResources(
            JdbcTemplate db, ApiAccess access, DurableStore store, TenantGovernance governance) {
        this.db = db;
        this.access = access;
        this.store = store;
        this.governance = governance;
    }

    private static void unicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0) throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
            if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i)))
                    throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
            } else if (Character.isLowSurrogate(c))
                throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
        }
    }

    public static Upload parseUpload(String text) {
        if (text == null || text.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024)
            throw new ApiProblem(413, "CONTEXT_RESOURCE_TOO_LARGE");
        final JsonNode value;
        try {
            value = JSON.readTree(text);
        } catch (java.io.IOException invalid) {
            throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
        }
        if (value == null
                || !value.isObject()
                || value.size() != 3
                || !value.path("name").isTextual()
                || !value.path("media_type").isTextual()
                || !value.path("text").isTextual())
            throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
        return new Upload(
                value.get("name").textValue(),
                value.get("media_type").textValue(),
                value.get("text").textValue());
    }

    public static Upload parseUpload(byte[] bytes) {
        if (bytes == null || bytes.length > 1024 * 1024)
            throw new ApiProblem(413, "CONTEXT_RESOURCE_TOO_LARGE");
        try {
            return parseUpload(
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes))
                            .toString());
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new ApiProblem(400, "INVALID_CONTEXT_RESOURCE");
        }
    }

    public static List<Ref> refs(List<Ref> values) {
        if (values == null) return List.of();
        if (values.size() > MAX_REFS) throw new ApiProblem(400, "INVALID_CONTEXT_REFS");
        var ids = new HashSet<String>();
        for (var value : values)
            if (value == null || !ids.add(value.resource_id()))
                throw new ApiProblem(400, "INVALID_CONTEXT_REFS");
        return List.copyOf(values);
    }

    public static List<Ref> parseRefs(JsonNode body) {
        if (!body.has("context_refs")) return List.of();
        var values = body.get("context_refs");
        if (!values.isArray() || values.size() > MAX_REFS)
            throw new ApiProblem(400, "INVALID_CONTEXT_REFS");
        var result = new ArrayList<Ref>();
        for (var value : values) {
            if (!value.isObject()
                    || value.size() != 3
                    || !value.path("resource_id").isTextual()
                    || !value.path("revision").isIntegralNumber()
                    || !value.path("revision").canConvertToLong()
                    || !value.path("sha256").isTextual())
                throw new ApiProblem(400, "INVALID_CONTEXT_REF");
            result.add(
                    new Ref(
                            value.get("resource_id").textValue(),
                            value.get("revision").longValue(),
                            value.get("sha256").textValue()));
        }
        return refs(result);
    }

    public Map<String, Object> upload(ApiAccess.Principal caller, String key, Upload input) {
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        Objects.requireNonNull(input);
        String requestHash =
                ApiAccess.hash(store.json(List.of(input.name(), input.media_type(), input.text())));
        String idempotency = ApiAccess.hash(access.scopeKey(caller, "context.upload\n" + key));
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:write");
                    var previous =
                            db.queryForList(
                                    "SELECT * FROM agent_api_context_resource WHERE client_id=? AND"
                                            + " idempotency_hash=?",
                                    caller.clientId(),
                                    idempotency);
                    if (!previous.isEmpty()) {
                        var row = previous.getFirst();
                        owned(caller, row);
                        if (!requestHash.equals(row.get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return metadata(row);
                    }
                    int bytes = input.text().getBytes(StandardCharsets.UTF_8).length;
                    quota(caller, bytes, false);
                    quota(caller, bytes, true);
                    String id = UUID.randomUUID().toString();
                    long at = store.now();
                    db.update(
                            "INSERT INTO"
                                + " agent_api_context_resource(resource_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,revision,sha256,resource_name,media_type,body,character_count,byte_count,created_key_id,created_at,idempotency_hash,request_hash)"
                                + " VALUES(?,?,?,?,?,?,1,?,?,?,?,?,?,?,?,?,?)",
                            id,
                            caller.clientId(),
                            caller.businessTenant(),
                            caller.businessSubject(),
                            ApiAccess.hash(caller.businessTenant()),
                            ApiAccess.hash(caller.businessSubject()),
                            ApiAccess.hash(input.text()),
                            input.name(),
                            input.media_type(),
                            input.text(),
                            TextTerms.characters(input.text()),
                            bytes,
                            caller.keyId(),
                            at,
                            idempotency,
                            requestHash);
                    return metadata(resource(caller, id, false));
                });
    }

    private void quota(ApiAccess.Principal caller, int bytes, boolean scoped) {
        String where = "client_id=?" + (scoped ? " AND tenant_hash=? AND subject_hash=?" : "");
        Object[] args =
                scoped
                        ? new Object[] {
                            caller.clientId(),
                            ApiAccess.hash(caller.businessTenant()),
                            ApiAccess.hash(caller.businessSubject())
                        }
                        : new Object[] {caller.clientId()};
        var usage =
                db.queryForMap(
                        "SELECT COUNT(*) AS bodies,COALESCE(SUM(byte_count),0) AS bytes FROM"
                                + " agent_api_context_resource WHERE body IS"
                                + " NOT NULL AND "
                                + where,
                        args);
        int bodies =
                storagePolicy == null
                        ? (scoped ? SCOPE_BODIES : CLIENT_BODIES)
                        : (scoped ? storagePolicy.scopeBodies : storagePolicy.clientBodies);
        int capacity =
                storagePolicy == null
                        ? (scoped ? SCOPE_BYTES : CLIENT_BYTES)
                        : (scoped ? storagePolicy.scopeBytes : storagePolicy.clientBytes);
        if (number(usage, "bodies") >= bodies || number(usage, "bytes") + bytes > capacity)
            throw new ApiProblem(429, "CONTEXT_STORAGE_LIMITED");
    }

    /** Export only to the resource owner so business archives can verify the immutable hash. */
    public Map<String, Object> content(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:read");
                    var row = resource(caller, id, false);
                    if (row.get("body") == null)
                        throw new ApiProblem(410, "CONTEXT_RESOURCE_BODY_PURGED");
                    var result = new LinkedHashMap<String, Object>(metadata(row));
                    result.put("text", row.get("body"));
                    return result;
                });
    }

    /** Explicit retirement after the owner archived its evidence; active bindings always pin it. */
    public Map<String, Object> release(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:write");
                    var row = resource(caller, id, true);
                    if (row.get("body") == null) return metadata(row);
                    long at = store.now();
                    if (ContextResourceRetention.bindings(
                                            db, row, at, store.executionFloor(), retentionPolicies)
                                    .blocked()
                            > 0) throw new ApiProblem(409, "CONTEXT_RESOURCE_IN_USE");
                    db.update(
                            "UPDATE agent_api_context_resource SET"
                                + " body=NULL,online_retained=FALSE,purged_at=?,next_cleanup_at=?,deleted_at=CASE"
                                + " WHEN deleted_at=0 THEN ? ELSE deleted_at END WHERE"
                                + " resource_id=?",
                            at,
                            Long.MAX_VALUE,
                            at,
                            id);
                    return metadata(resource(caller, id, false));
                });
    }

    /** Business lifecycle completion may explicitly end history retention early. */
    public Map<String, Object> forget(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:write");
                    var row = resource(caller, id, true);
                    if (row.get("body") != null)
                        throw new ApiProblem(409, "CONTEXT_RESOURCE_BODY_RETAINED");
                    if (historyRetention == null || !historyRetention.forget(caller.clientId(), id))
                        throw new ApiProblem(409, "CONTEXT_RESOURCE_IN_USE");
                    return Map.of("resource_id", id, "history_expired", true);
                });
    }

    public Map<String, Object> usage(ApiAccess.Principal caller) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:read");
                    var value =
                            db.queryForMap(
                                    "SELECT COUNT(*) AS records,COALESCE(SUM(CASE WHEN body IS NOT"
                                        + " NULL THEN 1 ELSE 0 END),0) AS"
                                        + " retained_bodies,COALESCE(SUM(CASE WHEN body IS NOT NULL"
                                        + " THEN byte_count ELSE 0 END),0) AS retained_bytes FROM"
                                        + " agent_api_context_resource WHERE client_id=? AND"
                                        + " tenant_hash=? AND subject_hash=?",
                                    caller.clientId(),
                                    ApiAccess.hash(caller.businessTenant()),
                                    ApiAccess.hash(caller.businessSubject()));
                    return Map.of(
                            "scope",
                            value,
                            "limits",
                            Map.of(
                                    "retained_bodies",
                                    storagePolicy == null
                                            ? SCOPE_BODIES
                                            : storagePolicy.scopeBodies,
                                    "retained_bytes",
                                    storagePolicy == null ? SCOPE_BYTES : storagePolicy.scopeBytes),
                            "historical_receipts_consume_capacity",
                            false,
                            "history_retention_ms",
                            historyRetention != null && historyRetention.applies(caller.clientId())
                                    ? historyRetention.retentionMs()
                                    : 0);
                });
    }

    public Map<String, Object> metadata(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:read");
                    return metadata(resource(caller, id, false));
                });
    }

    public Map<String, Object> delete(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "context:write");
                    var row = resource(caller, id, true);
                    if (number(row, "deleted_at") == 0) {
                        long at = store.now();
                        long bound = 1;
                        try {
                            var proof =
                                    ContextResourceRetention.bindings(
                                            db, row, at, store.executionFloor(), retentionPolicies);
                            bound = proof.refs() > 0 || proof.blocked() > 0 ? 1 : 0;
                        } catch (RuntimeException unproven) {
                            // Deletion still hides the resource from new admissions. Missing or
                            // failing proof providers cannot physically retire an unknown owner.
                        }
                        db.update(
                                "UPDATE agent_api_context_resource SET"
                                    + " deleted_at=?,online_retained=CASE WHEN ?=0 THEN FALSE ELSE"
                                    + " online_retained END,body=CASE WHEN ?=0 THEN NULL ELSE body"
                                    + " END,purged_at=CASE WHEN ?=0 THEN ? ELSE purged_at"
                                    + " END,next_cleanup_at=CASE WHEN ?=0 THEN ? ELSE"
                                    + " next_cleanup_at END WHERE resource_id=?",
                                at,
                                bound,
                                bound,
                                bound,
                                at,
                                bound,
                                Long.MAX_VALUE,
                                id);
                    }
                    return metadata(resource(caller, id, false));
                });
    }

    /**
     * Admission holds the application/client lock, so delete and quota decisions cannot race it.
     */
    public List<Ref> freeze(ApiAccess.Principal caller, List<Ref> input) {
        var values = refs(input);
        if (values.isEmpty()) return values;
        transaction();
        access.requireKey(caller, "context:read");
        var rows = new HashMap<String, Map<String, Object>>();
        for (var ref : values.stream().sorted(Comparator.comparing(Ref::resource_id)).toList()) {
            var row = resource(caller, ref.resource_id(), true);
            if (number(row, "deleted_at") != 0 || row.get("body") == null)
                throw new ApiProblem(410, "CONTEXT_RESOURCE_DELETED");
            if (number(row, "revision") != ref.revision()
                    || !ref.sha256().equals(row.get("sha256")))
                throw new ApiProblem(409, "CONTEXT_RESOURCE_CHANGED");
            if (versionedResources != null) {
                var snapshots = versionedResources.getIfAvailable();
                if (snapshots != null) snapshots.authorizeBinding(caller, ref.resource_id());
            }
            rows.put(ref.resource_id(), row);
        }
        long characters = 0, bytes = 0;
        for (var ref : values) {
            characters += number(rows.get(ref.resource_id()), "character_count");
            bytes += number(rows.get(ref.resource_id()), "byte_count");
        }
        if (characters > MAX_CHARACTERS || bytes > MAX_BYTES)
            throw new ApiProblem(413, "CONTEXT_REFS_TOO_LARGE");
        return values;
    }

    public void bindTask(ApiAccess.Principal caller, String task, List<Ref> input) {
        var values = refs(input);
        if (values.isEmpty()) return;
        transaction();
        var rows =
                db.queryForList(
                        "SELECT session_id FROM agent_api_task WHERE task_id=? AND client_id=?",
                        task,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        access.requireTaskScope(
                caller, (String) rows.getFirst().get("session_id"), "TASK_NOT_FOUND");
        for (int i = 0; i < values.size(); i++) {
            var ref = values.get(i);
            var frozen = resource(caller, ref.resource_id(), true);
            if (number(frozen, "revision") != ref.revision()
                    || !ref.sha256().equals(frozen.get("sha256"))
                    || frozen.get("body") == null)
                throw new ApiProblem(409, "CONTEXT_RESOURCE_CHANGED");
            if (versionedResources != null) {
                var snapshots = versionedResources.getIfAvailable();
                if (snapshots != null) snapshots.authorizeBinding(caller, ref.resource_id());
            }
            db.update(
                    "INSERT INTO"
                            + " agent_api_task_context(task_id,ordinal,resource_id,revision,sha256)"
                            + " VALUES(?,?,?,?,?)",
                    task,
                    i,
                    ref.resource_id(),
                    ref.revision(),
                    ref.sha256());
        }
    }

    /** Complete immutable content for an admission fit check, under the ordinary scope locks. */
    public List<Attachment> admissionAttachments(ApiAccess.Principal caller, List<Ref> input) {
        var result = new ArrayList<Attachment>();
        for (var ref : freeze(caller, input)) {
            var row = resource(caller, ref.resource_id(), true);
            String body = (String) row.get("body");
            int characters = TextTerms.characters(body);
            int bytes = body.getBytes(StandardCharsets.UTF_8).length;
            if (!ref.sha256().equals(ApiAccess.hash(body))
                    || characters != number(row, "character_count")
                    || bytes != number(row, "byte_count"))
                throw new IllegalStateException("context resource snapshot mismatch");
            result.add(
                    new Attachment(
                            ref,
                            (String) row.get("resource_name"),
                            (String) row.get("media_type"),
                            body,
                            characters,
                            bytes));
        }
        return List.copyOf(result);
    }

    public void bindWorkflow(ApiAccess.Principal caller, String workflow, List<Ref> input) {
        var values = refs(input);
        if (values.isEmpty()) return;
        transaction();
        requireWorkflow(caller, workflow);
        for (int i = 0; i < values.size(); i++) {
            var ref = values.get(i);
            db.update(
                    "INSERT INTO"
                        + " agent_api_workflow_context(workflow_id,ordinal,resource_id,revision,sha256)"
                        + " VALUES(?,?,?,?,?)",
                    workflow,
                    i,
                    ref.resource_id(),
                    ref.revision(),
                    ref.sha256());
        }
    }

    /** Batch-wide retention edges; each leaf still has the ordinary four-ref/64k limit. */
    void bindBatchWorkflow(ApiAccess.Principal caller, String workflow, Collection<Ref> input) {
        transaction();
        requireWorkflow(caller, workflow);
        var values =
                input.stream().distinct().sorted(Comparator.comparing(Ref::resource_id)).toList();
        if (values.size() > WorkflowBatch.MAX_NODES * MAX_REFS)
            throw new ApiProblem(400, "INVALID_CONTEXT_REFS");
        long ordinal =
                db.queryForObject(
                        "SELECT COALESCE(MAX(ordinal),-1)+1 FROM agent_api_workflow_context WHERE"
                                + " workflow_id=?",
                        Long.class,
                        workflow);
        for (var ref : values) {
            freeze(caller, List.of(ref));
            if (db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow_context WHERE workflow_id=?"
                                    + " AND resource_id=?",
                            Integer.class,
                            workflow,
                            ref.resource_id())
                    == 0)
                db.update(
                        "INSERT INTO"
                            + " agent_api_workflow_context(workflow_id,ordinal,resource_id,revision,sha256)"
                            + " VALUES(?,?,?,?,?)",
                        workflow,
                        ordinal++,
                        ref.resource_id(),
                        ref.revision(),
                        ref.sha256());
        }
    }

    /**
     * Accepted input survives resource deletion and key rotation; parent execution authority is
     * rechecked by dispatch.
     */
    public List<Ref> inherited(ApiAccess.Principal caller, String workflow) {
        transaction();
        requireWorkflow(caller, workflow);
        return refs(
                db.query(
                        "SELECT resource_id,revision,sha256 FROM agent_api_workflow_context WHERE"
                                + " workflow_id=? ORDER BY ordinal",
                        (r, i) -> new Ref(r.getString(1), r.getLong(2), r.getString(3)),
                        workflow));
    }

    private void requireWorkflow(ApiAccess.Principal caller, String id) {
        var rows =
                db.queryForList(
                        "SELECT"
                            + " client_id,business_tenant,business_subject,context_history_expired_at"
                            + " FROM agent_api_workflow WHERE workflow_id=?",
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
        access.requireWorkflowScope(caller, rows.getFirst(), "WORKFLOW_NOT_FOUND");
        if (number(rows.getFirst(), "context_history_expired_at") > 0)
            throw new ApiProblem(410, "CONTEXT_HISTORY_EXPIRED");
    }

    /**
     * Called only for a known Run; never resolves user-provided IDs and never writes resource
     * state.
     */
    public List<Attachment> forRun(DurableStore.Run run) {
        var owners =
                db.queryForList(
                        "SELECT t.task_id,t.client_id,COALESCE(s.business_tenant,'') AS"
                            + " business_tenant,COALESCE(s.business_subject,'') AS"
                            + " business_subject,s.client_id AS"
                            + " scope_client,t.context_history_expired_at FROM agent_api_task t"
                            + " LEFT JOIN agent_api_session_scope s ON s.session_id=t.session_id"
                            + " WHERE t.run_id=? AND t.session_id=?",
                        run.id(),
                        run.sessionId());
        if (owners.isEmpty()) return List.of();
        if (owners.size() != 1) throw new IllegalStateException("context run owner ambiguous");
        var owner = owners.getFirst();
        if (owner.get("scope_client") != null
                && !owner.get("client_id").equals(owner.get("scope_client")))
            throw new IllegalStateException("context scope owner mismatch");
        if (number(owner, "context_history_expired_at") > 0)
            throw new ApiProblem(410, "CONTEXT_HISTORY_EXPIRED");
        var caller =
                new ApiAccess.Principal(
                        (String) owner.get("client_id"),
                        "",
                        Set.of(),
                        (String) owner.get("business_tenant"),
                        (String) owner.get("business_subject"));
        var result =
                db.query(
                        "SELECT r.*,b.revision AS frozen_revision,b.sha256 AS frozen_sha256 FROM"
                            + " agent_api_task_context b JOIN agent_api_context_resource r ON"
                            + " r.resource_id=b.resource_id WHERE b.task_id=? ORDER BY b.ordinal"
                            + " LIMIT 5",
                        (r, i) -> {
                            if (!caller.clientId().equals(r.getString("client_id"))
                                    || !caller.businessTenant()
                                            .equals(r.getString("business_tenant"))
                                    || !caller.businessSubject()
                                            .equals(r.getString("business_subject")))
                                throw new IllegalStateException(
                                        "context resource ownership mismatch");
                            var ref =
                                    new Ref(
                                            r.getString("resource_id"),
                                            r.getLong("frozen_revision"),
                                            r.getString("frozen_sha256"));
                            String body = r.getString("body");
                            if (body == null
                                    || ref.revision() != r.getLong("revision")
                                    || !ref.sha256().equals(r.getString("sha256"))
                                    || !ApiAccess.hash(caller.businessTenant())
                                            .equals(r.getString("tenant_hash"))
                                    || !ApiAccess.hash(caller.businessSubject())
                                            .equals(r.getString("subject_hash"))
                                    || !ref.sha256().equals(ApiAccess.hash(body))
                                    || TextTerms.characters(body) != r.getInt("character_count")
                                    || body.getBytes(StandardCharsets.UTF_8).length
                                            != r.getInt("byte_count"))
                                throw new IllegalStateException(
                                        "context resource snapshot mismatch");
                            return new Attachment(
                                    ref,
                                    r.getString("resource_name"),
                                    r.getString("media_type"),
                                    body,
                                    r.getInt("character_count"),
                                    r.getInt("byte_count"));
                        },
                        owner.get("task_id"));
        long bound =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task_context WHERE task_id=?",
                        Long.class,
                        owner.get("task_id"));
        if (bound != result.size())
            throw new IllegalStateException("context resource binding missing");
        if (result.size() > MAX_REFS
                || result.stream().mapToLong(Attachment::characters).sum() > MAX_CHARACTERS
                || result.stream().mapToLong(Attachment::bytes).sum() > MAX_BYTES)
            throw new IllegalStateException("context resource snapshot budget exceeded");
        return List.copyOf(result);
    }

    /** Bounded cursor read of an attachment already bound to this active Run. */
    public Map<String, Object> readPage(
            DurableStore.Run run, String resourceId, int offset, int maxChars, Runnable guard) {
        Objects.requireNonNull(run);
        Objects.requireNonNull(guard);
        guard.run();
        if (resourceId == null
                || !resourceId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(400, "INVALID_CONTEXT_REF");
        if (offset < 0 || maxChars < 1 || maxChars > 8000)
            throw new IllegalArgumentException("invalid context read bounds");
        var attachment = boundForRun(run, resourceId);
        String text = attachment.text();
        if (offset > text.length()
                || offset > 0
                        && offset < text.length()
                        && Character.isLowSurrogate(text.charAt(offset)))
            throw new IllegalArgumentException("invalid context cursor");
        int end = Math.min(text.length(), offset + maxChars);
        if (end > offset && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1)))
            end--;
        guard.run();
        var result = new LinkedHashMap<String, Object>();
        result.put("resource_id", attachment.ref().resource_id());
        result.put("revision", attachment.ref().revision());
        result.put("sha256", attachment.ref().sha256());
        result.put("name", attachment.name());
        result.put("media_type", attachment.mediaType());
        result.put("offset", offset);
        result.put("next_offset", end);
        result.put("has_more", end < text.length());
        result.put("total_characters", text.length());
        result.put("text", text.substring(offset, end));
        while (access.encode(result).getBytes(StandardCharsets.UTF_8).length > 15000
                && end > offset) {
            end = Math.max(offset, end - 500);
            if (end > offset && end < text.length() && Character.isLowSurrogate(text.charAt(end)))
                end--;
            result.put("text", text.substring(offset, end));
            result.put("next_offset", end);
            result.put("has_more", end < text.length());
        }
        return Map.copyOf(result);
    }

    /** Bounded literal text search within an attachment already bound to this active Run. */
    public Map<String, Object> searchText(
            DurableStore.Run run, String resourceId, String query, Runnable guard) {
        Objects.requireNonNull(run);
        Objects.requireNonNull(guard);
        guard.run();
        if (resourceId == null
                || !resourceId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(400, "INVALID_CONTEXT_REF");
        if (query == null || query.isEmpty() || query.length() > 200)
            throw new IllegalArgumentException("invalid context search query");
        var attachment = boundForRun(run, resourceId);
        String text = attachment.text();
        var matches = new ArrayList<Map<String, Object>>();
        boolean truncated = false;
        int line = 1;
        int lineStart = 0;
        int length = text.length();
        while (lineStart <= length) {
            int nl = text.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? length : nl;
            String segment = text.substring(lineStart, lineEnd);
            int hit = segment.indexOf(query);
            if (hit >= 0) {
                if (matches.size() >= 20) {
                    truncated = true;
                    break;
                }
                int excerptStart = Math.max(0, hit - 80);
                int excerptEnd = Math.min(segment.length(), hit + query.length() + 180);
                if (excerptStart > 0
                        && excerptStart < segment.length()
                        && Character.isLowSurrogate(segment.charAt(excerptStart))) excerptStart++;
                if (excerptEnd > excerptStart
                        && excerptEnd < segment.length()
                        && Character.isHighSurrogate(segment.charAt(excerptEnd - 1))) excerptEnd--;
                matches.add(
                        Map.of(
                                "line",
                                line,
                                "offset",
                                lineStart + hit,
                                "text",
                                segment.substring(excerptStart, excerptEnd)));
            }
            if (nl < 0) break;
            lineStart = nl + 1;
            line++;
        }
        guard.run();
        return Map.of(
                "resource_id",
                attachment.ref().resource_id(),
                "revision",
                attachment.ref().revision(),
                "sha256",
                attachment.ref().sha256(),
                "name",
                attachment.name(),
                "matches",
                List.copyOf(matches),
                "truncated",
                truncated);
    }

    private Attachment boundForRun(DurableStore.Run run, String resourceId) {
        return forRun(run).stream()
                .filter(a -> resourceId.equals(a.ref().resource_id()))
                .findFirst()
                .orElseThrow(() -> new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND"));
    }

    private Map<String, Object> resource(ApiAccess.Principal caller, String id, boolean lock) {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND");
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_context_resource WHERE resource_id=? AND"
                                + " client_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        id,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND");
        var row = rows.getFirst();
        owned(caller, row);
        return row;
    }

    private static void owned(ApiAccess.Principal caller, Map<String, Object> row) {
        if (!caller.clientId().equals(row.get("client_id"))
                || !caller.businessTenant().equals(row.get("business_tenant"))
                || !caller.businessSubject().equals(row.get("business_subject")))
            throw new ApiProblem(404, "CONTEXT_RESOURCE_NOT_FOUND");
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private static Map<String, Object> metadata(Map<String, Object> row) {
        var value = new LinkedHashMap<String, Object>();
        value.put("resource_id", row.get("resource_id"));
        value.put("revision", number(row, "revision"));
        value.put("sha256", row.get("sha256"));
        value.put("name", row.get("resource_name"));
        value.put("media_type", row.get("media_type"));
        value.put("characters", number(row, "character_count"));
        value.put("bytes", number(row, "byte_count"));
        value.put("created_at", number(row, "created_at"));
        value.put("deleted", number(row, "deleted_at") != 0);
        value.put("body_retained", row.get("body") != null);
        value.put("purged_at", row.get("purged_at"));
        return value;
    }

    private static void transaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "context resource binding requires admission transaction");
    }
}
