package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;
import java.util.function.Supplier;

/** Business state only. Task/Run and ApplicationSchedules remain execution authorities. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewStore {
    public record Repository(
            String capabilityId,
            String capabilityVersion,
            String policyHash,
            String publication,
            boolean enabled,
            String resourceSource) {
        public Repository(
                String capabilityId,
                String capabilityVersion,
                String policyHash,
                String publication,
                boolean enabled) {
            this(capabilityId, capabilityVersion, policyHash, publication, enabled, "");
        }

        public Repository {
            if (capabilityId == null
                    || !capabilityId.matches("[A-Za-z0-9_.-]{1,100}")
                    || capabilityVersion == null
                    || !capabilityVersion.matches("[A-Za-z0-9_.-]{1,32}")
                    || policyHash == null
                    || !policyHash.matches("[a-f0-9]{64}")
                    || !Set.of("advice_only", "comment_only", "gated").contains(publication)
                    || resourceSource == null
                    || !resourceSource.isEmpty() && !resourceSource.matches("[a-z][a-z0-9-]{0,63}"))
                throw new ApiProblem(400, "INVALID_REVIEW_CONFIGURATION");
        }
    }

    public record Claim(String eventId, String token, long epoch, long leaseUntil) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<ReviewNativeExecution> nativeExecution;

    final JdbcTemplate db;
    final TransactionTemplate tx;
    final ApiAccess access;
    final ObjectMapper json;
    private final TenantGovernance governance;
    private ReviewExecutionAdmission executionAdmission;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.execution.ExecutionAdmissions executionAdmissions;

    @org.springframework.beans.factory.annotation.Autowired
    void executionAdmission(ReviewExecutionAdmission admission) {
        this.executionAdmission = admission;
    }

    public ReviewStore(
            JdbcTemplate db,
            TransactionTemplate tx,
            ApiAccess access,
            ObjectMapper json,
            TenantGovernance governance) {
        this.db = db;
        this.tx = tx;
        this.access = access;
        this.json = json;
        this.governance = governance;
        this.executionAdmission = new ReviewExecutionAdmission(db, json, false);
    }

    public static String scope(ApiAccess.Principal p) {
        return ApiAccess.hash(
                p.clientId() + "\n" + p.businessTenant() + "\n" + p.businessSubject());
    }

    public static String repository(String value) {
        if (value == null
                || !value.matches("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")
                || Arrays.stream(value.split("/")).anyMatch(x -> x.equals(".") || x.equals("..")))
            throw new ApiProblem(400, "INVALID_REPOSITORY");
        return value.toLowerCase(Locale.ROOT);
    }

    public static String sha(String value) {
        if (value == null || !value.matches("[a-f0-9]{40}|[a-f0-9]{64}"))
            throw new ApiProblem(400, "IMMUTABLE_REVIEW_HEAD_REQUIRED");
        return value;
    }

    public long now() {
        return DatabaseClock.now(db);
    }

    String encode(Object value) {
        return access.encode(value);
    }

    JsonNode parse(String value) {
        return access.decode(value, JsonNode.class);
    }

    <T> T authorized(ApiAccess.Principal caller, String permission, Supplier<T> action) {
        // Follow the generic WorkItem admission lock order: platform tenant, client/key, consumer.
        // Locking client before tenant can deadlock against WorkItems.dispatch under MySQL.
        access.client(caller.clientId());
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () ->
                        tx.execute(
                                status -> {
                                    if (nativeExecution == null
                                            || nativeExecution.getIfAvailable() == null
                                            || !nativeExecution
                                                    .getObject()
                                                    .authorize(caller, permission))
                                        access.requireKey(caller, permission);
                                    access.requireBusinessCreation(caller);
                                    return action.get();
                                }));
    }

    boolean nativePublication(ApiAccess.Principal p) {
        return nativeExecution != null
                && nativeExecution.getIfAvailable() != null
                && nativeExecution.getObject().nativePublication(p);
    }

    void requirePublicationEvent(ApiAccess.Principal p, Map<String, Object> event) {
        if (nativeExecution != null && nativeExecution.getIfAvailable() != null)
            nativeExecution.getObject().requirePublicationEvent(p, event);
    }

    long publicationAfter() {
        return nativeExecution == null || nativeExecution.getIfAvailable() == null
                ? Long.MAX_VALUE
                : nativeExecution.getObject().publicationAfter();
    }

    List<Map<String, Object>> rows(String sql, Object... args) {
        return db.queryForList(sql, args).stream()
                .map(
                        r -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            r.forEach((k, v) -> m.put(k.toLowerCase(Locale.ROOT), v));
                            return m;
                        })
                .toList();
    }

    Map<String, Object> config(ApiAccess.Principal p, String repo) {
        var r =
                rows(
                        "SELECT * FROM agent_review_repository WHERE scope_key=? AND repository=?",
                        scope(p),
                        repository(repo));
        if (r.isEmpty()) throw new ApiProblem(404, "REVIEW_REPOSITORY_NOT_FOUND");
        if (!Boolean.TRUE.equals(r.getFirst().get("enabled")))
            throw new ApiProblem(403, "REVIEW_REPOSITORY_DISABLED");
        return r.getFirst();
    }

    /** Deployment/operator provisioning, deliberately not exposed as a public route. */
    public void configure(ApiAccess.Principal p, String repo, Repository c) {
        String canonical = repository(repo);
        authorized(
                p,
                "reviews:configure",
                () -> {
                    access.lockedClient(p.clientId());
                    var existing =
                            rows(
                                    "SELECT * FROM agent_review_repository WHERE scope_key=? AND"
                                            + " repository=?",
                                    scope(p),
                                    canonical);
                    if (!existing.isEmpty()) {
                        // Accepted events freeze policy/capability. Configuration edits never
                        // rewrite them.
                        db.update(
                                "UPDATE agent_review_repository SET"
                                    + " capability_id=?,capability_version=?,policy_hash=?,publication=?,enabled=?,resource_source=?"
                                    + " WHERE scope_key=? AND repository=?",
                                c.capabilityId(),
                                c.capabilityVersion(),
                                c.policyHash(),
                                c.publication(),
                                c.enabled(),
                                c.resourceSource(),
                                scope(p),
                                canonical);
                    } else {
                        db.update(
                                "INSERT INTO"
                                    + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                                scope(p),
                                canonical,
                                p.clientId(),
                                p.businessTenant(),
                                p.businessSubject(),
                                c.capabilityId(),
                                c.capabilityVersion(),
                                c.policyHash(),
                                c.publication(),
                                c.enabled(),
                                c.resourceSource());
                    }
                    if (rows(
                                    "SELECT repository FROM agent_review_consumer WHERE"
                                            + " repository=?",
                                    canonical)
                            .isEmpty())
                        db.update(
                                "INSERT INTO agent_review_consumer VALUES(?,'PYTHON','',0,'',?)",
                                canonical,
                                now());
                    audit(
                            p,
                            "CONFIGURE",
                            canonical,
                            Map.of("policy", c.policyHash(), "publication", c.publication()));
                    return null;
                });
    }

    Map<String, Object> lockConsumer(String repo) {
        var r = rows("SELECT * FROM agent_review_consumer WHERE repository=? FOR UPDATE", repo);
        if (r.isEmpty()) throw new ApiProblem(409, "REVIEW_CONSUMER_NOT_PREPARED");
        return r.getFirst();
    }

    long requireJava(ApiAccess.Principal p, String repo) {
        return executionAdmission.requireConsumer(p, repo, true);
    }

    boolean admissionReady(ApiAccess.Principal p, String repo) {
        return executionAdmission.ready(p, repo);
    }

    /** Must be in the same outer event/WorkItem/Task dispatch transaction, before commit. */
    void bindExecution(ApiAccess.Principal p, Claim claim, String task) {
        leased(p, claim);
        var runs =
                rows(
                        "SELECT run_id FROM agent_api_task WHERE task_id=? AND client_id=?",
                        task,
                        p.clientId());
        if (runs.size() != 1 || executionAdmissions == null)
            throw new ApiProblem(503, "REVIEW_EXECUTION_ADMISSION_UNAVAILABLE");
        executionAdmissions.bind(
                new org.streamagent.domain.execution.ExecutionAdmissions.Binding(
                        (String) runs.getFirst().get("run_id"),
                        "review",
                        claim.eventId(),
                        scope(p),
                        claim.epoch()));
    }

    /** Preparation primitive, no timer invokes it. Evidence is an approval/stop receipt hash. */
    public Map<String, Object> transfer(
            ApiAccess.Principal p,
            String repo,
            String expectedOwner,
            long expectedEpoch,
            String owner,
            String evidenceHash) {
        String canonical = repository(repo);
        return authorized(
                p,
                "reviews:control",
                () -> {
                    config(p, canonical);
                    if (!Set.of("PYTHON", "NONE", "JAVA").contains(owner)
                            || evidenceHash == null
                            || !evidenceHash.matches("[a-f0-9]{64}"))
                        throw new ApiProblem(400, "REVIEW_CUTOVER_EVIDENCE_REQUIRED");
                    var old = lockConsumer(canonical);
                    if (!expectedOwner.equals(old.get("owner"))
                            || expectedEpoch != ((Number) old.get("epoch")).longValue())
                        throw new ApiProblem(409, "REVIEW_FENCE_CONFLICT");
                    if ("JAVA".equals(old.get("owner")) && !scope(p).equals(old.get("scope_key")))
                        throw new ApiProblem(404, "REVIEW_REPOSITORY_NOT_FOUND");
                    if (!rows(
                                            "SELECT event_id FROM agent_review_event WHERE"
                                                    + " repository=? AND lease_until>?",
                                            canonical,
                                            now())
                                    .isEmpty()
                            || !rows(
                                            "SELECT d.delivery_id FROM agent_review_delivery d"
                                                    + " WHERE d.repository=? AND d.state IN"
                                                    + " ('SUBMITTING','UNKNOWN') AND NOT "
                                                    + ReviewQuarantine.HELD,
                                            canonical)
                                    .isEmpty())
                        throw new ApiProblem(409, "REVIEW_DRAIN_OR_RECONCILIATION_REQUIRED");
                    db.update(
                            "UPDATE agent_review_consumer SET"
                                + " owner=?,scope_key=?,epoch=?,attestation=?,updated_at=? WHERE"
                                + " repository=?",
                            owner,
                            "JAVA".equals(owner) ? scope(p) : "",
                            expectedEpoch + 1,
                            evidenceHash,
                            now(),
                            canonical);
                    audit(
                            p,
                            "CONSUMER_TRANSFER",
                            canonical,
                            Map.of(
                                    "from",
                                    expectedOwner,
                                    "to",
                                    owner,
                                    "epoch",
                                    expectedEpoch + 1,
                                    "evidence",
                                    evidenceHash));
                    return Map.of("owner", owner, "epoch", expectedEpoch + 1);
                });
    }

    Map<String, Object> owned(ApiAccess.Principal p, String id) {
        var r =
                rows(
                        "SELECT * FROM agent_review_event WHERE event_id=? AND scope_key=?",
                        id,
                        scope(p));
        if (r.isEmpty()) throw new ApiProblem(404, "REVIEW_EVENT_NOT_FOUND");
        config(p, (String) r.getFirst().get("repository"));
        return r.getFirst();
    }

    boolean latest(ApiAccess.Principal p, Map<String, Object> e) {
        return rows(
                        "SELECT event_id FROM agent_review_event WHERE scope_key=? AND repository=?"
                                + " AND item_number=? AND created_at>?",
                        scope(p),
                        e.get("repository"),
                        e.get("item_number"),
                        e.get("created_at"))
                .isEmpty();
    }

    List<Map<String, Object>> pending(ApiAccess.Principal p, String repo) {
        return authorized(
                p,
                "reviews:read",
                () -> {
                    config(p, repo);
                    return rows(
                            "SELECT event_id,state,kind FROM agent_review_event WHERE scope_key=?"
                                    + " AND repository=? AND import_id IS NULL AND state IN"
                                    + " ('PENDING','DISPATCHING','RUNNING','UNKNOWN','RECOVERING')"
                                    + " ORDER BY CASE WHEN task_id IS NOT NULL THEN 0 ELSE 1"
                                    + " END,updated_at,event_id LIMIT 8",
                            scope(p),
                            repository(repo));
                });
    }

    public Map<String, Object> view(ApiAccess.Principal p, String id) {
        return authorized(
                p,
                "reviews:read",
                () -> {
                    var r = new LinkedHashMap<>(owned(p, id));
                    r.remove("lease_hash");
                    r.put("preparation_failure", List.of());
                    r.put(
                            "deliveries",
                            rows(
                                    "SELECT delivery_id,action,state,review_id,url,head_sha FROM"
                                        + " agent_review_delivery WHERE event_id=? AND scope_key=?",
                                    id,
                                    scope(p)));
                    ReviewReadOnlyStatus.enrich(
                            this, List.of(r), scope(p), (String) r.get("repository"));
                    return r;
                });
    }

    public List<Map<String, Object>> list(ApiAccess.Principal p, String repo) {
        return list(p, repo, Long.MAX_VALUE, 100, ReviewReadOnlyStatus.Filters.none());
    }

    public List<Map<String, Object>> list(
            ApiAccess.Principal p,
            String repo,
            long before,
            int limit,
            ReviewReadOnlyStatus.Filters filters) {
        if (limit < 1 || limit > 100 || before < 1)
            throw new ApiProblem(400, "INVALID_REVIEW_PAGE");
        return authorized(
                p,
                "reviews:read",
                () -> {
                    config(p, repo);
                    var args = new ArrayList<Object>(List.of(scope(p), repository(repo), before));
                    String statusWhere = ReviewReadOnlyStatus.where(filters, args);
                    args.add(limit);
                    var events =
                            rows(
                                    "SELECT"
                                        + " e.event_id,e.item_number,e.kind,e.head_sha,e.state,e.diagnostic,e.legacy_id,e.task_id,e.import_id,e.created_at"
                                        + " AS page_position FROM agent_review_event e WHERE"
                                        + " e.scope_key=? AND e.repository=? AND e.created_at<? AND"
                                        + " (e.import_id IS NULL OR e.import_id NOT IN (SELECT"
                                        + " import_id FROM agent_review_import WHERE"
                                        + " status='PURGED'))"
                                            + statusWhere
                                            + " ORDER BY e.created_at DESC,e.event_id LIMIT ?",
                                    args.toArray());
                    ReviewReadOnlyStatus.enrich(this, events, scope(p), repository(repo));
                    return events;
                });
    }

    /**
     * Automatic PR identity is repo + number + HEAD + frozen review policy; reruns are explicit.
     */
    public Map<String, Object> admit(
            ApiAccess.Principal p, JsonNode snapshot, String rerunKey, String reason) {
        return admit(p, snapshot, rerunKey, reason, null);
    }

    Map<String, Object> admitPreparationSuccessor(
            ApiAccess.Principal p, JsonNode snapshot, Map<String, Object> held) {
        return admit(p, normalize(p, snapshot), null, null, held);
    }

    private Map<String, Object> admit(
            ApiAccess.Principal p,
            JsonNode snapshot,
            String rerunKey,
            String reason,
            Map<String, Object> held) {
        String repo = repository(snapshot.path("repository").asText());
        long number = snapshot.path("number").asLong();
        String kind = snapshot.path("kind").asText();
        if (number < 1
                || number > 2147483647L
                || !Set.of("PR", "ISSUE").contains(kind)
                || snapshot.path("title").asText().isBlank()
                || encode(snapshot).length() > ReviewCollector.MAX_SNAPSHOT_CHARACTERS)
            throw new ApiProblem(400, "INVALID_REVIEW_SNAPSHOT");
        String head = "PR".equals(kind) ? sha(snapshot.path("head_sha").asText()) : "";
        String base = "PR".equals(kind) ? sha(snapshot.path("base_sha").asText()) : "";
        boolean manual = rerunKey != null;
        if (manual
                && (!rerunKey.matches("[A-Za-z0-9_.:-]{1,128}")
                        || reason == null
                        || reason.isBlank()
                        || reason.length() > 2000))
            throw new ApiProblem(400, "EXPLICIT_RERUN_REASON_REQUIRED");
        return authorized(
                p,
                "reviews:write",
                () -> {
                    requireJava(p, repo);
                    var c = config(p, repo);
                    // Freeze capability and publication policy with the event, not mutable
                    // configuration.
                    var frozen =
                            (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.deepCopy();
                    frozen.set(
                            "review_configuration",
                            held == null
                                    ? json.valueToTree(c)
                                    : parse((String) held.get("snapshot_json"))
                                            .path("review_configuration"));
                    if (manual)
                        ((com.fasterxml.jackson.databind.node.ObjectNode) frozen)
                                .put(
                                        "review_request_hash",
                                        ApiAccess.hash(encode(List.of(snapshot, reason))))
                                .put("analysis_request", reason);
                    String policy = held == null ? policy(c) : (String) held.get("policy_hash");
                    String identity =
                            manual
                                    ? "manual:" + rerunKey
                                    : "automatic:"
                                            + number
                                            + ":"
                                            + kind
                                            + ":"
                                            + (head.isEmpty() ? issueFingerprint(snapshot) : head)
                                            + ":"
                                            + policy;
                    String dedup = ApiAccess.hash(repo + "\n" + identity);
                    // Imported history cannot accidentally turn into a fresh automatic review.
                    if (!manual) {
                        var imported =
                                rows(
                                        "SELECT event_id FROM agent_review_event WHERE scope_key=?"
                                            + " AND repository=? AND item_number=? AND (head_sha=?"
                                            + " OR kind='ISSUE') AND import_id IS NOT NULL ORDER BY"
                                            + " legacy_id DESC",
                                        scope(p),
                                        repo,
                                        number,
                                        head);
                        if (!imported.isEmpty()) {
                            if (held != null) throw preparationHeadAlreadyAdmitted();
                            return view(p, (String) imported.getFirst().get("event_id"));
                        }
                    }
                    // Publication/source configuration changes are not new GitHub HEADs.
                    // Preserve existing native advice-only events and DONE work under their policy.
                    if (!manual && !head.isEmpty()) {
                        var sameHead =
                                rows(
                                        "SELECT * FROM agent_review_event WHERE scope_key=? AND"
                                            + " repository=? AND item_number=? AND kind='PR' AND"
                                            + " head_sha=? ORDER BY created_at DESC,event_id DESC"
                                            + " LIMIT 1",
                                        scope(p),
                                        repo,
                                        number,
                                        head);
                        if (!sameHead.isEmpty()) {
                            if (held != null) throw preparationHeadAlreadyAdmitted();
                            var previous = sameHead.getFirst();
                            boolean previousHeld =
                                    "PREPARATION_HELD".equals(previous.get("state"))
                                            && previous.get("task_id") == null
                                            && previous.get("import_id") == null;
                            var before = parse((String) previous.get("snapshot_json"));
                            boolean fresh = false;
                            for (String field :
                                    List.of(
                                            "body",
                                            "discussion",
                                            "reviews",
                                            "review_comments",
                                            "files",
                                            "ci"))
                                fresh |= !Objects.equals(before.get(field), snapshot.get(field));
                            if (!previousHeld || !fresh)
                                return view(p, (String) previous.get("event_id"));
                            noUncertain(repo, number);
                            // A genuinely new immutable evidence snapshot may supersede an
                            // unexecuted hold.
                            // Publication policy stays frozen to the original event; configuration
                            // edits alone cannot replay it.
                            ((com.fasterxml.jackson.databind.node.ObjectNode) frozen)
                                    .set(
                                            "review_configuration",
                                            before.path("review_configuration"));
                            policy = (String) previous.get("policy_hash");
                            dedup =
                                    ApiAccess.hash(
                                            repo
                                                    + "\npreparation-successor:"
                                                    + previous.get("event_id")
                                                    + ":"
                                                    + ApiAccess.hash(encode(frozen)));
                        }
                    }
                    var prior =
                            rows(
                                    "SELECT * FROM agent_review_event WHERE scope_key=? AND"
                                            + " dedup_hash=?",
                                    scope(p),
                                    dedup);
                    if (!prior.isEmpty()) {
                        if (held != null) throw preparationHeadAlreadyAdmitted();
                        if (manual
                                && !ApiAccess.hash(encode(List.of(snapshot, reason)))
                                        .equals(
                                                parse(
                                                                (String)
                                                                        prior.getFirst()
                                                                                .get(
                                                                                        "snapshot_json"))
                                                        .path("review_request_hash")
                                                        .asText()))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return view(p, (String) prior.getFirst().get("event_id"));
                    }
                    frozen.remove(ReviewInconclusiveContinuation.LINEAGE);
                    String id =
                            insertEvent(
                                    p,
                                    frozen,
                                    policy,
                                    dedup,
                                    manual ? "OPERATOR" : "GITHUB",
                                    manual ? "MANUAL_RERUN_QUEUED" : "QUEUED");
                    audit(p, manual ? "MANUAL_RERUN" : "ADMIT", id, Map.of("identity", dedup));
                    return view(p, id);
                });
    }

    /** The native control already holds the client and current repository consumer locks. */
    String insertContinuation(
            ApiAccess.Principal p,
            JsonNode snapshot,
            Map<String, Object> parent,
            JsonNode lineage) {
        var frozen = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.deepCopy();
        frozen.set(
                "review_configuration",
                parse((String) parent.get("snapshot_json")).path("review_configuration"));
        frozen.set(ReviewInconclusiveContinuation.LINEAGE, lineage);
        String dedup =
                ApiAccess.hash(
                        parent.get("repository")
                                + "\nreview-continuation:"
                                + parent.get("event_id")
                                + ":"
                                + frozen.path("head_sha").asText());
        return insertEvent(
                p,
                frozen,
                (String) parent.get("policy_hash"),
                dedup,
                "GITHUB",
                "INCONCLUSIVE_CONTINUATION_QUEUED");
    }

    private String insertEvent(
            ApiAccess.Principal p,
            JsonNode frozen,
            String policy,
            String dedup,
            String source,
            String diagnostic) {
        String repo = frozen.path("repository").asText();
        long number = frozen.path("number").asLong();
        String kind = frozen.path("kind").asText();
        boolean pr = "PR".equals(kind);
        String id = UUID.randomUUID().toString();
        long now = now();
        long createdAt =
                Math.max(
                        now,
                        db.queryForObject(
                                "SELECT COALESCE(MAX(created_at),0)+1 FROM"
                                        + " agent_review_event WHERE scope_key=? AND"
                                        + " repository=? AND item_number=?",
                                Long.class,
                                scope(p),
                                repo,
                                number));
        db.update(
                "INSERT INTO"
                    + " agent_review_event(event_id,scope_key,repository,item_number,kind,head_sha,base_sha,policy_hash,dedup_hash,event_key,source,snapshot_json,state,diagnostic,lease_until,lease_epoch,created_at,updated_at,protocol_version)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',?,0,0,?,?,2)",
                id,
                scope(p),
                repo,
                number,
                kind,
                pr ? sha(frozen.path("head_sha").asText()) : "",
                pr ? sha(frozen.path("base_sha").asText()) : "",
                policy,
                dedup,
                "java:" + id,
                source,
                encode(frozen),
                diagnostic,
                createdAt,
                now);
        return id;
    }

    private static ApiProblem preparationHeadAlreadyAdmitted() {
        return new ApiProblem(409, "REVIEW_PREPARATION_HEAD_ALREADY_ADMITTED");
    }

    private String issueFingerprint(JsonNode snapshot) {
        var copy = snapshot.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) copy)
                .remove(List.of("updated_at", "coverage"));
        return ApiAccess.hash(encode(copy));
    }

    String policy(Map<String, Object> c) {
        return ApiAccess.hash(
                encode(
                        List.of(
                                c.get("capability_id"),
                                c.get("capability_version"),
                                c.get("policy_hash"),
                                c.get("publication"),
                                c.get("resource_source"))));
    }

    /** Normalize only exact known outbound echoes; never settle or clear the delivery intent. */
    JsonNode normalize(ApiAccess.Principal p, JsonNode snapshot) {
        if (!snapshot.path("reviews").isArray()) return snapshot;
        var intents =
                rows(
                        "SELECT * FROM agent_review_delivery WHERE scope_key=? AND repository=? AND"
                                + " item_number=?",
                        scope(p),
                        repository(snapshot.path("repository").asText()),
                        snapshot.path("number").asLong());
        var normalized = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.deepCopy();
        var kept = json.createArrayNode();
        for (var review : snapshot.path("reviews"))
            if (intents.stream()
                    .noneMatch(
                            intent ->
                                    ReviewPublisher.matches(intent, review)
                                            && (!"PUBLISHED".equals(intent.get("state"))
                                                    || intent.get("review_id")
                                                                    instanceof Number reviewId
                                                            && reviewId.longValue()
                                                                    == review.path("id").asLong()
                                                            && Objects.equals(
                                                                    intent.get("url"),
                                                                    review.path("html_url")
                                                                            .asText()))))
                kept.add(review);
        normalized.set("reviews", kept);
        return normalized;
    }

    void noUncertain(String repo, long number) {
        // All actors, heads and actions block, including imported intents 630/631.
        if (!rows(
                        "SELECT delivery_id FROM agent_review_delivery WHERE repository=? AND"
                            + " item_number=? AND (state IN ('SUBMITTING','UNKNOWN') OR delivery_id"
                            + " IN (SELECT delivery_id FROM agent_review_delivery_hold))",
                        repo,
                        number)
                .isEmpty()) throw new ApiProblem(409, "REVIEW_DELIVERY_RECONCILIATION_REQUIRED");
    }

    void requireNoUncertainEffects(ApiAccess.Principal p, String repo, long number) {
        noUncertain(repo, number);
        if (!rows(
                        "SELECT e.event_id FROM agent_review_event e WHERE e.scope_key=? AND"
                            + " e.repository=? AND e.item_number=? AND e.kind='PR' AND"
                            + " (e.state='UNKNOWN' OR EXISTS (SELECT 1 FROM agent_review_execution"
                            + " x JOIN agent_api_task t ON t.task_id=x.task_id WHERE"
                            + " x.event_id=e.event_id AND (EXISTS (SELECT 1 FROM agent_tool_call c"
                            + " WHERE c.run_id=t.run_id AND (c.status='UNKNOWN' OR c.is_write=1 AND"
                            + " c.status IN ('STARTED','SUBMITTING'))) OR EXISTS (SELECT 1 FROM"
                            + " agent_run_recovery_decision d WHERE d.run_id=t.run_id AND"
                            + " (d.action='RECONCILE' OR d.category='UNKNOWN_EXTERNAL_EFFECT')))))"
                            + " LIMIT 1",
                        ReviewStore.scope(p),
                        repo,
                        number)
                .isEmpty()) throw new ApiProblem(409, "REVIEW_DELIVERY_RECONCILIATION_REQUIRED");
    }

    void requireUnpaused(ApiAccess.Principal p, String id) {
        if (!rows(
                        "SELECT event_id FROM agent_review_runtime_policy WHERE"
                                + " event_id=? AND scope_key=? AND paused=TRUE",
                        id,
                        scope(p))
                .isEmpty()) throw new ApiProblem(409, "REVIEW_OPERATOR_PAUSED");
    }

    boolean terminalReady(ApiAccess.Principal p, Map<String, Object> event, long floor) {
        if (!"RUNNING".equals(event.get("state"))
                || event.get("import_id") != null
                || event.get("task_id") == null
                || event.get("work_id") == null
                || event.get("input_id") == null
                || event.get("attempt_id") == null
                || ((Number) event.get("created_at")).longValue() <= floor) return false;
        return rows(
                                "SELECT t.task_id FROM agent_api_task t JOIN agent_run r ON"
                                    + " r.run_id=t.run_id AND r.session_id=t.session_id JOIN"
                                    + " agent_api_session_scope b ON b.session_id=t.session_id AND"
                                    + " b.client_id=t.client_id JOIN agent_review_execution x ON"
                                    + " x.task_id=t.task_id WHERE x.event_id=? AND x.attempt_id=?"
                                    + " AND x.input_id=? AND x.attempt_no=(SELECT MAX(y.attempt_no)"
                                    + " FROM agent_review_execution y WHERE y.event_id=x.event_id)"
                                    + " AND t.task_id=? AND t.client_id=? AND b.business_tenant=?"
                                    + " AND b.business_subject=? AND r.created_at>? AND r.status IN"
                                    + " ('COMPLETED','FAILED','CANCELLED') AND"
                                    + " (r.status<>'COMPLETED' OR t.result_status IN"
                                    + " ('VALIDATED','INVALID'))",
                                event.get("event_id"),
                                event.get("attempt_id"),
                                event.get("input_id"),
                                event.get("task_id"),
                                p.clientId(),
                                p.businessTenant(),
                                p.businessSubject(),
                                floor)
                        .size()
                == 1;
    }

    public Claim claim(ApiAccess.Principal p, String id, long milliseconds) {
        return claim(p, id, milliseconds, false, 0);
    }

    Claim claimTerminal(ApiAccess.Principal p, String id, long milliseconds, long floor) {
        return claim(p, id, milliseconds, true, floor);
    }

    private Claim claim(
            ApiAccess.Principal p, String id, long milliseconds, boolean terminalOnly, long floor) {
        if (milliseconds < 1000 || milliseconds > 90000)
            throw new ApiProblem(400, "INVALID_REVIEW_LEASE");
        return authorized(
                p,
                "reviews:write",
                () -> {
                    var event = owned(p, id);
                    long epoch = requireJava(p, (String) event.get("repository"));
                    event = owned(p, id);
                    requireUnpaused(p, id);
                    if (event.get("import_id") != null)
                        throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                    noUncertain(
                            (String) event.get("repository"),
                            ((Number) event.get("item_number")).longValue());
                    if ((terminalOnly
                                    && (!"RUNNING".equals(event.get("state"))
                                            || event.get("task_id") == null))
                            || !Set.of("PENDING", "DISPATCHING", "RUNNING", "UNKNOWN")
                                    .contains(event.get("state"))
                            || ((Number) event.get("lease_until")).longValue() > now())
                        throw new ApiProblem(409, "REVIEW_NOT_CLAIMABLE");
                    if (terminalOnly && !terminalReady(p, event, floor))
                        throw new ApiProblem(409, "REVIEW_TERMINAL_NOT_READY");
                    String token = UUID.randomUUID().toString();
                    long until = now() + milliseconds;
                    db.update(
                            "UPDATE agent_review_event SET"
                                    + " lease_hash=?,lease_until=?,lease_epoch=?,updated_at=? WHERE"
                                    + " event_id=?",
                            ApiAccess.hash(token),
                            until,
                            epoch,
                            now(),
                            id);
                    return new Claim(id, token, epoch, until);
                });
    }

    Map<String, Object> leased(ApiAccess.Principal p, Claim claim) {
        var e = owned(p, claim.eventId());
        long epoch = requireJava(p, (String) e.get("repository"));
        e = owned(p, claim.eventId());
        if (claim.epoch() != epoch
                || epoch != ((Number) e.get("lease_epoch")).longValue()
                || !ApiAccess.hash(claim.token()).equals(e.get("lease_hash"))
                || ((Number) e.get("lease_until")).longValue() <= now())
            throw new ApiProblem(409, "REVIEW_LEASE_LOST");
        return e;
    }

    public Claim heartbeat(ApiAccess.Principal p, Claim claim) {
        return authorized(
                p,
                "reviews:write",
                () -> {
                    leased(p, claim);
                    long until = now() + 90000;
                    db.update(
                            "UPDATE agent_review_event SET lease_until=? WHERE event_id=? AND"
                                    + " lease_hash=?",
                            until,
                            claim.eventId(),
                            ApiAccess.hash(claim.token()));
                    return new Claim(claim.eventId(), claim.token(), claim.epoch(), until);
                });
    }

    void release(String id) {
        db.update(
                "UPDATE agent_review_event SET lease_hash=NULL,lease_until=0,updated_at=? WHERE"
                        + " event_id=?",
                now(),
                id);
    }

    void audit(ApiAccess.Principal p, String action, String entity, Object detail) {
        auditSystem(scope(p), p.keyId(), action, entity, detail);
    }

    void auditSystem(String scopeKey, String actor, String action, String entity, Object detail) {
        db.update(
                "INSERT INTO agent_review_audit VALUES(?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                scopeKey,
                actor,
                action,
                entity,
                encode(detail),
                now());
    }
}
