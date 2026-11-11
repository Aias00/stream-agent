package org.streamagent.domain.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** Tenant-locked ACL, document mutation and sticky Session provenance for shared knowledge. */
@Service
public class SharedKnowledge {
    public static final int MAX_LIBRARIES = 16, MAX_CHUNKS = 1024;

    public record Library(
            String id,
            long revision,
            String name,
            boolean enabled,
            Set<String> readUsers,
            Set<String> readRoles,
            Set<String> allowedAgents,
            long updatedAt) {
        public Library {
            TenantGovernance.validateId(id);
            if (revision < 0
                    || revision == Long.MAX_VALUE
                    || updatedAt < 0
                    || name == null
                    || name.isBlank()
                    || name.length() > 256) throw new IllegalArgumentException("invalid library");
            readUsers = ids(readUsers, 100);
            readRoles = ids(readRoles, 64);
            allowedAgents = ids(allowedAgents, 64);
            if (allowedAgents.isEmpty())
                throw new IllegalArgumentException("explicit agents required");
            for (String agent : allowedAgents)
                if (!agent.matches("[A-Za-z0-9_-]{1,64}"))
                    throw new IllegalArgumentException("invalid agent");
        }

        private static Set<String> ids(Set<String> values, int max) {
            if (values == null || values.size() > max)
                throw new IllegalArgumentException("invalid library ACL");
            values.forEach(TenantGovernance::validateId);
            return Set.copyOf(values);
        }
    }

    public record Chunk(
            String library,
            String id,
            String document,
            String title,
            String source,
            String body,
            Map<String, Integer> terms,
            int count) {}

    public static final class Conflict extends RuntimeException {
        public Conflict() {
            super("knowledge library changed");
        }
    }

    public static final class Missing extends RuntimeException {
        public Missing() {
            super("knowledge library not found");
        }
    }

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final OrganizationAccess organizations;
    private final SessionSecurity security;
    private final AdminAudit audit;

    public SharedKnowledge(
            JdbcTemplate db,
            ObjectMapper json,
            DurableStore store,
            TenantGovernance governance,
            OrganizationAccess organizations,
            SessionSecurity security,
            AdminAudit audit) {
        this.db = db;
        this.json = json;
        this.store = store;
        this.governance = governance;
        this.organizations = organizations;
        this.security = security;
        this.audit = audit;
    }

    public List<Library> libraries(String tenant) {
        TenantGovernance.validateId(tenant);
        return db.query(
                "SELECT"
                    + " library_id,revision,name,enabled,read_users_json,read_roles_json,allowed_agents_json,updated_at"
                    + " FROM agent_knowledge_library WHERE tenant_id=? ORDER BY library_id LIMIT ?",
                (r, i) ->
                        new Library(
                                r.getString(1),
                                r.getLong(2),
                                r.getString(3),
                                r.getInt(4) != 0,
                                strings(r.getString(5)),
                                strings(r.getString(6)),
                                strings(r.getString(7)),
                                r.getLong(8)),
                tenant,
                MAX_LIBRARIES);
    }

    public Library library(String tenant, String id) {
        TenantGovernance.validateId(id);
        return libraries(tenant).stream()
                .filter(l -> l.id().equals(id))
                .findFirst()
                .orElseThrow(Missing::new);
    }

    private <T> T mutate(String tenant, Supplier<T> work) {
        if (!security.enabled()) throw SessionSecurity.denied();
        return governance.tenant(
                tenant,
                () -> {
                    var org = organizations.organization(tenant);
                    if (org.revision() == 0 || !org.managed() || !org.enabled())
                        throw SessionSecurity.denied();
                    return work.get();
                });
    }

