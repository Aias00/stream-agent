package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Inserts in the caller's transaction; never records credentials or prompts. */
@Component
public class AdminAudit {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public AdminAudit(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public void record(
            String actor, String tenant, String user, String action, Map<String, ?> details) {
        if (actor == null
                || actor.length() > 128
                || tenant == null
                || user == null
                || action == null
                || !action.matches("[A-Za-z0-9_]{1,32}"))
            throw new IllegalArgumentException("invalid audit record");
        try {
            String body = json.writeValueAsString(details == null ? Map.of() : details);
            if (body.length() > 65536)
                throw new IllegalArgumentException("audit details too large");
            db.update(
                    "INSERT INTO"
                        + " agent_admin_audit(audit_id,actor_id,tenant_id,user_id,action_name,details_json,created_at)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    actor,
                    tenant,
                    user,
                    action,
                    body,
                    System.currentTimeMillis());
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException("invalid audit details", ex);
        }
    }
}
