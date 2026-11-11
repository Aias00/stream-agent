package org.streamagent.domain.context;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

@Service
public class MemoryService {
    public record Memory(
            String memory_id,
            String key,
            String text,
            double importance,
            long version,
            long expires_at,
            long updated_at) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.conversation.UserMemories>
            userMemories;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    private final JdbcTemplate db;
    private final DurableStore store;
    private final DeploymentSettings deployment;

    public MemoryService(JdbcTemplate db, DurableStore store, DeploymentSettings deployment) {
        this.db = db;
        this.store = store;
        this.deployment = deployment;
    }

    public Memory put(String session, String key, String text, Double importance, Long ttlSeconds) {
        double weight = importance == null ? 0.5 : importance;
        long ttl = ttlSeconds == null ? 0 : ttlSeconds;
        if (key == null
                || !key.matches("[A-Za-z0-9_.-]{1,80}")
                || text == null
                || text.isBlank()
                || TextTerms.characters(text) > 4000
                || !Double.isFinite(weight)
                || weight < 0
                || weight > 1
                || ttl < 0
                || ttl > 31536000) throw new IllegalArgumentException("invalid memory");
        return store.sessionTransaction(
                session,
                () -> {
                    long at = store.now();
                    db.update(
                            "DELETE FROM agent_memory WHERE session_id=? AND expires_at>0 AND"
                                    + " expires_at<=?",
                            session,
                            at);
                    var existing =
                            db.queryForList(
                                    "SELECT memory_id FROM agent_memory WHERE session_id=? AND"
                                            + " memory_key=?",
                                    session,
                                    key);
                    if (existing.isEmpty()) {
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_memory WHERE session_id=?",
                                        Integer.class,
                                        session)
                                >= 128) throw new IllegalArgumentException("memory quota exceeded");
                        db.update(
                                "INSERT INTO"
                                    + " agent_memory(memory_id,session_id,memory_key,body,importance,expires_at,created_at,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                UUID.randomUUID().toString(),
                                session,
                                key,
                                text,
                                weight,
                                ttl == 0 ? 0 : at + ttl * 1000,
                                at,
                                at);
                    } else
                        db.update(
                                "UPDATE agent_memory SET"
                                    + " body=?,importance=?,expires_at=?,version=version+1,updated_at=?"
                                    + " WHERE session_id=? AND memory_key=?",
                                text,
                                weight,
                                ttl == 0 ? 0 : at + ttl * 1000,
                                at,
                                session,
                                key);
                    return db.query(
                                    "SELECT"
                                        + " memory_id,memory_key,body,importance,version,expires_at,updated_at"
                                        + " FROM agent_memory WHERE session_id=? AND memory_key=?",
                                    (r, i) ->
                                            new Memory(
                                                    r.getString(1),
                                                    r.getString(2),
                                                    r.getString(3),
                                                    r.getDouble(4),
                                                    r.getLong(5),
                                                    r.getLong(6),
                                                    r.getLong(7)),
                                    session,
                                    key)
                            .getFirst();
                });
    }

    public List<Memory> list(String session) {
        return db.query(
                "SELECT memory_id,memory_key,body,importance,version,expires_at,updated_at FROM"
                    + " agent_memory WHERE session_id=? AND (expires_at=0 OR expires_at>?) ORDER BY"
                    + " updated_at DESC,memory_id LIMIT 128",
                (r, i) ->
                        new Memory(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getDouble(4),
                                r.getLong(5),
                                r.getLong(6),
                                r.getLong(7)),
                session,
                store.now());
    }

    public boolean delete(String session, String key) {
        return store.sessionTransaction(
                session,
                () ->
                        db.update(
                                        "DELETE FROM agent_memory WHERE session_id=? AND"
                                                + " memory_key=?",
                                        session,
                                        key)
                                > 0);
    }

    public List<Memory> retrieve(String session, String query, int topK, int characterBudget) {
        return retrieve(session, query, topK, characterBudget, true, true);
    }

    public List<Memory> retrieveForRun(
            DurableStore.Run run, String query, int topK, int characterBudget) {
        return retrieveForOwner(run, "context", query, topK, characterBudget);
    }

    public List<Memory> retrieveForTool(
            DurableStore.Run run, String call, String query, int topK, int characterBudget) {
        return retrieveForOwner(run, call, query, topK, characterBudget);
    }

    private List<Memory> retrieveForOwner(
            DurableStore.Run run, String owner, String query, int topK, int characterBudget) {
        if (agentAcl == null) return retrieve(run.sessionId(), query, topK, characterBudget);
        var result =
                retrieve(
                        run.sessionId(),
                        query,
                        topK,
                        characterBudget,
                        agentAcl.allowsResource(run.id(), "memory:session:self", "read"),
                        agentAcl.allowsResource(run.id(), "memory:user:self", "read"));
        boolean local = agentAcl.allowsResource(run.id(), "memory:session:self", "read"),
                user = agentAcl.allowsResource(run.id(), "memory:user:self", "read");
        var visible =
                result.stream()
                        .filter(m -> m.memory_id().startsWith("user:") ? user : local)
                        .toList();
        agentAcl.recordReads(
                run,
                owner,
                visible.stream()
                        .map(
                                m ->
                                        m.memory_id().startsWith("user:")
                                                ? "memory:user:self"
                                                : "memory:session:self")
                        .distinct()
                        .toList());
        return visible;
    }

    private List<Memory> retrieve(
            String session,
            String query,
            int topK,
            int characterBudget,
            boolean local,
            boolean user) {
        if (query == null
                || TextTerms.characters(query) > 4000
                || topK < 1
                || topK > 16
                || characterBudget < 1
                || characterBudget > 4000)
            throw new IllegalArgumentException("invalid memory retrieval");
        var terms = TextTerms.frequencies(query).keySet();
        var ranked = new ArrayList<>(local ? list(session) : List.<Memory>of());
        var shared = userMemories == null ? null : userMemories.getIfAvailable();
        if (shared != null && user)
            ranked.addAll(shared.forSession(session, query, topK, characterBudget));
        java.util.function.ToDoubleFunction<Memory> score =
                memory -> {
                    var found = TextTerms.frequencies(memory.text());
                    double relevance =
                            terms.stream().filter(found::containsKey).count()
                                    / (double) Math.max(1, terms.size());
                    return relevance + memory.importance() * 0.25;
                };
        ranked.sort(
                Comparator.comparingDouble(score)
                        .reversed()
                        .thenComparing(Comparator.comparingLong(Memory::updated_at).reversed())
                        .thenComparing(Memory::memory_id));
        var result = new ArrayList<Memory>();
        int remaining = characterBudget;
        for (var memory : ranked) {
            if (result.size() >= topK || remaining <= 0) break;
            String text = TextTerms.truncate(memory.text(), remaining);
            remaining -= TextTerms.characters(text);
            result.add(
                    new Memory(
                            memory.memory_id(),
                            memory.key(),
                            text,
                            memory.importance(),
                            memory.version(),
                            memory.expires_at(),
                            memory.updated_at()));
        }
        return List.copyOf(result);
    }

    @Scheduled(fixedDelay = 60000)
    public void pruneExpired() {
        if (deployment.enabled("worker"))
            db.update("DELETE FROM agent_memory WHERE expires_at>0 AND expires_at<=?", store.now());
    }
}