    public Library update(String tenant, Library requested, String actor) {
        return mutate(
                tenant,
                () -> {
                    var all = libraries(tenant);
                    var old =
                            all.stream()
                                    .filter(l -> l.id().equals(requested.id()))
                                    .findFirst()
                                    .orElse(null);
                    if ((old == null ? 0 : old.revision()) != requested.revision())
                        throw new Conflict();
                    if (old == null && all.size() >= MAX_LIBRARIES)
                        throw new IllegalArgumentException("library limit reached");
                    for (String user : requested.readUsers())
                        if (organizations.member(tenant, user).revision() == 0)
                            throw new IllegalArgumentException("unknown library reader");
                    for (String role : requested.readRoles()) organizations.role(tenant, role);
                    long revision = requested.revision() + 1, at = store.now();
                    if (old == null)
                        db.update(
                                "INSERT INTO"
                                    + " agent_knowledge_library(tenant_id,library_id,revision,name,enabled,read_users_json,read_roles_json,allowed_agents_json,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?)",
                                tenant,
                                requested.id(),
                                revision,
                                requested.name(),
                                requested.enabled() ? 1 : 0,
                                store.json(requested.readUsers()),
                                store.json(requested.readRoles()),
                                store.json(requested.allowedAgents()),
                                at);
                    else
                        db.update(
                                "UPDATE agent_knowledge_library SET"
                                    + " revision=?,name=?,enabled=?,read_users_json=?,read_roles_json=?,allowed_agents_json=?,updated_at=?"
                                    + " WHERE tenant_id=? AND library_id=?",
                                revision,
                                requested.name(),
                                requested.enabled() ? 1 : 0,
                                store.json(requested.readUsers()),
                                store.json(requested.readRoles()),
                                store.json(requested.allowedAgents()),
                                at,
                                tenant,
                                requested.id());
                    changed(tenant, requested.id(), revision, actor, "knowledge_library_updated");
                    return library(tenant, requested.id());
                });
    }

