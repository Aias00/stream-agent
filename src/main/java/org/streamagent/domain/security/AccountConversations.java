package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Native account history; application Task/Conversation resources keep their own contracts. */
@Service
public final class AccountConversations {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.admin.AdminAudit audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TenantGovernance governance;

    private final JdbcTemplate db;
    private final DurableStore store;
    private final SessionSecurity security;

    public AccountConversations(JdbcTemplate db, DurableStore store, SessionSecurity security) {
        this.db = db;
        this.store = store;
        this.security = security;
    }

    private Map<String, Object> owner(String id, SessionSecurity.Identity caller) {
        var rows =
                db.queryForList(
                        "SELECT session_id,agent_id,created_at,connection_epoch,server_seq FROM"
                            + " agent_session WHERE session_id=? AND tenant_id=? AND user_id=? AND"
                            + " execution_kind='CHAT' AND identity_expires_at>=0",
                        id,
                        caller.tenant(),
                        caller.user());
        if (rows.isEmpty()
                || !security.allowsAgent(caller, (String) rows.getFirst().get("agent_id")))
            throw SessionSecurity.denied();
        security.requireCaller(id, caller, "runs:read", true);
        return rows.getFirst();
    }

    public Map<String, Object> list(String bearer, int limit, String cursor) {
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("invalid history page size");
        var caller = security.accountIdentity(bearer);
        long before = Long.MAX_VALUE;
        String beforeId = "~";
        if (cursor != null && !cursor.isEmpty())
            try {
                if (cursor.length() > 128) throw new IllegalArgumentException();
                String[] value =
                        new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                                .split(":", 2);
                before = Long.parseLong(value[0]);
                beforeId = value[1];
                if (before < 0 || !beforeId.matches("[a-f0-9-]{36}"))
                    throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("invalid history cursor");
            }
        var rows =
                db.queryForList(
                        "SELECT s.session_id,s.agent_id,s.created_at,COALESCE(m.title,'') AS"
                            + " title,COALESCE(m.updated_at,s.created_at) AS title_updated_at FROM"
                            + " agent_session s LEFT JOIN agent_conversation_metadata m ON"
                            + " m.session_id=s.session_id WHERE s.tenant_id=? AND s.user_id=? AND"
                            + " s.execution_kind='CHAT' AND s.identity_expires_at>=0 AND"
                            + " (m.session_id IS NOT NULL OR EXISTS (SELECT 1 FROM agent_run"
                            + " active_history WHERE active_history.session_id=s.session_id)) AND"
                            + " (s.created_at<? OR (s.created_at=? AND s.session_id<?)) ORDER BY"
                            + " s.created_at DESC,s.session_id DESC LIMIT ?",
                        caller.tenant(),
                        caller.user(),
                        before,
                        before,
                        beforeId,
                        limit + 1);
        boolean more = rows.size() > limit;
        var page = rows.subList(0, Math.min(limit, rows.size()));
        var items = new ArrayList<Map<String, Object>>();
        for (var row : page) {
            try {
                owner((String) row.get("session_id"), caller);
            } catch (DurableStore.ProtocolException denied) {
                continue;
            }
            items.add(summary(row));
        }
        String next = "";
        if (more && !page.isEmpty()) {
            var last = page.getLast();
            next =
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(
                                    (last.get("created_at") + ":" + last.get("session_id"))
                                            .getBytes(StandardCharsets.UTF_8));
        }
        return Map.of("items", items, "next_cursor", next);
    }

