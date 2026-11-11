package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Account-owned native tasks. Service application subjects are never inferred from a login user ID.
 */
@Service
public class AccountTasks {
    private final JdbcTemplate db;
    private final SessionSecurity security;
    private final AccountConversations conversations;

    public AccountTasks(
            JdbcTemplate db, SessionSecurity security, AccountConversations conversations) {
        this.db = db;
        this.security = security;
        this.conversations = conversations;
    }

    public Map<String, Object> list(String bearer, int limit, String cursor, String status) {
        if (limit < 1
                || limit > 100
                || !Set.of("ALL", "ACTIVE", "FAILED", "COMPLETED", "CANCELLED").contains(status))
            throw new IllegalArgumentException("invalid task query");
        var caller = security.accountIdentity(bearer);
        long at = Long.MAX_VALUE;
        String id = "~";
        if (cursor != null && !cursor.isEmpty())
            try {
                if (cursor.length() > 160) throw new IllegalArgumentException();
                var parts =
                        new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                                .split(":", 2);
                at = Long.parseLong(parts[0]);
                id = parts[1];
                if (at < 0 || !id.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("invalid cursor");
            }
        String predicate =
                status.equals("ALL")
                        ? ""
                        : status.equals("ACTIVE")
                                ? " AND r.status IN ('CREATED','RUNNING')"
                                : " AND r.status='" + status + "'";
        var rows =
                db.queryForList(
                        "SELECT r.run_id,r.session_id,r.status,SUBSTRING(r.input_text,1,200) AS"
                            + " input_text,SUBSTRING(r.output_text,1,480) AS"
                            + " output_text,r.created_at,r.started_at,r.finished_at,s.agent_id,COALESCE(m.title,'')"
                            + " AS title FROM agent_run r JOIN agent_session s ON"
                            + " s.session_id=r.session_id LEFT JOIN agent_conversation_metadata m"
                            + " ON m.session_id=s.session_id WHERE s.tenant_id=? AND s.user_id=?"
                            + " AND s.execution_kind='CHAT' AND s.identity_expires_at>=0"
                                + predicate
                                + " AND (r.created_at<? OR (r.created_at=? AND r.run_id<?)) ORDER"
                                + " BY r.created_at DESC,r.run_id DESC LIMIT ?",
                        caller.tenant(),
                        caller.user(),
                        at,
                        at,
                        id,
                        limit + 1);
        boolean more = rows.size() > limit;
        var page = rows.subList(0, Math.min(rows.size(), limit));
        var items = new ArrayList<Map<String, Object>>();
        for (var row : page)
            try {
                items.add(
                        conversations.read(
                                bearer,
                                (String) row.get("session_id"),
                                () -> {
                                    var result = new LinkedHashMap<String, Object>();
                                    for (String key :
                                            List.of(
                                                    "run_id",
                                                    "session_id",
                                                    "status",
                                                    "created_at",
                                                    "started_at",
                                                    "finished_at",
                                                    "agent_id")) result.put(key, row.get(key));
                                    result.put(
                                            "title", shorten((String) row.get("input_text"), 100));
                                    result.put(
                                            "conversation_title",
                                            shorten((String) row.get("title"), 80));
                                    result.put(
                                            "result_preview",
                                            shorten((String) row.get("output_text"), 240));
                                    result.put("source", "CONVERSATION");
                                    return result;
                                }));
            } catch (DurableStore.ProtocolException denied) {
            }
        String next = "";
        if (more && !page.isEmpty()) {
            var last = page.getLast();
            next =
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(
                                    (last.get("created_at") + ":" + last.get("run_id"))
                                            .getBytes(StandardCharsets.UTF_8));
        }
        return Map.of("items", items, "next_cursor", next, "scope", "ACCOUNT_CONVERSATIONS");
    }

    private static String shorten(String value, int max) {
        if (value == null) return "";
        return value.codePointCount(0, value.length()) <= max
                ? value
                : value.substring(0, value.offsetByCodePoints(0, max)) + "…";
    }
}
