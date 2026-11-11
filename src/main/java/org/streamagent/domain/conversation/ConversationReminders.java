package org.streamagent.domain.conversation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Generic durable timer/outbox. Consumer ACK confirms handling, never device playback or business
 * success.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class ConversationReminders {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ConversationReminders.class);
    private final Conversations conversations;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final ApiAccess access;

    public ConversationReminders(
            Conversations conversations,
            JdbcTemplate db,
            DurableStore store,
            TenantGovernance governance,
            ApiAccess access) {
        this.conversations = conversations;
        this.db = db;
        this.store = store;
        this.governance = governance;
        this.access = access;
    }

    private Map<String, Object> require(ApiAccess.Principal caller, String id) {
        var row = conversations.owned(caller, id);
        if (!conversations
                .forSession((String) row.get("session_id"))
                .publication()
                .features()
                .reminders()) throw new ApiProblem(403, "REMINDERS_NOT_PUBLISHED");
        return row;
    }

    private String key(ApiAccess.Principal caller, String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return ApiAccess.hash(access.scopeKey(caller, value));
    }

    public Map<String, Object> schedule(
            ApiAccess.Principal caller,
            String id,
            String idem,
            String text,
            String recipient,
            long due,
            long expiry) {
        return conversations.command(
                caller,
                "conversations:write",
                () -> {
                    var parent = require(caller, id);
                    if (text == null
                            || text.isBlank()
                            || text.length() > 4000
                            || recipient == null
                            || !recipient.matches("[A-Za-z0-9][A-Za-z0-9_.:@/-]{0,127}"))
                        throw new ApiProblem(400, "INVALID_REMINDER");
                    String key = key(caller, idem),
                            hash =
                                    ApiAccess.hash(
                                            text + "\n" + recipient + "\n" + due + "\n" + expiry);
                    var previous =
                            db.queryForList(
                                    "SELECT reminder_id,request_hash FROM"
                                        + " agent_conversation_reminder WHERE conversation_id=? AND"
                                        + " idempotency_hash=?",
                                    id,
                                    key);
                    if (!previous.isEmpty()) {
                        if (!hash.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewOwned(id, (String) previous.getFirst().get("reminder_id"));
                    }
                    if (!"OPEN".equals(parent.get("status"))
                            || ((Number) parent.get("expires_at")).longValue() <= store.now())
                        throw new ApiProblem(409, "CONVERSATION_CLOSED");
                    if (due <= store.now()
                            || due > store.now() + 604800000L
                            || expiry <= due
                            || expiry > due + 86400000L)
                        throw new ApiProblem(400, "INVALID_REMINDER_TIME");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_conversation_reminder r JOIN"
                                        + " agent_conversation c ON"
                                        + " c.conversation_id=r.conversation_id WHERE c.client_id=?"
                                        + " AND r.status IN ('SCHEDULED','READY')",
                                    Integer.class,
                                    caller.clientId())
                            >= 128) throw new ApiProblem(429, "REMINDER_LIMITED");
                    String reminder = UUID.randomUUID().toString();
                    db.update(
                            "INSERT INTO"
                                + " agent_conversation_reminder(reminder_id,conversation_id,idempotency_hash,request_hash,body,recipient_ref,status,due_at,expires_at,created_at,next_check_at)"
                                + " VALUES(?,?,?,?,?,?,'SCHEDULED',?,?,?,?)",
                            reminder,
                            id,
                            key,
                            hash,
                            text,
                            recipient,
                            due,
                            expiry,
                            store.now(),
                            0);
                    return viewOwned(id, reminder);
                });
    }

    private Map<String, Object> wire(Map<String, Object> row) {
        var value = new LinkedHashMap<String, Object>();
        row.forEach((k, v) -> value.put(k.toLowerCase(Locale.ROOT), v));
        return value;
    }

    private Map<String, Object> viewOwned(String id, String reminder) {
        var rows =
                db.queryForList(
                        "SELECT reminder_id,status,due_at,expires_at,body,recipient_ref,last_error"
                                + " FROM agent_conversation_reminder WHERE reminder_id=? AND"
                                + " conversation_id=?",
                        reminder,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "REMINDER_NOT_FOUND");
        return wire(rows.getFirst());
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String id, String reminder) {
        return conversations.command(
                caller,
                "conversations:read",
                () -> {
                    require(caller, id);
                    return viewOwned(id, reminder);
                });
    }

    public Map<String, Object> cancel(ApiAccess.Principal caller, String id, String reminder) {
        return conversations.command(
                caller,
                "conversations:write",
                () -> {
                    require(caller, id);
                    var old = viewOwned(id, reminder);
                    if ("ACKED".equals(old.get("status")))
                        throw new ApiProblem(409, "REMINDER_ALREADY_ACKED");
                    db.update(
                            "UPDATE agent_conversation_reminder SET"
                                + " status='CANCELLED',last_error=NULL WHERE conversation_id=? AND"
                                + " reminder_id=? AND status IN ('SCHEDULED','READY')",
                            id,
                            reminder);
                    db.update(
                            "UPDATE agent_conversation_delivery SET status='CANCELLED' WHERE"
                                    + " reminder_id=? AND status='READY'",
                            reminder);
                    return viewOwned(id, reminder);
                });
    }

    public List<Map<String, Object>> deliveries(ApiAccess.Principal caller, String id) {
        return conversations.command(
                caller,
                "conversations:read",
                () -> {
                    require(caller, id);
                    return db
                            .queryForList(
                                    "SELECT"
                                        + " d.delivery_id,d.delivery_seq,d.reminder_id,d.status,r.body,r.recipient_ref,r.expires_at"
                                        + " FROM agent_conversation_delivery d JOIN"
                                        + " agent_conversation_reminder r ON"
                                        + " r.reminder_id=d.reminder_id WHERE d.conversation_id=?"
                                        + " AND d.status='READY' AND r.status='READY' AND"
                                        + " r.expires_at>? ORDER BY d.delivery_seq LIMIT 32",
                                    id,
                                    store.now())
                            .stream()
                            .map(this::wire)
                            .toList();
                });
    }

    public Map<String, Object> ack(ApiAccess.Principal caller, String id, String delivery) {
        return conversations.command(
                caller,
                "conversations:write",
                () -> {
                    require(caller, id);
                    var rows =
                            db.queryForList(
                                    "SELECT d.status,d.reminder_id,r.expires_at FROM"
                                        + " agent_conversation_delivery d JOIN"
                                        + " agent_conversation_reminder r ON"
                                        + " r.reminder_id=d.reminder_id WHERE d.delivery_id=? AND"
                                        + " d.conversation_id=?",
                                    delivery,
                                    id);
                    if (rows.isEmpty()) throw new ApiProblem(404, "DELIVERY_NOT_FOUND");
                    var row = rows.getFirst();
                    if (!"ACKED".equals(row.get("status"))) {
                        if (!"READY".equals(row.get("status"))
                                || ((Number) row.get("expires_at")).longValue() <= store.now())
                            throw new ApiProblem(409, "DELIVERY_NOT_ACKABLE");
                        db.update(
                                "UPDATE agent_conversation_delivery SET"
                                        + " status='ACKED',acknowledged_at=? WHERE delivery_id=?",
                                store.now(),
                                delivery);
                        db.update(
                                "UPDATE agent_conversation_reminder SET status='ACKED' WHERE"
                                        + " reminder_id=?",
                                row.get("reminder_id"));
                    }
                    return Map.of("delivery_id", delivery, "status", "ACKED");
                });
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
    public void sweep() {
        for (var row :
                db.queryForList(
                        "SELECT"
                            + " r.reminder_id,r.conversation_id,c.client_id,c.business_tenant,c.business_subject"
                            + " FROM agent_conversation_reminder r JOIN agent_conversation c ON"
                            + " c.conversation_id=r.conversation_id WHERE ((r.status='SCHEDULED'"
                            + " AND r.due_at<=? AND r.next_check_at<=?) OR (r.status='READY' AND"
                            + " r.expires_at<=?)) ORDER BY r.due_at,r.reminder_id LIMIT 32",
                        store.now(),
                        store.now(),
                        store.now())) {
            try {
                governance.tenant(
                        ApiAccess.tenant((String) row.get("client_id")),
                        () -> {
                            String id = (String) row.get("conversation_id"),
                                    reminder = (String) row.get("reminder_id");
                            var current = viewOwned(id, reminder);
                            if (!Set.of("SCHEDULED", "READY").contains(current.get("status")))
                                return null;
                            String state = "READY";
                            if (((Number) current.get("expires_at")).longValue() <= store.now())
                                state = "EXPIRED";
                            else
                                try {
                                    require(
                                            new ApiAccess.Principal(
                                                    (String) row.get("client_id"),
                                                    "",
                                                    Set.of(),
                                                    (String) row.get("business_tenant"),
                                                    (String) row.get("business_subject")),
                                            id);
                                } catch (ApiProblem revoked) {
                                    if (revoked.status == 429 || revoked.status >= 500)
                                        throw revoked;
                                    state = "BLOCKED";
                                } catch (DurableStore.ProtocolException
                                        | org.streamagent.domain.admin.AgentConfiguration.Missing
                                                revoked) {
                                    state = "BLOCKED";
                                }
                            if (!state.equals("READY")) {
                                db.update(
                                        "UPDATE agent_conversation_reminder SET"
                                                + " status=?,last_error=? WHERE reminder_id=?",
                                        state,
                                        state.equals("BLOCKED")
                                                ? "REMINDER_AUTHORIZATION_BLOCKED"
                                                : null,
                                        reminder);
                                db.update(
                                        "UPDATE agent_conversation_delivery SET status=? WHERE"
                                                + " reminder_id=? AND status='READY'",
                                        state,
                                        reminder);
                                return null;
                            }
                            if (!"SCHEDULED".equals(current.get("status"))) return null;
                            long seq =
                                    db.queryForObject(
                                            "SELECT COALESCE(MAX(delivery_seq),0)+1 FROM"
                                                    + " agent_conversation_delivery WHERE"
                                                    + " conversation_id=?",
                                            Long.class,
                                            id);
                            db.update(
                                    "INSERT INTO"
                                        + " agent_conversation_delivery(delivery_id,reminder_id,conversation_id,delivery_seq,status,created_at)"
                                        + " VALUES(?,?,?,?,'READY',?)",
                                    UUID.randomUUID().toString(),
                                    reminder,
                                    id,
                                    seq,
                                    store.now());
                            db.update(
                                    "UPDATE agent_conversation_reminder SET"
                                            + " status='READY',last_error=NULL WHERE reminder_id=?",
                                    reminder);
                            return null;
                        });
            } catch (RuntimeException failure) {
                // Retry one failed item later; never let it monopolize the oldest-due batch.
                try {
                    governance.tenant(
                            ApiAccess.tenant((String) row.get("client_id")),
                            () -> {
                                db.update(
                                        "UPDATE agent_conversation_reminder SET"
                                            + " next_check_at=?,last_error='REMINDER_RETRY_PENDING'"
                                            + " WHERE reminder_id=? AND status IN"
                                            + " ('SCHEDULED','READY')",
                                        store.now() + 60000,
                                        row.get("reminder_id"));
                                return null;
                            });
                } catch (RuntimeException unavailable) {
                    LOG.warn(
                            "Reminder retry checkpoint unavailable reminder_id={}",
                            row.get("reminder_id"));
                }
                LOG.warn(
                        "Reminder scan deferred reminder_id={} error_type={}",
                        row.get("reminder_id"),
                        failure.getClass().getSimpleName());
            }
        }
    }
}
