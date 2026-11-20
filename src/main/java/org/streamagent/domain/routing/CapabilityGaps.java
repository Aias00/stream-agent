package org.streamagent.domain.routing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.security.SessionSecurity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/** Account-owned requirements only; recording never changes routing or creates an Agent. */
@Service
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class CapabilityGaps {
    // Must match RouterAdvisor CLARIFY sources after the frontend normalizes MODEL* to MODEL.
    private static final Set<String> CLARIFY_SOURCES =
            Set.of("NONE", "RULE", "DEFAULT", "MODEL", "GOAL_STATE");

    public record Request(String text, String sessionId, String source) {}

    public record Created(String gapId, String status, int occurrences) {}

    public record Gap(
            String gapId,
            String accountHash,
            String sessionId,
            String source,
            String requirementText,
            String status,
            int occurrences,
            long revision,
            long createdAt,
            long updatedAt,
            long expiresAt) {}

    public record Page(List<Gap> items, String nextCursor) {}

    public static final class Disabled extends RuntimeException {}

    public static final class LimitExceeded extends RuntimeException {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SessionSecurity security;
    private final boolean enabled;
    private final long retention;
    private final int maxOpen;

    public CapabilityGaps(
            JdbcTemplate db,
            TransactionTemplate tx,
            SessionSecurity security,
            @Value("${agent.capability-gaps.enabled:false}") boolean enabled,
            @Value("${agent.capability-gaps.retention-ms:604800000}") long retention,
            @Value("${agent.capability-gaps.max-open-per-account:50}") int maxOpen,
            @Value("${agent.capability-gaps.cleanup-delay-ms:3600000}") long cleanupDelay) {
        if (retention < 1
                || retention > 365L * 86400000
                || maxOpen < 1
                || maxOpen > 10000
                || cleanupDelay < 1
                || cleanupDelay > 7L * 86400000)
            throw new IllegalArgumentException("invalid capability gap settings");
        this.db = db;
        this.tx = tx;
        this.security = security;
        this.enabled = enabled;
        this.retention = retention;
        this.maxOpen = maxOpen;
    }

    private static String identityJson(SessionSecurity.Identity owner) {
        // Keep the verified ceiling for validation only; never persist the bearer or profile.
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(
                            new SessionSecurity.Identity(
                                    owner.tenant(),
                                    owner.user(),
                                    owner.permissions(),
                                    Map.of(),
                                    owner.expiresAt(),
                                    owner.loginSession()));
        } catch (Exception invalid) {
            throw new IllegalStateException("identity snapshot failed");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    private void requireEnabled() {
        if (!enabled) throw new Disabled();
    }

    public Created create(String bearer, String text, String sessionId, String source) {
        requireEnabled();
        var owner = security.accountIdentity(bearer);
        String requirement = text == null ? "" : text.strip();
        if (requirement.isEmpty()
                || requirement.length() > 4000
                || source == null
                || !CLARIFY_SOURCES.contains(source))
            throw new IllegalArgumentException("invalid capability gap");
        if (sessionId != null) {
            if (!sessionId.matches("[a-f0-9-]{36}"))
                throw new IllegalArgumentException("invalid conversation");
            security.requireCaller(sessionId, owner, null, true);
            if (db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE session_id=?"
                                    + " AND tenant_id=? AND user_id=? AND execution_kind='CHAT'",
                            Integer.class,
                            sessionId,
                            owner.tenant(),
                            owner.user())
                    != 1) throw SessionSecurity.denied();
        }
        String account = ApiAccess.hash(owner.tenant() + "\n" + owner.user());
        String hash = ApiAccess.hash(requirement);
        return tx.execute(
                status -> {
                    db.update(
                            "INSERT INTO agent_capability_gap_gate(account_hash) VALUES(?)"
                                    + " ON DUPLICATE KEY UPDATE account_hash=account_hash",
                            account);
                    db.queryForList(
                            "SELECT account_hash FROM agent_capability_gap_gate"
                                    + " WHERE account_hash=? FOR UPDATE",
                            account);
                    long now = System.currentTimeMillis();
                    var existing =
                            db.query(
                                    "SELECT * FROM agent_capability_gap WHERE account_hash=? AND"
                                        + " request_hash=? AND status IN ('OPEN','CONFIGURING') AND"
                                        + " expires_at>? FOR UPDATE",
                                    (rs, n) -> row(rs, now),
                                    account,
                                    hash,
                                    now);
                    if (!existing.isEmpty()) {
                        var gap = existing.getFirst();
                        db.update(
                                "UPDATE agent_capability_gap SET"
                                    + " occurrences=occurrences+1,revision=revision+1,updated_at=?,owner_identity_json=?"
                                    + " WHERE gap_id=?",
                                now,
                                identityJson(owner),
                                gap.gapId());
                        return new Created(gap.gapId(), gap.status(), gap.occurrences() + 1);
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_capability_gap WHERE account_hash=?"
                                        + " AND status IN ('OPEN','CONFIGURING') AND expires_at>?",
                                    Integer.class,
                                    account,
                                    now)
                            >= maxOpen) throw new LimitExceeded();
                    String id = UUID.randomUUID().toString();
                    db.update(
                            "INSERT INTO"
                                + " agent_capability_gap(gap_id,account_hash,session_id,source,"
                                + "request_hash,requirement_text,status,created_at,updated_at,expires_at,owner_identity_json)"
                                + " VALUES(?,?,?,?,?,?,'OPEN',?,?,?,?)",
                            id,
                            account,
                            sessionId,
                            source,
                            hash,
                            requirement,
                            now,
                            now,
                            now + retention,
                            identityJson(owner));
                    return new Created(id, "OPEN", 1);
                });
    }

    public Page listForAccount(String bearer, String cursor, int limit) {
        requireEnabled();
        var owner = security.accountIdentity(bearer);
        return list(ApiAccess.hash(owner.tenant() + "\n" + owner.user()), cursor, limit);
    }

    /** The HTTP caller must authenticate with AdminSecurity before invoking admin reads. */
    public Page listForAdmin(String cursor, int limit) {
        requireEnabled();
        return list(null, cursor, limit);
    }

    public long pendingCount() {
        requireEnabled();
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_capability_gap"
                        + " WHERE status IN ('OPEN','CONFIGURING') AND expires_at>?",
                Long.class,
                System.currentTimeMillis());
    }

    private Page list(String account, String cursor, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("invalid limit");
        var args = new ArrayList<Object>();
        String where = " WHERE 1=1";
        if (account != null) {
            where += " AND account_hash=?";
            args.add(account);
        }
        if (cursor != null && !cursor.isEmpty()) {
            if (!cursor.matches("[0-9]{1,19}:[a-f0-9-]{36}"))
                throw new IllegalArgumentException("invalid cursor");
            var parts = cursor.split(":");
            long time = Long.parseLong(parts[0]);
            where += " AND (created_at<? OR (created_at=? AND gap_id<?))";
            args.add(time);
            args.add(time);
            args.add(parts[1]);
        }
        args.add(limit + 1);
        long now = System.currentTimeMillis();
        var rows =
                db.query(
                        "SELECT * FROM agent_capability_gap"
                                + where
                                + " ORDER BY created_at DESC,gap_id DESC LIMIT ?",
                        (rs, n) -> row(rs, now),
                        args.toArray());
        boolean more = rows.size() > limit;
        var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
        var last = items.isEmpty() ? null : items.getLast();
        return new Page(items, more ? last.createdAt() + ":" + last.gapId() : null);
    }

    private static Gap row(ResultSet rs, long now) throws SQLException {
        boolean expired = rs.getLong("expires_at") <= now;
        return new Gap(
                rs.getString("gap_id"),
                rs.getString("account_hash"),
                rs.getString("session_id"),
                rs.getString("source"),
                expired ? null : rs.getString("requirement_text"),
                expired ? "EXPIRED" : rs.getString("status"),
                rs.getInt("occurrences"),
                rs.getLong("revision"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("expires_at"));
    }

    @Scheduled(fixedDelayString = "${agent.capability-gaps.cleanup-delay-ms:3600000}")
    public int cleanup() {
        // Retention continues to apply even after the feature has been switched off.
        long now = System.currentTimeMillis();
        return tx.execute(
                status -> {
                    int changed =
                            db.update(
                                    "UPDATE agent_capability_gap SET"
                                        + " status='EXPIRED',requirement_text=NULL,owner_identity_json=NULL,revision=revision+1,updated_at=?"
                                        + " WHERE status<>'EXPIRED' AND expires_at<=? LIMIT 1000",
                                    now,
                                    now);
                    // The admin-authored capability may repeat the original requirement. Retain
                    // neither.
                    db.update(
                            "DELETE FROM agent_capability_gap_resolution WHERE gap_id IN (SELECT"
                                    + " gap_id FROM agent_capability_gap WHERE expires_at<=?) LIMIT"
                                    + " 1000",
                            now);
                    return changed;
                });
    }
}
