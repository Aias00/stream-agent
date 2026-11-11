package org.streamagent.domain.access;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/**
 * Application-owned, bounded text retrieval. A frozen policy never grants native user permissions.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationKnowledge {
    public static final int MAX_LIBRARIES = 16,
            MAX_PROFILE_VERSIONS = 256,
            MAX_PROFILE_LIBRARIES = 8;
    public static final int MAX_DOCUMENT_CHARACTERS = 64000, MAX_DOCUMENT_BYTES = 256 * 1024;
    public static final int MAX_DOCUMENTS = 512,
            MAX_LIBRARY_DOCUMENTS = 128,
            MAX_SCOPE_DOCUMENTS = 32;
    public static final int MAX_CHUNKS = 8192,
            MAX_SCOPE_CHUNKS = 1024,
            MAX_BYTES = 16 * 1024 * 1024,
            MAX_SCOPE_BYTES = 4 * 1024 * 1024;
    private static final long MAX_REVISION = 9007199254740991L;
    private static final Set<String> SCOPES = Set.of("APPLICATION", "TENANT", "SUBJECT");

    public record Ref(String clientId, String id, long revision) {
        public Ref {
            ApplicationKnowledge.clientId(clientId);
            ApplicationKnowledge.id(id);
            version(revision);
        }
    }

    public record Library(
            String id,
            long revision,
            String name,
            boolean enabled,
            String scope,
            Set<String> allowedAgents) {
        public Library {
            ApplicationKnowledge.id(id);
            if (revision < 0
                    || revision > MAX_REVISION
                    || name == null
                    || name.isBlank()
                    || name.length() > 200
                    || scope == null
                    || !SCOPES.contains(scope)
                    || allowedAgents == null
                    || allowedAgents.isEmpty()
                    || allowedAgents.size() > 64) throw invalid();
            unicode(name);
            allowedAgents = Set.copyOf(allowedAgents);
            allowedAgents.forEach(AgentConfiguration::validateId);
        }
    }

    public record Profile(
            String id,
            long revision,
            String clientId,
            List<String> libraries,
            String strategy,
            int topK,
            int maxCharacters,
            double minScore,
            double minCoverage,
            double relativeScore,
            int maxPerDocument) {
        public Profile {
            ApplicationKnowledge.id(id);
            version(revision);
            ApplicationKnowledge.clientId(clientId);
            if (libraries == null
                    || libraries.isEmpty()
                    || libraries.size() > MAX_PROFILE_LIBRARIES
                    || new HashSet<>(libraries).size() != libraries.size()
                    || !"bm25".equals(strategy)
                    || topK < 1
                    || topK > 10
                    || maxCharacters < 1
                    || maxCharacters > 8000
                    || !Double.isFinite(minScore)
                    || minScore < 0
                    || minScore > 1000000
                    || !Double.isFinite(minCoverage)
                    || minCoverage < 0
                    || minCoverage > 1
                    || !Double.isFinite(relativeScore)
                    || relativeScore < 0
                    || relativeScore > 1
                    || maxPerDocument < 1
                    || maxPerDocument > 10) throw invalid();
            libraries = List.copyOf(libraries);
            libraries.forEach(ApplicationKnowledge::id);
        }

        public Ref ref() {
            return new Ref(clientId, id, revision);
        }
    }

    public record DocumentInput(
            String title,
            String source,
            String text,
            String businessTenant,
            String businessSubject) {
        public DocumentInput {
            if (title == null
                    || title.isBlank()
                    || title.length() > 256
                    || source == null
                    || source.length() > 512
                    || text == null
                    || text.isBlank()
                    || businessTenant == null
                    || businessSubject == null) throw invalid();
            unicode(title);
            unicode(source);
            unicode(text);
            scopeLabel(businessTenant);
            scopeLabel(businessSubject);
            if (TextTerms.characters(text) > MAX_DOCUMENT_CHARACTERS
                    || text.getBytes(StandardCharsets.UTF_8).length > MAX_DOCUMENT_BYTES)
                throw new ApiProblem(413, "KNOWLEDGE_DOCUMENT_TOO_LARGE");
        }
    }

    public record Retrieval(List<Retriever.Hit> hits, Map<String, Object> provenance) {
        public Retrieval {
            hits = List.copyOf(hits);
            provenance = Map.copyOf(provenance);
        }
    }

    private record StoredProfile(Profile profile, boolean enabled) {}

    private record Candidate(
            String library,
            String id,
            String document,
            String title,
            String source,
            String body,
            Map<String, Integer> terms,
            int count,
            String index) {}

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final AdminAudit audit;

    public ApplicationKnowledge(
            JdbcTemplate db,
            ApiAccess access,
            DurableStore store,
            TenantGovernance governance,
            ObjectMapper json,
            AdminAudit audit) {
        this.db = db;
        this.access = access;
        this.store = store;
        this.governance = governance;
        this.json = json;
        this.audit = audit;
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_KNOWLEDGE_CONFIGURATION");
    }

    private static void id(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_-]{0,63}")) throw invalid();
    }

    private static void clientId(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,64}")) throw invalid();
    }

    private static void version(long value) {
        if (value < 1 || value > MAX_REVISION) throw invalid();
    }

    private static void scopeLabel(String value) {
        if (value == null
                || !value.isEmpty() && !value.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}"))
            throw invalid();
    }

    private static void unicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0) throw invalid();
            if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i)))
                    throw invalid();
            } else if (Character.isLowSurrogate(c)) throw invalid();
        }
    }

    private String canonical(String value) {
        clientId(value);
        return access.client(value).id();
    }

    private <T> T mutate(String client, Supplier<T> action) {
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    if (!access.lockedClient(client).id().equals(client)) throw invalid();
                    return action.get();
                });
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private Set<String> agents(String value) {
        try {
            return Set.copyOf(json.readValue(value, new TypeReference<Set<String>>() {}));
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid stored knowledge ACL", invalid);
        }
    }

    private Library library(String client, String name, boolean lock) {
        id(name);
        var rows =
                db.query(
                        "SELECT * FROM agent_api_knowledge_library WHERE client_id=? AND"
                                + " library_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (r, n) ->
                                new Library(
                                        r.getString("library_id"),
                                        r.getLong("revision"),
                                        r.getString("library_name"),
                                        r.getBoolean("enabled"),
                                        r.getString("scope_kind"),
                                        agents(r.getString("allowed_agents_json"))),
                        client,
                        name);
        if (rows.isEmpty()) throw new ApiProblem(404, "KNOWLEDGE_LIBRARY_NOT_FOUND");
        return rows.getFirst();
    }

    public List<Library> libraries(String clientId) {
        String client = canonical(clientId);
        return db.query(
                "SELECT * FROM agent_api_knowledge_library WHERE client_id=? ORDER BY library_id"
                        + " LIMIT ?",
                (r, n) ->
                        new Library(
                                r.getString("library_id"),
                                r.getLong("revision"),
                                r.getString("library_name"),
                                r.getBoolean("enabled"),
                                r.getString("scope_kind"),
                                agents(r.getString("allowed_agents_json"))),
                client,
                MAX_LIBRARIES);
    }

    public Library saveLibrary(String clientId, Library requested, String actor) {
        Objects.requireNonNull(requested);
        String client = canonical(clientId);
        return mutate(
                client,
                () -> {
                    var ids =
                            db.queryForList(
                                    "SELECT library_id FROM agent_api_knowledge_library WHERE"
                                            + " client_id=? ORDER BY library_id FOR UPDATE",
                                    String.class,
                                    client);
                    Library old =
                            ids.contains(requested.id())
                                    ? library(client, requested.id(), true)
                                    : null;
                    if ((old == null ? 0 : old.revision()) != requested.revision())
                        throw new ApiProblem(409, "KNOWLEDGE_REVISION_CONFLICT");
                    if (requested.revision() >= MAX_REVISION)
                        throw new ApiProblem(409, "KNOWLEDGE_REVISION_EXHAUSTED");
                    if (old != null && !old.scope().equals(requested.scope()))
                        throw new ApiProblem(409, "KNOWLEDGE_SCOPE_IMMUTABLE");
                    if (old == null && ids.size() >= MAX_LIBRARIES)
                        throw new ApiProblem(429, "KNOWLEDGE_STORAGE_LIMITED");
                    long revision = requested.revision() + 1, at = store.now();
                    if (old == null)
                        db.update(
                                "INSERT INTO"
                                    + " agent_api_knowledge_library(client_id,library_id,revision,library_name,enabled,scope_kind,allowed_agents_json,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                client,
                                requested.id(),
                                revision,
                                requested.name(),
                                requested.enabled(),
                                requested.scope(),
                                access.encode(requested.allowedAgents()),
                                at);
                    else
                        db.update(
                                "UPDATE agent_api_knowledge_library SET"
                                    + " revision=?,library_name=?,enabled=?,allowed_agents_json=?,updated_at=?"
                                    + " WHERE client_id=? AND library_id=?",
                                revision,
                                requested.name(),
                                requested.enabled(),
                                access.encode(requested.allowedAgents()),
                                at,
                                client,
                                requested.id());
                    int cancelled =
                            old != null
                                            && (old.enabled() && !requested.enabled()
                                                    || !requested
                                                            .allowedAgents()
                                                            .containsAll(old.allowedAgents()))
                                    ? cancel(client, requested.id(), null, null, null)
                                    : 0;
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "application_knowledge_saved",
                            Map.of(
                                    "library_id",
                                    requested.id(),
                                    "revision",
                                    revision,
                                    "cancelled_sessions",
                                    cancelled));
                    return library(client, requested.id(), false);
                });
    }

    private static void requirePartition(Library library, String tenant, String subject) {
        scopeLabel(tenant);
        scopeLabel(subject);
        boolean valid =
                switch (library.scope()) {
                    case "APPLICATION" -> tenant.isEmpty() && subject.isEmpty();
                    case "TENANT" -> !tenant.isEmpty() && subject.isEmpty();
                    case "SUBJECT" -> !tenant.isEmpty() && !subject.isEmpty();
                    default -> false;
                };
        if (!valid) throw new ApiProblem(400, "INVALID_KNOWLEDGE_SCOPE");
    }

    private void requireRevision(Library library, long expected) {
        if (library.revision() != expected)
            throw new ApiProblem(409, "KNOWLEDGE_REVISION_CONFLICT");
    }

    private long advance(String client, Library library) {
        if (library.revision() >= MAX_REVISION)
            throw new ApiProblem(409, "KNOWLEDGE_REVISION_EXHAUSTED");
        long revision = library.revision() + 1;
        db.update(
                "UPDATE agent_api_knowledge_library SET revision=?,updated_at=? WHERE client_id=?"
                        + " AND library_id=?",
                revision,
                store.now(),
                client,
                library.id());
        return revision;
    }

    private List<Map<String, Object>> documentRows(String client, boolean lock) {
        return db.queryForList(
                "SELECT document_id,library_id,tenant_hash,subject_hash,byte_count,deleted_at FROM"
                        + " agent_api_knowledge_document WHERE client_id=? ORDER BY document_id"
                        + (lock ? " FOR UPDATE" : ""),
                client);
    }

    private void quota(String client, Library library, DocumentInput value, int chunks) {
        var rows = documentRows(client, true);
        String tenant = ApiAccess.hash(value.businessTenant()),
                subject = ApiAccess.hash(value.businessSubject());
        var scope =
                rows.stream()
                        .filter(
                                row ->
                                        library.id().equals(row.get("library_id"))
                                                && tenant.equals(row.get("tenant_hash"))
                                                && subject.equals(row.get("subject_hash")))
                        .toList();
        long libraryCount =
                rows.stream().filter(row -> library.id().equals(row.get("library_id"))).count();
        int bytes = value.text().getBytes(StandardCharsets.UTF_8).length;
        long allBytes =
                rows.stream()
                        .filter(row -> number(row, "deleted_at") == 0)
                        .mapToLong(row -> number(row, "byte_count"))
                        .sum();
        long scopeBytes =
                scope.stream()
                        .filter(row -> number(row, "deleted_at") == 0)
                        .mapToLong(row -> number(row, "byte_count"))
                        .sum();
        if (rows.size() >= MAX_DOCUMENTS
                || libraryCount >= MAX_LIBRARY_DOCUMENTS
                || scope.size() >= MAX_SCOPE_DOCUMENTS
                || allBytes + bytes > MAX_BYTES
                || scopeBytes + bytes > MAX_SCOPE_BYTES)
            throw new ApiProblem(429, "KNOWLEDGE_STORAGE_LIMITED");
        var existing =
                db.queryForList(
                        "SELECT c.chunk_id,d.library_id,d.tenant_hash,d.subject_hash FROM"
                            + " agent_api_knowledge_chunk c JOIN agent_api_knowledge_document d ON"
                            + " d.document_id=c.document_id WHERE d.client_id=? FOR UPDATE",
                        client);
        long scoped =
                existing.stream()
                        .filter(
                                row ->
                                        library.id().equals(row.get("library_id"))
                                                && tenant.equals(row.get("tenant_hash"))
                                                && subject.equals(row.get("subject_hash")))
                        .count();
        if (existing.size() + chunks > MAX_CHUNKS || scoped + chunks > MAX_SCOPE_CHUNKS)
            throw new ApiProblem(429, "KNOWLEDGE_STORAGE_LIMITED");
    }

    private Map<String, Object> metadata(Map<String, Object> row, long revision) {
        var result = new LinkedHashMap<String, Object>();
        for (String key :
                List.of(
                        "document_id",
                        "library_id",
                        "business_tenant",
                        "business_subject",
                        "title",
                        "source",
                        "sha256",
                        "index_version",
                        "created_at")) result.put(key, row.get(key));
        result.put("revision", 1L);
        result.put("library_revision", revision);
        result.put("characters", number(row, "character_count"));
        result.put("bytes", number(row, "byte_count"));
        result.put("deleted", number(row, "deleted_at") != 0);
        return Collections.unmodifiableMap(result);
    }

    private Map<String, Object> document(
            String client, String library, String document, boolean lock) {
        if (document == null || !document.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND");
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_knowledge_document WHERE client_id=? AND"
                                + " library_id=? AND document_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        client,
                        library,
                        document);
        if (rows.isEmpty()) throw new ApiProblem(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND");
        return rows.getFirst();
    }

    public Map<String, Object> ingest(
            String clientId,
            String libraryId,
            long expectedLibraryRevision,
            DocumentInput value,
            String actor) {
        Objects.requireNonNull(value);
        version(expectedLibraryRevision);
        String client = canonical(clientId);
        id(libraryId);
        var bodies = KnowledgeService.split(value.text(), 700, 80);
        var terms = bodies.stream().map(TextTerms::frequencies).toList();
        String hash = ApiAccess.hash(value.text());
        String fingerprint =
                ApiAccess.hash(access.encode(List.of(value.title(), value.source(), value.text())));
        return mutate(
                client,
                () -> {
                    var library = library(client, libraryId, true);
                    requirePartition(library, value.businessTenant(), value.businessSubject());
                    var previous =
                            db.queryForList(
                                    "SELECT * FROM agent_api_knowledge_document WHERE client_id=?"
                                        + " AND library_id=? AND tenant_hash=? AND subject_hash=?"
                                        + " AND fingerprint=? AND deleted_at=0 FOR UPDATE",
                                    client,
                                    libraryId,
                                    ApiAccess.hash(value.businessTenant()),
                                    ApiAccess.hash(value.businessSubject()),
                                    fingerprint);
                    if (!previous.isEmpty()) {
                        var row = previous.getFirst();
                        if (!value.businessTenant().equals(row.get("business_tenant"))
                                || !value.businessSubject().equals(row.get("business_subject")))
                            throw new IllegalStateException("knowledge scope hash collision");
                        return metadata(row, library.revision());
                    }
                    requireRevision(library, expectedLibraryRevision);
                    quota(client, library, value, bodies.size());
                    String document = UUID.randomUUID().toString();
                    long at = store.now();
                    String index = "application-bm25-v1:" + libraryId + ":700:80";
                    db.update(
                            "INSERT INTO"
                                + " agent_api_knowledge_document(document_id,client_id,library_id,business_tenant,business_subject,tenant_hash,subject_hash,title,source,sha256,fingerprint,body,character_count,byte_count,index_version,created_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            document,
                            client,
                            libraryId,
                            value.businessTenant(),
                            value.businessSubject(),
                            ApiAccess.hash(value.businessTenant()),
                            ApiAccess.hash(value.businessSubject()),
                            value.title(),
                            value.source(),
                            hash,
                            fingerprint,
                            value.text(),
                            TextTerms.characters(value.text()),
                            value.text().getBytes(StandardCharsets.UTF_8).length,
                            index,
                            at);
                    var batch = new ArrayList<Object[]>();
                    for (int i = 0; i < bodies.size(); i++) {
                        String body = bodies.get(i);
                        var frequencies = terms.get(i);
                        batch.add(
                                new Object[] {
                                    UUID.nameUUIDFromBytes(
                                                    (document + ":1:" + i)
                                                            .getBytes(StandardCharsets.UTF_8))
                                            .toString(),
                                    document,
                                    i,
                                    body,
                                    ApiAccess.hash(body),
                                    access.encode(frequencies),
                                    frequencies.values().stream().mapToInt(Integer::intValue).sum()
                                });
                    }
                    db.batchUpdate(
                            "INSERT INTO"
                                + " agent_api_knowledge_chunk(chunk_id,document_id,ordinal,body,sha256,term_frequencies,token_count)"
                                + " VALUES(?,?,?,?,?,?,?)",
                            batch);
                    long revision = advance(client, library);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "application_knowledge_ingested",
                            Map.of(
                                    "library_id",
                                    libraryId,
                                    "document_id",
                                    document,
                                    "sha256",
                                    hash,
                                    "revision",
                                    revision));
                    return metadata(document(client, libraryId, document, false), revision);
                });
    }

    public List<Map<String, Object>> documents(
            String clientId, String libraryId, String businessTenant, String businessSubject) {
        String client = canonical(clientId);
        var library = library(client, libraryId, false);
        requirePartition(library, businessTenant, businessSubject);
        return db
                .queryForList(
                        "SELECT * FROM agent_api_knowledge_document WHERE client_id=? AND"
                                + " library_id=? AND tenant_hash=? AND subject_hash=? ORDER BY"
                                + " created_at,document_id LIMIT ?",
                        client,
                        libraryId,
                        ApiAccess.hash(businessTenant),
                        ApiAccess.hash(businessSubject),
                        MAX_SCOPE_DOCUMENTS)
                .stream()
                .map(
                        row -> {
                            if (!businessTenant.equals(row.get("business_tenant"))
                                    || !businessSubject.equals(row.get("business_subject")))
                                throw new IllegalStateException("knowledge scope hash collision");
                            return metadata(row, library.revision());
                        })
                .toList();
    }

    public Map<String, Object> deleteDocument(
            String clientId,
            String libraryId,
            String documentId,
            long expectedLibraryRevision,
            String actor) {
        String client = canonical(clientId);
        return mutate(
                client,
                () -> {
                    var library = library(client, libraryId, true);
                    requireRevision(library, expectedLibraryRevision);
                    var row = document(client, libraryId, documentId, true);
                    long revision = library.revision();
                    if (number(row, "deleted_at") == 0) {
                        db.update(
                                "DELETE FROM agent_api_knowledge_chunk WHERE document_id=?",
                                documentId);
                        var deleted =
                                db.queryForList(
                                        "SELECT deleted_at FROM agent_api_knowledge_document WHERE"
                                            + " client_id=? AND library_id=? AND tenant_hash=? AND"
                                            + " subject_hash=? AND fingerprint=? FOR UPDATE",
                                        Long.class,
                                        client,
                                        libraryId,
                                        row.get("tenant_hash"),
                                        row.get("subject_hash"),
                                        row.get("fingerprint"));
                        long latest = deleted.stream().mapToLong(Long::longValue).max().orElse(0);
                        if (latest == Long.MAX_VALUE)
                            throw new IllegalStateException("knowledge deletion clock exhausted");
                        db.update(
                                "UPDATE agent_api_knowledge_document SET body=NULL,deleted_at=?"
                                        + " WHERE document_id=?",
                                Math.max(store.now(), latest + 1),
                                documentId);
                        revision = advance(client, library);
                        int cancelled =
                                cancel(
                                        client,
                                        libraryId,
                                        null,
                                        (String) row.get("business_tenant"),
                                        (String) row.get("business_subject"));
                        audit.record(
                                actor,
                                ApiAccess.tenant(client),
                                "",
                                "application_knowledge_deleted",
                                Map.of(
                                        "library_id",
                                        libraryId,
                                        "document_id",
                                        documentId,
                                        "revision",
                                        revision,
                                        "cancelled_sessions",
                                        cancelled));
                    }
                    return metadata(document(client, libraryId, documentId, false), revision);
                });
    }

    private StoredProfile stored(Ref ref, boolean lock) {
        var rows =
                db.query(
                        "SELECT definition_json,enabled FROM agent_api_retrieval_profile WHERE"
                                + " client_id=? AND profile_id=? AND revision=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (r, n) ->
                                new StoredProfile(
                                        access.decode(r.getString(1), Profile.class),
                                        r.getBoolean(2)),
                        ref.clientId(),
                        ref.id(),
                        ref.revision());
        if (rows.isEmpty()) throw new ApiProblem(404, "RETRIEVAL_PROFILE_NOT_FOUND");
        var result = rows.getFirst();
        if (!result.profile().ref().equals(ref))
            throw new ApiProblem(409, "RETRIEVAL_PROFILE_MISMATCH");
        return result;
    }

    public Profile publishProfile(Profile value, String actor) {
        Objects.requireNonNull(value);
        String client = canonical(value.clientId());
        if (!client.equals(value.clientId())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
        return mutate(
                client,
                () -> {
                    var rows =
                            db.queryForList(
                                    "SELECT profile_id,revision FROM agent_api_retrieval_profile"
                                            + " WHERE client_id=? FOR UPDATE",
                                    client);
                    if (rows.stream()
                            .anyMatch(
                                    row ->
                                            value.id().equals(row.get("profile_id"))
                                                    && value.revision() == number(row, "revision")))
                        throw new ApiProblem(409, "RETRIEVAL_PROFILE_VERSION_EXISTS");
                    if (rows.size() >= MAX_PROFILE_VERSIONS)
                        throw new ApiProblem(429, "KNOWLEDGE_STORAGE_LIMITED");
                    for (String name : new TreeSet<>(value.libraries()))
                        if (!library(client, name, true).enabled())
                            throw new ApiProblem(422, "KNOWLEDGE_LIBRARY_DISABLED");
                    db.update(
                            "INSERT INTO"
                                + " agent_api_retrieval_profile(client_id,profile_id,revision,definition_json,enabled,created_at)"
                                + " VALUES(?,?,?,?,TRUE,?)",
                            client,
                            value.id(),
                            value.revision(),
                            access.encode(value),
                            store.now());
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "retrieval_profile_published",
                            Map.of("profile_id", value.id(), "revision", value.revision()));
                    return value;
                });
    }

    public List<Map<String, Object>> profiles(String clientId) {
        String client = canonical(clientId);
        return db.query(
                "SELECT definition_json,enabled FROM agent_api_retrieval_profile WHERE client_id=?"
                        + " ORDER BY profile_id,revision LIMIT ?",
                (r, n) ->
                        Map.<String, Object>of(
                                "profile",
                                access.decode(r.getString(1), Profile.class),
                                "enabled",
                                r.getBoolean(2)),
                client,
                MAX_PROFILE_VERSIONS);
    }

    public Map<String, Object> setProfileEnabled(Ref ref, boolean enabled, String actor) {
        String client = canonical(ref.clientId());
        Ref canonical = new Ref(client, ref.id(), ref.revision());
        return mutate(
                client,
                () -> {
                    var old = stored(canonical, true);
                    int cancelled = 0;
                    if (old.enabled() != enabled) {
                        db.update(
                                "UPDATE agent_api_retrieval_profile SET enabled=? WHERE client_id=?"
                                        + " AND profile_id=? AND revision=?",
                                enabled,
                                client,
                                ref.id(),
                                ref.revision());
                        if (!enabled) cancelled = cancel(client, null, canonical, null, null);
                        audit.record(
                                actor,
                                ApiAccess.tenant(client),
                                "",
                                "retrieval_profile_state",
                                Map.of(
                                        "profile_id",
                                        ref.id(),
                                        "revision",
                                        ref.revision(),
                                        "enabled",
                                        enabled,
                                        "cancelled_sessions",
                                        cancelled));
                    }
                    return Map.of("profile", old.profile(), "enabled", enabled);
                });
    }

    public Profile freeze(Ref ref, String agentId) {
        Objects.requireNonNull(ref);
        String client = canonical(ref.clientId());
        if (!client.equals(ref.clientId())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
        return mutate(
                client,
                () -> {
                    var profile = stored(ref, true).profile();
                    requireActive(client, agentId, profile);
                    return profile;
                });
    }

    /**
     * Read-only: safe under an existing Worker session fence, with no recursive security lookup.
     */
    public void requireActive(String clientId, String agentId, Profile profile) {
        if (profile != null) activeLibraries(clientId, agentId, profile);
    }

    private List<Library> activeLibraries(String clientId, String agentId, Profile profile) {
        if (!clientId.equals(profile.clientId()))
            throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
        var client = access.client(clientId);
        if (!clientId.equals(client.id()) || !client.enabled())
            throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
        var live = stored(profile.ref(), false);
        if (!live.enabled()) throw new ApiProblem(403, "RETRIEVAL_PROFILE_DISABLED");
        if (!live.profile().equals(profile))
            throw new ApiProblem(409, "RETRIEVAL_PROFILE_MISMATCH");
        var libraries = new ArrayList<Library>();
        for (String name : profile.libraries()) {
            var library = library(clientId, name, false);
            if (!library.enabled() || !library.allowedAgents().contains(agentId))
                throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
            libraries.add(library);
        }
        return List.copyOf(libraries);
    }

    public void requireAuthorized(ApiAccess.Principal caller, String agentId, Profile profile) {
        if (profile == null) return;
        for (var library : activeLibraries(caller.clientId(), agentId, profile))
            if (!library.scope().equals("APPLICATION")
                    && (caller.businessTenant().isEmpty() || caller.businessSubject().isEmpty()))
                throw new ApiProblem(403, "KNOWLEDGE_BUSINESS_SCOPE_REQUIRED");
    }

    private ApiAccess.Principal sessionPrincipal(String session, String client) {
        var rows =
                db.queryForList(
                        "SELECT t.client_id,s.client_id AS"
                                + " scope_client,s.business_tenant,s.business_subject FROM"
                                + " agent_api_task t LEFT JOIN agent_api_session_scope s ON"
                                + " s.session_id=t.session_id WHERE t.session_id=?",
                        session);
        if (rows.size() != 1 || !client.equals(rows.getFirst().get("client_id")))
            throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
        var row = rows.getFirst();
        if (row.get("scope_client") != null && !client.equals(row.get("scope_client")))
            throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
        return new ApiAccess.Principal(
                client,
                "",
                Set.of(),
                (String) row.get("business_tenant"),
                (String) row.get("business_subject"));
    }

    public void requireSession(String session, String clientId, String agentId, Profile profile) {
        if (profile == null) return;
        requireAuthorized(sessionPrincipal(session, clientId), agentId, profile);
        var dependencies =
                db.queryForList(
                        "SELECT client_id,profile_id,profile_revision,library_id FROM"
                                + " agent_api_task_knowledge WHERE session_id=?",
                        session);
        var libraries = new HashSet<String>();
        for (var dependency : dependencies) {
            if (!clientId.equals(dependency.get("client_id"))
                    || !profile.id().equals(dependency.get("profile_id"))
                    || profile.revision() != number(dependency, "profile_revision")
                    || !libraries.add((String) dependency.get("library_id")))
                throw new ApiProblem(409, "RETRIEVAL_DEPENDENCY_MISMATCH");
        }
        if (!libraries.equals(new HashSet<>(profile.libraries())))
            throw new ApiProblem(409, "RETRIEVAL_DEPENDENCY_MISMATCH");
    }

    public void bindTask(
            ApiAccess.Principal caller,
            String taskId,
            String session,
            String agentId,
            Profile profile) {
        if (profile == null) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("knowledge binding requires admission transaction");
        requireAuthorized(caller, agentId, profile);
        var owner = sessionPrincipal(session, caller.clientId());
        if (!caller.businessTenant().equals(owner.businessTenant())
                || !caller.businessSubject().equals(owner.businessSubject()))
            throw new ApiProblem(403, "KNOWLEDGE_ACCESS_DENIED");
        var tasks =
                db.queryForList(
                        "SELECT definition_json FROM agent_api_task WHERE task_id=? AND"
                                + " session_id=? AND client_id=?",
                        String.class,
                        taskId,
                        session,
                        caller.clientId());
        if (tasks.size() != 1
                || !profile.equals(
                        access.decode(tasks.getFirst(), ApiAccess.Definition.class)
                                .retrievalProfile()))
            throw new ApiProblem(409, "RETRIEVAL_PROFILE_MISMATCH");
        for (String name : new TreeSet<>(profile.libraries()))
            db.update(
                    "INSERT INTO"
                        + " agent_api_task_knowledge(task_id,session_id,client_id,profile_id,profile_revision,library_id)"
                        + " VALUES(?,?,?,?,?,?)",
                    taskId,
                    session,
                    caller.clientId(),
                    profile.id(),
                    profile.revision(),
                    name);
    }

    private int cancel(String client, String library, Ref profile, String tenant, String subject) {
        var args = new ArrayList<Object>();
        args.add(client);
        String where =
                library == null ? "k.profile_id=? AND k.profile_revision=?" : "k.library_id=?";
        if (library == null) {
            args.add(profile.id());
            args.add(profile.revision());
        } else args.add(library);
        if (tenant != null && !tenant.isEmpty()) {
            where += " AND s.tenant_hash=?";
            args.add(ApiAccess.hash(tenant));
        }
        if (subject != null && !subject.isEmpty()) {
            where += " AND s.subject_hash=?";
            args.add(ApiAccess.hash(subject));
        }
        var sessions =
                db.queryForList(
                        "SELECT DISTINCT k.session_id FROM agent_api_task_knowledge k JOIN"
                                + " agent_run r ON r.session_id=k.session_id LEFT JOIN"
                                + " agent_api_session_scope s ON s.session_id=k.session_id WHERE"
                                + " k.client_id=? AND "
                                + where
                                + " AND r.status IN ('CREATED','RUNNING') ORDER BY k.session_id",
                        String.class,
                        args.toArray());
        for (String session : sessions)
            store.cancelForAuthorization(session, "application_knowledge_revoked");
        return sessions.size();
    }

    /** Present implementation performs only bounded local reads and deterministic scoring. */
    public boolean replaySafeBeforeModelAdmission() {
        return true;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    public Retrieval retrieveForRun(
            DurableStore.Run run, String query, boolean enabled, int topK, int characterBudget) {
        var rows =
                db.queryForList(
                        "SELECT client_id,definition_json FROM agent_api_task WHERE run_id=? AND"
                                + " session_id=?",
                        run.id(),
                        run.sessionId());
        if (rows.isEmpty()) return null;
        var definition =
                access.decode(
                        (String) rows.getFirst().get("definition_json"),
                        ApiAccess.Definition.class);
        var profile = definition.retrievalProfile();
        if (profile == null) return null;
        if (!enabled) throw new ApiProblem(503, "APPLICATION_RAG_DISABLED");
        if (query == null
                || query.isBlank()
                || TextTerms.characters(query) > 4000
                || topK < 1
                || topK > 10
                || characterBudget < 1
                || characterBudget > 8000) throw new ApiProblem(400, "INVALID_RETRIEVAL_REQUEST");
        String client = (String) rows.getFirst().get("client_id");
        return mutate(
                client,
                () ->
                        store.sessionTransaction(
                                run.sessionId(),
                                () -> {
                                    if (!store.active(run))
                                        throw new CancellationException(
                                                "knowledge retrieval execution fenced");
                                    var caller = sessionPrincipal(run.sessionId(), client);
                                    requireAuthorized(
                                            caller, definition.capability().agentId(), profile);
                                    var candidates = new ArrayList<Candidate>();
                                    var revisions = new LinkedHashMap<String, Long>();
                                    for (String name : profile.libraries()) {
                                        if (agentAcl != null
                                                && !agentAcl.allowsResource(
                                                        run.id(),
                                                        "knowledge:library:" + name,
                                                        "read")) continue;
                                        var library = library(client, name, false);
                                        revisions.put(name, library.revision());
                                        String tenant =
                                                library.scope().equals("APPLICATION")
                                                        ? ""
                                                        : caller.businessTenant();
                                        String subject =
                                                library.scope().equals("SUBJECT")
                                                        ? caller.businessSubject()
                                                        : "";
                                        candidates.addAll(
                                                db.query(
                                                        "SELECT"
                                                            + " c.chunk_id,c.document_id,c.body,c.sha256,c.term_frequencies,c.token_count,d.business_tenant,d.business_subject,d.title,d.source,d.index_version"
                                                            + " FROM agent_api_knowledge_chunk c"
                                                            + " JOIN agent_api_knowledge_document d"
                                                            + " ON d.document_id=c.document_id"
                                                            + " WHERE d.client_id=? AND"
                                                            + " d.library_id=? AND d.tenant_hash=?"
                                                            + " AND d.subject_hash=? AND"
                                                            + " d.deleted_at=0 ORDER BY c.chunk_id"
                                                            + " LIMIT ?",
                                                        (r, n) -> {
                                                            if (!tenant.equals(
                                                                            r.getString(
                                                                                    "business_tenant"))
                                                                    || !subject.equals(
                                                                            r.getString(
                                                                                    "business_subject")))
                                                                throw new IllegalStateException(
                                                                        "knowledge scope hash"
                                                                                + " collision");
                                                            String body = r.getString("body");
                                                            if (!ApiAccess.hash(body)
                                                                    .equals(r.getString("sha256")))
                                                                throw new IllegalStateException(
                                                                        "knowledge chunk integrity"
                                                                                + " mismatch");
                                                            try {
                                                                return new Candidate(
                                                                        name,
                                                                        r.getString("chunk_id"),
                                                                        r.getString("document_id"),
                                                                        r.getString("title"),
                                                                        r.getString("source"),
                                                                        body,
                                                                        json.readValue(
                                                                                r.getString(
                                                                                        "term_frequencies"),
                                                                                new TypeReference<
                                                                                        Map<
                                                                                                String,
                                                                                                Integer>>() {}),
                                                                        r.getInt("token_count"),
                                                                        r.getString(
                                                                                "index_version"));
                                                            } catch (java.io.IOException invalid) {
                                                                throw new IllegalStateException(
                                                                        "invalid stored knowledge"
                                                                                + " index",
                                                                        invalid);
                                                            }
                                                        },
                                                        client,
                                                        name,
                                                        ApiAccess.hash(tenant),
                                                        ApiAccess.hash(subject),
                                                        MAX_SCOPE_CHUNKS + 1));
                                    }
                                    if (candidates.size() > MAX_CHUNKS)
                                        throw new IllegalStateException(
                                                "knowledge candidate budget exceeded");
                                    int limit = Math.min(topK, profile.topK()),
                                            budget =
                                                    Math.min(
                                                            characterBudget,
                                                            profile.maxCharacters());
                                    var hits = rank(candidates, query, profile, limit, budget);
                                    var lookup = new HashMap<String, String>();
                                    candidates.forEach(c -> lookup.put(c.id(), c.library()));
                                    if (agentAcl != null) {
                                        var recheck = new HashMap<String, Boolean>();
                                        hits =
                                                hits.stream()
                                                        .filter(
                                                                hit ->
                                                                        recheck.computeIfAbsent(
                                                                                lookup.get(
                                                                                        hit
                                                                                                .chunk_id()),
                                                                                library ->
                                                                                        agentAcl
                                                                                                .allowsResource(
                                                                                                        run
                                                                                                                .id(),
                                                                                                        "knowledge:library:"
                                                                                                                + library,
                                                                                                        "read")))
                                                        .toList();
                                    }
                                    var sources = new LinkedHashMap<String, String>();
                                    hits.forEach(
                                            hit ->
                                                    sources.put(
                                                            hit.chunk_id(),
                                                            lookup.get(hit.chunk_id())));
                                    if (agentAcl != null)
                                        agentAcl.recordReads(
                                                run,
                                                "context",
                                                sources.values().stream()
                                                        .map(
                                                                library ->
                                                                        "knowledge:library:"
                                                                                + library)
                                                        .distinct()
                                                        .toList());
                                    return new Retrieval(
                                            hits,
                                            Map.of(
                                                    "profile",
                                                    profile.ref(),
                                                    "strategy",
                                                    profile.strategy(),
                                                    "top_k",
                                                    limit,
                                                    "max_characters",
                                                    budget,
                                                    "library_revisions",
                                                    Map.copyOf(revisions),
                                                    "chunk_libraries",
                                                    Map.copyOf(sources),
                                                    "min_score",
                                                    profile.minScore(),
                                                    "min_coverage",
                                                    profile.minCoverage(),
                                                    "relative_score",
                                                    profile.relativeScore(),
                                                    "max_per_document",
                                                    profile.maxPerDocument()));
                                }));
    }

    private static List<Retriever.Hit> rank(
            List<Candidate> candidates, String query, Profile profile, int topK, int budget) {
        var terms = TextTerms.frequencies(query).keySet();
        if (candidates.isEmpty() || terms.isEmpty()) return List.of();
        double average =
                Math.max(1, candidates.stream().mapToInt(Candidate::count).average().orElse(1));
        var df = new HashMap<String, Integer>();
        for (var candidate : candidates)
            for (String term : terms)
                if (candidate.terms().containsKey(term)) df.merge(term, 1, Integer::sum);
        var ranked = new ArrayList<Retriever.Hit>();
        for (var candidate : candidates) {
            double score = 0;
            for (String term : terms) {
                int frequency = candidate.terms().getOrDefault(term, 0);
                if (frequency == 0) continue;
                double idf =
                        Math.log(
                                1
                                        + (candidates.size() - df.get(term) + 0.5)
                                                / (df.get(term) + 0.5));
                score +=
                        idf
                                * frequency
                                * 2.2
                                / (frequency + 1.2 * (0.25 + 0.75 * candidate.count() / average));
            }
            double coverage =
                    terms.stream().filter(candidate.terms()::containsKey).count()
                            / (double) terms.size();
            if (score > 0 && score >= profile.minScore() && coverage >= profile.minCoverage())
                ranked.add(
                        new Retriever.Hit(
                                candidate.id(),
                                candidate.document(),
                                candidate.title(),
                                candidate.source(),
                                score,
                                candidate.body(),
                                1,
                                candidate.index()));
        }
        ranked.sort(
                Comparator.comparingDouble(Retriever.Hit::score)
                        .reversed()
                        .thenComparing(Retriever.Hit::chunk_id));
        var result = new ArrayList<Retriever.Hit>();
        var perDocument = new HashMap<String, Integer>();
        double floor = ranked.isEmpty() ? 0 : ranked.getFirst().score() * profile.relativeScore();
        int remaining = budget;
        for (var hit : ranked) {
            if (result.size() >= topK || remaining <= 0) break;
            if (hit.score() < floor
                    || perDocument.getOrDefault(hit.document_id(), 0) >= profile.maxPerDocument())
                continue;
            String text = TextTerms.truncate(hit.text(), remaining);
            remaining -= TextTerms.characters(text);
            perDocument.merge(hit.document_id(), 1, Integer::sum);
            result.add(
                    new Retriever.Hit(
                            hit.chunk_id(),
                            hit.document_id(),
                            hit.title(),
                            hit.source(),
                            hit.score(),
                            text,
                            1,
                            hit.index_version()));
        }
        return List.copyOf(result);
    }
}