    public Map<String, Object> ingest(
            String tenant,
            String id,
            long revision,
            String title,
            String source,
            String content,
            String actor) {
        if (title == null
                || title.isBlank()
                || title.length() > 256
                || source == null
                || source.length() > 512
                || content == null
                || content.isBlank()
                || content.codePointCount(0, content.length())
                        > KnowledgeService.MAX_DOCUMENT_CHARACTERS)
            throw new IllegalArgumentException("invalid document");
        return mutate(
                tenant,
                () -> {
                    var library = library(tenant, id);
                    if (library.revision() != revision) throw new Conflict();
                    String fingerprint =
                            org.streamagent.domain.context.TextTerms.hash(
                                    store.json(List.of(title, source, content)));
                    var existing =
                            db.query(
                                    "SELECT document_id,title,source,created_at FROM"
                                            + " agent_shared_document WHERE tenant_id=? AND"
                                            + " library_id=? AND fingerprint=?",
                                    (r, i) -> document(r),
                                    tenant,
                                    id,
                                    fingerprint);
                    if (!existing.isEmpty()) return existing.getFirst();
                    var bodies = KnowledgeService.split(content, 700, 80);
                    int documents =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_shared_document WHERE tenant_id=?"
                                            + " AND library_id=?",
                                    Integer.class,
                                    tenant,
                                    id);
                    int chunks =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_shared_chunk WHERE tenant_id=?",
                                    Integer.class,
                                    tenant);
                    if (documents >= KnowledgeService.MAX_DOCUMENTS
                            || chunks + bodies.size() > MAX_CHUNKS)
                        throw new IllegalArgumentException("shared knowledge quota exceeded");
                    String document = UUID.randomUUID().toString();
                    long at = store.now();
                    db.update(
                            "INSERT INTO"
                                + " agent_shared_document(tenant_id,library_id,document_id,fingerprint,title,source,created_at)"
                                + " VALUES(?,?,?,?,?,?,?)",
                            tenant,
                            id,
                            document,
                            fingerprint,
                            title,
                            source,
                            at);
                    var batch = new ArrayList<Object[]>();
                    int ordinal = 0;
                    for (String body : bodies) {
                        var terms = org.streamagent.domain.context.TextTerms.frequencies(body);
                        batch.add(
                                new Object[] {
                                    tenant,
                                    id,
                                    document,
                                    UUID.randomUUID().toString(),
                                    ordinal++,
                                    body,
                                    store.json(terms),
                                    terms.values().stream().mapToInt(Integer::intValue).sum()
                                });
                    }
                    db.batchUpdate(
                            "INSERT INTO"
                                + " agent_shared_chunk(tenant_id,library_id,document_id,chunk_id,ordinal,body,term_frequencies,token_count)"
                                + " VALUES(?,?,?,?,?,?,?,?)",
                            batch);
                    advance(tenant, id, revision);
                    changed(tenant, id, revision + 1, actor, "knowledge_document_added");
                    return Map.of(
                            "document_id",
                            document,
                            "title",
                            title,
                            "source",
                            source,
                            "created_at",
                            at);
                });
    }

    public List<Map<String, Object>> documents(String tenant, String id) {
        library(tenant, id);
        return db.query(
                "SELECT document_id,title,source,created_at FROM agent_shared_document WHERE"
                        + " tenant_id=? AND library_id=? ORDER BY created_at,document_id LIMIT ?",
                (r, i) -> document(r),
                tenant,
                id,
                KnowledgeService.MAX_DOCUMENTS);
    }

    private static Map<String, Object> document(java.sql.ResultSet row)
            throws java.sql.SQLException {
        return Map.of(
                "document_id",
                row.getString("document_id"),
                "title",
                row.getString("title"),
                "source",
                row.getString("source"),
                "created_at",
                row.getLong("created_at"));
    }

    public boolean deleteDocument(
            String tenant, String id, String document, long revision, String actor) {
        return mutate(
                tenant,
                () -> {
                    if (library(tenant, id).revision() != revision) throw new Conflict();
                    db.update(
                            "DELETE FROM agent_shared_chunk WHERE tenant_id=? AND library_id=? AND"
                                    + " document_id=?",
                            tenant,
                            id,
                            document);
                    boolean deleted =
                            db.update(
                                            "DELETE FROM agent_shared_document WHERE tenant_id=?"
                                                    + " AND library_id=? AND document_id=?",
                                            tenant,
                                            id,
                                            document)
                                    > 0;
                    if (deleted) {
                        advance(tenant, id, revision);
                        changed(tenant, id, revision + 1, actor, "knowledge_document_deleted");
                    }
                    return deleted;
                });
    }

    private void advance(String tenant, String id, long revision) {
        db.update(
                "UPDATE agent_knowledge_library SET revision=?,updated_at=? WHERE tenant_id=? AND"
                        + " library_id=?",
                revision + 1,
                store.now(),
                tenant,
                id);
    }

    private void changed(String tenant, String id, long revision, String actor, String action) {
        int fenced =
                AuthorizationFencing.affected(
                        db,
                        store,
                        "s.tenant_id=? AND s.session_id IN (SELECT session_id FROM"
                                + " agent_session_knowledge WHERE tenant_id=? AND library_id=?)",
                        new Object[] {tenant, tenant, id},
                        "shared_knowledge_changed");
        audit.record(
                actor,
                tenant,
                "",
                action,
                Map.of("library_id", id, "revision", revision, "fenced_sessions", fenced));
    }

    /**
     * Resolve current membership once per operation; never cache an authorization snapshot across
     * requests.
     */
    private Set<String> readableLibraries(SessionSecurity.Identity identity, String agent) {
        if (!identity.permissions().contains("knowledge:read")) return Set.of();
        var org = organizations.organization(identity.tenant());
        if (!org.managed() || !org.enabled()) return Set.of();
        var member = organizations.member(identity.tenant(), identity.user());
        if (!member.enabled()) return Set.of();
        var activeRoles = new HashSet<String>();
        for (var role : organizations.roles(identity.tenant()))
            if (role.enabled() && member.roleIds().contains(role.id())) activeRoles.add(role.id());
        var allowed = new HashSet<String>();
        for (var library : libraries(identity.tenant()))
            if (library.enabled()
                    && library.allowedAgents().contains(agent)
                    && (library.readUsers().contains(identity.user())
                            || !Collections.disjoint(activeRoles, library.readRoles())))
                allowed.add(library.id());
        return Set.copyOf(allowed);
    }

    /**
     * No recursive identity lookup: the caller supplies an already authenticated, capped identity.
     */
    public void requireDependencies(
            String session, SessionSecurity.Identity identity, String agent) {
        var used =
                db.queryForList(
                        "SELECT library_id FROM agent_session_knowledge WHERE session_id=? AND"
                                + " tenant_id=? ORDER BY library_id",
                        String.class,
                        session,
                        identity.tenant());
        if (used.isEmpty()) return;
        var allowed = readableLibraries(identity, agent);
        if (!allowed.containsAll(used)) throw SessionSecurity.denied();
    }

    /**
     * Ranking and recording exactly the selected shared sources happen under the same
     * tenant/Session locks.
     */
    public List<Retriever.Hit> retrieve(
            String session, Function<List<Chunk>, List<Retriever.Hit>> rank) {
        return retrieve(session, id -> true, rank);
    }

    public List<Retriever.Hit> retrieve(
            String session,
            java.util.function.Predicate<String> libraryAccess,
            Function<List<Chunk>, List<Retriever.Hit>> rank) {
        if (!security.enabled()) return rank.apply(List.of());
        return governance.session(
                session,
                () ->
                        store.sessionTransaction(
                                session,
                                () -> {
                                    var identity = security.identity(session);
                                    if (!identity.permissions().contains("knowledge:read"))
                                        return rank.apply(List.of());
                                    String agent =
                                            db.queryForObject(
                                                    "SELECT agent_id FROM agent_session WHERE"
                                                            + " session_id=?",
                                                    String.class,
                                                    session);
                                    var allowed =
                                            readableLibraries(identity, agent).stream()
                                                    .filter(libraryAccess)
                                                    .collect(java.util.stream.Collectors.toSet());
                                    if (allowed.isEmpty()) return rank.apply(List.of());
                                    var parameters = new ArrayList<Object>();
                                    parameters.add(identity.tenant());
                                    parameters.addAll(new TreeSet<>(allowed));
                                    parameters.add(MAX_CHUNKS);
                                    var chunks =
                                            db.query(
                                                    "SELECT"
                                                        + " c.library_id,c.chunk_id,c.document_id,d.title,d.source,c.body,c.term_frequencies,c.token_count"
                                                        + " FROM agent_shared_chunk c JOIN"
                                                        + " agent_shared_document d ON"
                                                        + " d.tenant_id=c.tenant_id AND"
                                                        + " d.library_id=c.library_id AND"
                                                        + " d.document_id=c.document_id WHERE"
                                                        + " c.tenant_id=? AND c.library_id IN ("
                                                            + String.join(
                                                                    ",",
                                                                    Collections.nCopies(
                                                                            allowed.size(), "?"))
                                                            + ") ORDER BY c.chunk_id LIMIT ?",
                                                    (r, i) -> {
                                                        try {
                                                            return new Chunk(
                                                                    r.getString(1),
                                                                    r.getString(2),
                                                                    r.getString(3),
                                                                    r.getString(4),
                                                                    r.getString(5),
                                                                    r.getString(6),
                                                                    json.readValue(
                                                                            r.getString(7),
                                                                            new TypeReference<
                                                                                    Map<
                                                                                            String,
                                                                                            Integer>>() {}),
                                                                    r.getInt(8));
                                                        } catch (Exception ex) {
                                                            throw new IllegalStateException(
                                                                    "invalid shared index", ex);
                                                        }
                                                    },
                                                    parameters.toArray());
                                    var hits = List.copyOf(rank.apply(chunks));
                                    var sources = new HashMap<String, String>();
                                    chunks.forEach(c -> sources.put(c.id(), c.library()));
                                    var selected = new TreeSet<String>();
                                    for (var hit : hits)
                                        if (sources.containsKey(hit.chunk_id()))
                                            selected.add(sources.get(hit.chunk_id()));
                                    for (String id : selected)
                                        if (db.queryForObject(
                                                        "SELECT COUNT(*) FROM"
                                                            + " agent_session_knowledge WHERE"
                                                            + " session_id=? AND tenant_id=? AND"
                                                            + " library_id=?",
                                                        Integer.class,
                                                        session,
                                                        identity.tenant(),
                                                        id)
                                                == 0)
                                            db.update(
                                                    "INSERT INTO"
                                                        + " agent_session_knowledge(session_id,tenant_id,library_id,first_used_at)"
                                                        + " VALUES(?,?,?,?)",
                                                    session,
                                                    identity.tenant(),
                                                    id,
                                                    store.now());
                                    return hits;
                                }));
    }

    private Set<String> strings(String body) {
        try {
            return json.readValue(body, new TypeReference<Set<String>>() {});
        } catch (Exception ex) {
            throw new IllegalStateException("invalid library ACL", ex);
        }
    }
}
