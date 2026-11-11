package org.streamagent.domain.conversation;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Explicit user facts, never migrated from Session memory or treated as live business state. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class UserMemories {
    public record Item(String key, String text, long version, long expires_at, boolean deleted) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectProvider<Conversations> conversations;
    private final ToolSettings tools;

    public UserMemories(
            JdbcTemplate db,
            DurableStore store,
            ObjectProvider<Conversations> conversations,
            ToolSettings tools) {
        this.db = db;
        this.store = store;
        this.conversations = conversations;
        this.tools = tools;
    }

    private String scope(Map<String, Object> row) {
        return ApiAccess.hash(
                row.get("client_id")
                        + "\n"
                        + row.get("business_tenant")
                        + "\n"
                        + row.get("business_subject"));
    }

    private void policy(Map<String, Object> row, boolean write) {
        var definition = conversations.getIfAvailable().forSession((String) row.get("session_id"));
        if (!definition.publication().features().userMemory()
                || !definition
                        .agent()
                        .allowedTools()
                        .contains(write ? "user_memory_put" : "user_memory_search"))
            throw new ApiProblem(403, "USER_MEMORY_DENIED");
        if (write
                && (!tools.enabled()
                        || !tools.allowWrites()
                        || !tools.allowed().contains("user_memory_put")))
            throw new ApiProblem(403, "USER_MEMORY_WRITE_DISABLED");
    }

    private List<Item> listScope(String scope) {
        return db.query(
                "SELECT memory_key,body,version,expires_at,deleted FROM"
                        + " agent_conversation_user_memory WHERE scope_hash=? AND deleted=FALSE AND"
                        + " expires_at>? ORDER BY updated_at DESC,memory_key LIMIT 128",
                (r, n) ->
                        new Item(
                                r.getString(1),
                                r.getString(2),
                                r.getLong(3),
                                r.getLong(4),
                                r.getBoolean(5)),
                scope,
                store.now());
    }

    public List<Item> list(ApiAccess.Principal caller, String id) {
        var c = conversations.getIfAvailable();
        return c.command(
                caller,
                "conversations:read",
                () -> {
                    var row = c.owned(caller, id);
                    policy(row, false);
                    return listScope(scope(row));
                });
    }

    public Item get(ApiAccess.Principal caller, String id, String key) {
        var c = conversations.getIfAvailable();
        return c.command(
                caller,
                "conversations:read",
                () -> {
                    var owner = c.owned(caller, id);
                    policy(owner, false);
                    var rows =
                            db.query(
                                    "SELECT memory_key,body,version,expires_at,deleted FROM"
                                        + " agent_conversation_user_memory WHERE scope_hash=? AND"
                                        + " memory_key=?",
                                    (r, n) ->
                                            new Item(
                                                    r.getString(1),
                                                    r.getString(2),
                                                    r.getLong(3),
                                                    r.getLong(4),
                                                    r.getBoolean(5)),
                                    scope(owner),
                                    key);
                    if (rows.isEmpty()) throw new ApiProblem(404, "USER_MEMORY_NOT_FOUND");
                    var value = rows.getFirst();
                    return value.deleted() || value.expires_at() <= store.now()
                            ? new Item(value.key(), null, value.version(), value.expires_at(), true)
                            : value;
                });
    }

    public Item put(
            ApiAccess.Principal caller,
            String id,
            String key,
            String text,
            long expected,
            long ttl) {
        var c = conversations.getIfAvailable();
        return c.command(
                caller,
                "conversations:write",
                () -> {
                    var row = c.owned(caller, id);
                    policy(row, true);
                    return mutate(row, key, text, expected, ttl, false);
                });
    }

    public Item delete(ApiAccess.Principal caller, String id, String key, long expected) {
        var c = conversations.getIfAvailable();
        return c.command(
                caller,
                "conversations:write",
                () -> {
                    var row = c.owned(caller, id);
                    policy(row, true);
                    return mutate(row, key, null, expected, 1, true);
                });
    }

    private Item mutate(
            Map<String, Object> row,
            String key,
            String text,
            long expected,
            long ttl,
            boolean delete) {
        return store.transaction(() -> mutateLocked(row, key, text, expected, ttl, delete));
    }

    private Item mutateLocked(
            Map<String, Object> row,
            String key,
            String text,
            long expected,
            long ttl,
            boolean delete) {
        if (key == null
                || !key.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")
                || !delete && (text == null || text.isBlank() || TextTerms.characters(text) > 4000)
                || expected < 0
                || expected >= 9007199254740991L
                || ttl < 1
                || ttl > 31536000) throw new ApiProblem(400, "INVALID_USER_MEMORY");
        if (!"OPEN".equals(row.get("status"))
                || ((Number) row.get("expires_at")).longValue() <= store.now())
            throw new ApiProblem(409, "CONVERSATION_CLOSED");
        String scope = scope(row);
        var gate =
                db.queryForList(
                        "SELECT business_subject FROM agent_api_business_subject WHERE client_id=?"
                                + " AND tenant_hash=? AND subject_hash=? FOR UPDATE",
                        String.class,
                        row.get("client_id"),
                        ApiAccess.hash((String) row.get("business_tenant")),
                        ApiAccess.hash((String) row.get("business_subject")));
        if (gate.size() != 1 || !gate.getFirst().equals(row.get("business_subject")))
            throw new ApiProblem(403, "BUSINESS_SCOPE_NOT_REGISTERED");
        // Locking reads observe current data even if this transaction established an older MySQL RR
        // snapshot.
        long at = store.now();
        var currentRows =
                db.queryForList(
                        "SELECT memory_key,deleted,expires_at FROM agent_conversation_user_memory"
                                + " WHERE scope_hash=? ORDER BY memory_key FOR UPDATE",
                        scope);
        long active =
                currentRows.stream()
                        .filter(
                                v ->
                                        !Boolean.TRUE.equals(v.get("deleted"))
                                                && ((Number) v.get("expires_at")).longValue() > at)
                        .count();
        var versions =
                db.queryForList(
                        "SELECT version,deleted,expires_at FROM agent_conversation_user_memory"
                                + " WHERE scope_hash=? AND memory_key=? FOR UPDATE",
                        scope,
                        key);
        long current =
                versions.isEmpty() ? 0 : ((Number) versions.getFirst().get("version")).longValue();
        if (current != expected) throw new ApiProblem(409, "USER_MEMORY_VERSION_CONFLICT");
        long expiry = at + ttl * 1000;
        if (versions.isEmpty()) {
            if (delete) throw new ApiProblem(404, "USER_MEMORY_NOT_FOUND");
            if (currentRows.size() >= 512 || active >= 128)
                throw new ApiProblem(429, "USER_MEMORY_LIMITED");
            db.update(
                    "INSERT INTO"
                        + " agent_conversation_user_memory(scope_hash,memory_key,body,version,expires_at,deleted,updated_at)"
                        + " VALUES(?,?,?,1,?,FALSE,?)",
                    scope,
                    key,
                    text,
                    expiry,
                    store.now());
        } else {
            long currentActive =
                    !Boolean.TRUE.equals(versions.getFirst().get("deleted"))
                                    && ((Number) versions.getFirst().get("expires_at")).longValue()
                                            > at
                            ? 1
                            : 0;
            if (!delete && active - currentActive >= 128)
                throw new ApiProblem(429, "USER_MEMORY_LIMITED");
            db.update(
                    "UPDATE agent_conversation_user_memory SET"
                            + " body=?,version=version+1,expires_at=?,deleted=?,updated_at=? WHERE"
                            + " scope_hash=? AND memory_key=?",
                    text,
                    expiry,
                    delete,
                    store.now(),
                    scope,
                    key);
        }
        return new Item(key, text, current + 1, expiry, delete);
    }

    /**
     * Context uses only the authoritative persisted conversation owner; no model-provided scope.
     */
    public List<MemoryService.Memory> forSession(
            String session, String query, int limit, int characters) {
        var rows = db.queryForList("SELECT * FROM agent_conversation WHERE session_id=?", session);
        if (rows.isEmpty()) return List.of();
        var row = rows.getFirst();
        var definition = conversations.getIfAvailable().forSession(session);
        if (!definition.publication().features().userMemory()
                || !definition.agent().allowedTools().contains("user_memory_search"))
            return List.of();
        var terms = TextTerms.frequencies(query).keySet();
        var items = new ArrayList<>(listScope(scope(row)));
        items.sort(
                Comparator.<Item>comparingLong(
                                m ->
                                        -terms.stream()
                                                .filter(
                                                        TextTerms.frequencies(m.text())
                                                                ::containsKey)
                                                .count())
                        .thenComparing(Item::key));
        var result = new ArrayList<MemoryService.Memory>();
        int remaining = characters;
        for (var item : items) {
            if (result.size() >= limit || remaining <= 0) break;
            String text = TextTerms.truncate(item.text(), remaining);
            remaining -= TextTerms.characters(text);
            result.add(
                    new MemoryService.Memory(
                            "user:" + scope(row) + ":" + item.key(),
                            item.key(),
                            text,
                            0.5,
                            item.version(),
                            item.expires_at(),
                            0));
        }
        return result;
    }

    public Item putForSession(String session, String key, String text, long expected, long ttl) {
        var rows = db.queryForList("SELECT * FROM agent_conversation WHERE session_id=?", session);
        if (rows.isEmpty()) throw new ApiProblem(403, "USER_MEMORY_DENIED");
        policy(rows.getFirst(), true);
        return mutate(rows.getFirst(), key, text, expected, ttl, false);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void prune() {
        // One row per transaction avoids inversions with the bounded, ordered scope lock above.
        for (var row :
                db.queryForList(
                        "SELECT scope_hash,memory_key FROM agent_conversation_user_memory WHERE"
                                + " deleted=FALSE AND expires_at<=? ORDER BY"
                                + " expires_at,scope_hash,memory_key LIMIT 256",
                        store.now()))
            store.transaction(
                    () -> {
                        db.update(
                                "UPDATE agent_conversation_user_memory SET"
                                    + " body=NULL,deleted=TRUE,version=version+1,updated_at=? WHERE"
                                    + " scope_hash=? AND memory_key=? AND deleted=FALSE AND"
                                    + " expires_at<=?",
                                store.now(),
                                row.get("scope_hash"),
                                row.get("memory_key"),
                                store.now());
                        return null;
                    });
    }
}