    private Map<String, Object> summary(Map<String, Object> session) {
        String id = (String) session.get("session_id");
        var runs =
                db.queryForList(
                        "SELECT run_id,status,input_text,created_at,updated_at FROM agent_run WHERE"
                                + " session_id=? ORDER BY created_at DESC,run_id DESC LIMIT 1",
                        id);
        String title = (String) session.getOrDefault("title", "");
        if (title.isBlank()) {
            var first =
                    db.queryForList(
                            "SELECT input_text FROM agent_run WHERE session_id=? ORDER BY"
                                    + " created_at,run_id LIMIT 1",
                            String.class,
                            id);
            title = first.isEmpty() ? "新对话" : shorten(first.getFirst(), 80);
            if (title.isBlank()) title = "新对话";
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("id", id);
        result.put("agent_id", session.get("agent_id"));
        result.put("title", title);
        result.put("custom_title", !((String) session.getOrDefault("title", "")).isBlank());
        result.put("created_at", session.get("created_at"));
        long updated =
                ((Number) session.getOrDefault("title_updated_at", session.get("created_at")))
                        .longValue();
        if (!runs.isEmpty())
            updated = Math.max(updated, ((Number) runs.getFirst().get("updated_at")).longValue());
        result.put("updated_at", updated);
        result.put(
                "run_count",
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE session_id=?", Long.class, id));
        result.put("status", runs.isEmpty() ? "EMPTY" : runs.getFirst().get("status"));
        result.put(
                "preview",
                runs.isEmpty() ? "" : shorten((String) runs.getFirst().get("input_text"), 120));
        result.put("pending_count", 0);
        return result;
    }

    private static String shorten(String value, int limit) {
        String clean = value.replaceAll("[\\p{Cntrl}\\s]+", " ").strip();
        return clean.codePoints()
                .limit(limit)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    public Map<String, Object> history(String bearer, String id, long before, int limit) {
        if (limit < 1 || limit > 50 || before < 1)
            throw new IllegalArgumentException("invalid message page");
        var caller = security.accountIdentity(bearer);
        return store.sessionTransaction(
                id,
                () -> {
                    var session = owner(id, caller);
                    var result = historyPage(id, before, limit);
                    result.put("connection_epoch", session.get("connection_epoch"));
                    result.put("server_seq", session.get("server_seq"));
                    return result;
                });
    }

    private LinkedHashMap<String, Object> historyPage(String id, long before, int limit) {
        var rows =
                db.queryForList(
                        "SELECT"
                            + " r.run_id,r.status,r.input_text,r.output_text,r.output_seq,c.client_seq,COALESCE(i.channel_id,'')"
                            + " AS source_channel,COALESCE(i.device_id,'') AS source_device FROM"
                            + " agent_run r JOIN agent_command c ON c.command_id=r.command_id LEFT"
                            + " JOIN agent_conversation_channel_input i ON"
                            + " i.command_id=r.command_id WHERE r.session_id=? AND c.client_seq<?"
                            + " ORDER BY c.client_seq DESC LIMIT ?",
                        id,
                        before,
                        limit + 1);
        boolean more = rows.size() > limit;
        var page = new ArrayList<>(rows.subList(0, Math.min(limit, rows.size())));
        long next = more ? ((Number) page.getLast().get("client_seq")).longValue() : 0;
        Collections.reverse(page);
        var result = new LinkedHashMap<String, Object>();
        result.put(
                "runs",
                page.stream()
                        .map(
                                row ->
                                        Map.of(
                                                "run_id",
                                                row.get("run_id"),
                                                "status",
                                                row.get("status"),
                                                "input_text",
                                                row.get("input_text"),
                                                "output_text",
                                                row.get("output_text"),
                                                "output_seq",
                                                row.get("output_seq"),
                                                "client_seq",
                                                row.get("client_seq"),
                                                "source_channel",
                                                row.get("source_channel"),
                                                "source_device",
                                                row.get("source_device")))
                        .toList());
        result.put("next_before", next);
        return result;
    }

    /**
     * Caller chooses a fresh secret; retrying the same request cannot lose a server-generated
     * response secret.
     */
    public Map<String, Object> restore(
            String bearer, String id, String stream, String token, long expectedEpoch) {
        if (stream == null
                || !stream.matches("[A-Za-z0-9_-]{1,64}")
                || token == null
                || !token.matches("[A-Za-z0-9_-]{48,128}")
                || expectedEpoch < 0) throw new IllegalArgumentException("invalid restore request");
        var caller = security.accountIdentity(bearer);
        return store.sessionTransaction(
                id,
                () -> {
                    var session = owner(id, caller);
                    security.requireCaller(id, caller, "runs:execute", true);
                    boolean replay = false;
                    try {
                        store.authenticateOwnerCapability(id, token, stream);
                        replay = true;
                    } catch (DurableStore.ProtocolException ignored) {
                    }
                    if (!replay) {
                        if (((Number) session.get("connection_epoch")).longValue() != expectedEpoch)
                            throw new RestoreConflict();
                        db.update(
                                "UPDATE agent_session SET token_hash=?,client_stream_id=? WHERE"
                                        + " session_id=?",
                                org.streamagent.domain.context.TextTerms.hash(token),
                                stream,
                                id);
                        store.refreshIdentity(id, token, stream, caller);
                        if (audit != null)
                            audit.record(
                                    "user:" + caller.user(),
                                    caller.tenant(),
                                    caller.user(),
                                    "conversation_restored",
                                    Map.of(
                                            "session_id",
                                            id,
                                            "previous_connection_epoch",
                                            expectedEpoch,
                                            "login_session_id",
                                            caller.loginSession() == null
                                                    ? ""
                                                    : caller.loginSession()));
                    }
                    var result = historyPage(id, Long.MAX_VALUE, 20);
                    var snapshot = store.snapshot(id);
                    result.put("server_seq", snapshot.get("server_seq"));
                    result.put("expected_client_seq", snapshot.get("expected_client_seq"));
                    result.put("agent_id", session.get("agent_id"));
                    result.put(
                            "credentials",
                            Map.of(
                                    "session_id",
                                    id,
                                    "resume_token",
                                    token,
                                    "client_stream_id",
                                    stream,
                                    "agent_id",
                                    session.get("agent_id")));
                    return result;
                });
    }

    public void rename(String bearer, String id, String title) {
        if (title == null
                || title.isBlank()
                || title.codePointCount(0, title.length()) > 80
                || title.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid conversation title");
        var caller = security.accountIdentity(bearer);
        store.sessionTransaction(
                id,
                () -> {
                    owner(id, caller);
                    security.requireCaller(id, caller, "runs:execute", true);
                    db.update(
                            "INSERT INTO agent_conversation_metadata(session_id,title,updated_at)"
                                    + " VALUES(?,?,?) ON DUPLICATE KEY UPDATE title=?,updated_at=?",
                            id,
                            title.strip(),
                            store.now(),
                            title.strip(),
                            store.now());
                    return null;
                });
    }

    public <T> T read(String bearer, String id, java.util.function.Supplier<T> projection) {
        var caller = security.accountIdentity(bearer);
        java.util.function.Supplier<T> operation =
                () ->
                        store.sessionTransaction(
                                id,
                                () -> {
                                    owner(id, caller);
                                    try (var ignored = security.openAccountCaller(id, caller)) {
                                        return projection.get();
                                    }
                                });
        return governance == null ? operation.get() : governance.session(id, operation);
    }

    public static final class RestoreConflict extends RuntimeException {}
}
