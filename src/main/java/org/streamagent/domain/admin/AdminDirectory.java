package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.security.UserAccessPolicy;

import java.util.*;

/** Read-only administration projections. Authentication belongs to the calling controller. */
@Component
public class AdminDirectory {
    private static final String TENANTS =
            "SELECT tenant_id FROM agent_session WHERE tenant_id<>'' AND user_id<>'' UNION SELECT"
                + " tenant_id FROM agent_tenant_policy WHERE tenant_id<>'' UNION SELECT tenant_id"
                + " FROM agent_user_policy WHERE tenant_id<>'' UNION SELECT tenant_id FROM"
                + " agent_identity_block WHERE tenant_id<>'' UNION SELECT tenant_id FROM"
                + " agent_organization";
    private static final String USERS =
            "SELECT tenant_id,user_id FROM agent_session WHERE tenant_id<>'' AND user_id<>'' UNION"
                    + " SELECT tenant_id,user_id FROM agent_user_policy WHERE tenant_id<>'' AND"
                    + " user_id<>'' UNION SELECT tenant_id,user_id FROM agent_identity_block WHERE"
                    + " tenant_id<>'' AND user_id<>'' UNION SELECT tenant_id,user_id FROM"
                    + " agent_org_member";
    private static final String TENANT_USERS =
            "SELECT user_id FROM agent_session WHERE tenant_id=? AND user_id<>'' UNION SELECT"
                + " user_id FROM agent_user_policy WHERE tenant_id=? AND user_id<>'' UNION SELECT"
                + " user_id FROM agent_identity_block WHERE tenant_id=? AND user_id<>'' UNION"
                + " SELECT user_id FROM agent_org_member WHERE tenant_id=?";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final UserAccessPolicy policies;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TenantGovernance governance;

    public AdminDirectory(JdbcTemplate db, ObjectMapper json, UserAccessPolicy policies) {
        this.db = db;
        this.json = json;
        this.policies = policies;
    }

    public Map<String, Object> overviewCounts() {
        return Map.of(
                "tenants",
                count("SELECT COUNT(*) FROM (" + TENANTS + ") t"),
                "users",
                count("SELECT COUNT(*) FROM (" + USERS + ") u"),
                "sessions",
                count("SELECT COUNT(*) FROM agent_session WHERE tenant_id<>'' AND user_id<>''"),
                "activeRuns",
                count(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                            + " s.session_id=r.session_id WHERE s.tenant_id<>'' AND s.user_id<>''"
                            + " AND r.status IN ('CREATED','RUNNING')"));
    }

    private static final String INTERACTIVE_TENANTS =
            "SELECT tenant_id FROM agent_user_account UNION SELECT tenant_id FROM"
                + " agent_organization UNION SELECT tenant_id FROM agent_org_member UNION SELECT"
                + " tenant_id FROM agent_session WHERE tenant_id<>'' AND user_id<>'' AND"
                + " execution_kind='CHAT'";

    public Map<String, Object> tenants(int limit, int offset) {
        return tenants(limit, offset, false);
    }

    public Map<String, Object> tenants(int limit, int offset, boolean interactive) {
        pageBounds(limit, offset);
        var ids =
                db.queryForList(
                        "SELECT tenant_id FROM ("
                                + (interactive ? INTERACTIVE_TENANTS : TENANTS)
                                + ") t ORDER BY tenant_id LIMIT ? OFFSET ?",
                        String.class,
                        limit + 1,
                        offset);
        boolean more = ids.size() > limit;
        var items = new ArrayList<Map<String, Object>>();
        var defaults =
                governance == null
                        ? new TenantGovernance.Policy(16, 1000000, 20000000)
                        : governance.defaults();
        for (String tenant : ids.subList(0, Math.min(limit, ids.size()))) {
            var quotas =
                    db.queryForList(
                            "SELECT max_active_runs,daily_tokens,monthly_tokens FROM"
                                    + " agent_tenant_policy WHERE tenant_id=?",
                            tenant);
            var quota = quotas.isEmpty() ? Map.<String, Object>of() : quotas.getFirst();
            var item = new LinkedHashMap<String, Object>();
            item.put("tenantId", tenant);
            item.put("blocked", tenantBlocked(tenant));
            item.put(
                    "maxActiveRuns",
                    number(quota.get("max_active_runs"), defaults.maxActiveRuns()));
            item.put("dailyTokens", number(quota.get("daily_tokens"), defaults.dailyTokens()));
            item.put(
                    "monthlyTokens", number(quota.get("monthly_tokens"), defaults.monthlyTokens()));
            item.put(
                    "userCount",
                    count(
                            "SELECT COUNT(*) FROM (" + TENANT_USERS + ") u",
                            tenant,
                            tenant,
                            tenant,
                            tenant));
            item.put(
                    "sessionCount",
                    count(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id=? AND user_id<>''",
                            tenant));
            item.put(
                    "activeRuns",
                    count(
                            "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE s.tenant_id=? AND s.user_id<>''"
                                + " AND r.status IN ('CREATED','RUNNING')",
                            tenant));
            items.add(item);
        }
        return page(items, limit, offset, more);
    }

    public Map<String, Object> users(String tenant, int limit, int offset) {
        TenantGovernance.validateId(tenant);
        pageBounds(limit, offset);
        var ids =
                db.queryForList(
                        "SELECT user_id FROM ("
                                + TENANT_USERS
                                + ") u ORDER BY user_id LIMIT ? OFFSET ?",
                        String.class,
                        tenant,
                        tenant,
                        tenant,
                        tenant,
                        limit + 1,
                        offset);
        boolean more = ids.size() > limit, blockedTenant = tenantBlocked(tenant);
        var items = new ArrayList<Map<String, Object>>();
        for (String user : ids.subList(0, Math.min(limit, ids.size()))) {
            var observed = observedIdentity(tenant, user);
            var item = new LinkedHashMap<String, Object>();
            item.put("userId", user);
            item.put("displayName", observed.displayName());
            item.put(
                    "sessionCount",
                    count(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id=? AND user_id=?",
                            tenant,
                            user));
            item.put(
                    "activeRuns",
                    count(
                            "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE s.tenant_id=? AND s.user_id=?"
                                + " AND r.status IN ('CREATED','RUNNING')",
                            tenant,
                            user));
            item.put(
                    "blocked",
                    blockedTenant
                            || count(
                                            "SELECT COUNT(*) FROM agent_identity_block WHERE"
                                                    + " tenant_id=? AND user_id=?",
                                            tenant,
                                            user)
                                    > 0);
            item.put("policy", policies.get(tenant, user));
            item.put("observedPermissions", observed.permissions());
            items.add(item);
        }
        return page(items, limit, offset, more);
    }

    public Map<String, Object> audit(String tenant, int limit, int offset) {
        return audit(tenant, limit, offset, false);
    }

    public Map<String, Object> delegatedAudit(String tenant, int limit, int offset) {
        TenantGovernance.validateId(tenant);
        return audit(tenant, limit, offset, true);
    }

    public Map<String, Object> auditCursor(
            String tenant, int limit, String cursor, boolean delegated) {
        if (tenant != null) TenantGovernance.validateId(tenant);
        if (delegated && tenant == null) throw new IllegalArgumentException("tenant required");
        pageBounds(limit, 0);
        var args = new ArrayList<Object>();
        var predicates = new ArrayList<String>();
        if (tenant != null) {
            predicates.add("tenant_id=?");
            args.add(tenant);
        }
        if (delegated)
            predicates.add(
                    "action_name IN"
                        + " ('organization_member_updated','organization_role_updated','delegated_change','tenant_admin_updated')");
        if (cursor == null || cursor.length() > 512)
            throw new IllegalArgumentException("invalid audit cursor");
        if (!cursor.isEmpty()) {
            try {
                if (!cursor.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException();
                var value = json.readTree(Base64.getUrlDecoder().decode(cursor));
                if (value == null
                        || !value.isObject()
                        || value.size() != 4
                        || !value.path("tenant").isTextual()
                        || !value.path("tenant").asText().equals(tenant == null ? "" : tenant)
                        || !value.path("delegated").isBoolean()
                        || value.path("delegated").asBoolean() != delegated
                        || !value.path("at").isIntegralNumber()
                        || !value.path("at").canConvertToLong()
                        || value.path("at").asLong() < 0
                        || !value.path("id").isTextual()
                        || !value.path("id").asText().matches("[A-Za-z0-9_-]{1,36}"))
                    throw new IllegalArgumentException();
                predicates.add("(created_at<? OR (created_at=? AND audit_id<?))");
                args.add(value.path("at").asLong());
                args.add(value.path("at").asLong());
                args.add(value.path("id").asText());
            } catch (java.io.IOException | IllegalArgumentException ex) {
                throw new IllegalArgumentException("invalid audit cursor");
            }
        }
        args.add(limit + 1);
        String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
        var rows =
                db.query(
                        "SELECT"
                            + " audit_id,actor_id,tenant_id,user_id,action_name,details_json,created_at"
                            + " FROM agent_admin_audit"
                                + where
                                + " ORDER BY created_at DESC,audit_id DESC LIMIT ?",
                        (r, i) -> {
                            var item = new LinkedHashMap<String, Object>();
                            item.put("auditId", r.getString("audit_id"));
                            item.put("actorId", r.getString("actor_id"));
                            item.put("tenantId", r.getString("tenant_id"));
                            item.put("userId", r.getString("user_id"));
                            item.put("action", r.getString("action_name"));
                            item.put("details", auditDetails(r.getString("details_json")));
                            item.put("createdAt", r.getLong("created_at"));
                            return (Map<String, Object>) item;
                        },
                        args.toArray());
        boolean more = rows.size() > limit;
        var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
        String next = "";
        if (more)
            try {
                var last = items.getLast();
                next =
                        Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(
                                        json.writeValueAsBytes(
                                                Map.of(
                                                        "tenant",
                                                        tenant == null ? "" : tenant,
                                                        "delegated",
                                                        delegated,
                                                        "at",
                                                        last.get("createdAt"),
                                                        "id",
                                                        last.get("auditId"))));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException(ex);
            }
        return Map.of(
                "items", items, "limit", limit, "offset", 0, "hasMore", more, "nextCursor", next);
    }

    private Map<String, Object> audit(String tenant, int limit, int offset, boolean delegated) {
        if (tenant != null) TenantGovernance.validateId(tenant);
        pageBounds(limit, offset);
        String where = tenant == null ? "" : " WHERE tenant_id=?";
        if (delegated)
            where +=
                    " AND action_name IN"
                        + " ('organization_member_updated','organization_role_updated','delegated_change','tenant_admin_updated')";
        Object[] args =
                tenant == null
                        ? new Object[] {limit + 1, offset}
                        : new Object[] {tenant, limit + 1, offset};
        var items =
                db.query(
                        "SELECT"
                            + " audit_id,actor_id,tenant_id,user_id,action_name,details_json,created_at"
                            + " FROM agent_admin_audit"
                                + where
                                + " ORDER BY created_at DESC,audit_id DESC LIMIT ? OFFSET ?",
                        (r, i) -> {
                            var item = new LinkedHashMap<String, Object>();
                            item.put("auditId", r.getString("audit_id"));
                            item.put("actorId", r.getString("actor_id"));
                            item.put("tenantId", r.getString("tenant_id"));
                            item.put("userId", r.getString("user_id"));
                            item.put("action", r.getString("action_name"));
                            item.put("details", auditDetails(r.getString("details_json")));
                            item.put("createdAt", r.getLong("created_at"));
                            return (Map<String, Object>) item;
                        },
                        args);
        boolean more = items.size() > limit;
        return page(items.subList(0, Math.min(limit, items.size())), limit, offset, more);
    }

    private record ObservedIdentity(String displayName, List<String> permissions) {}

    private ObservedIdentity observedIdentity(String tenant, String user) {
        String name = user;
        var permissions = new TreeSet<String>();
        boolean named = false;
        var configured =
                db.queryForList(
                        "SELECT display_name FROM agent_org_member WHERE tenant_id=? AND user_id=?",
                        String.class,
                        tenant,
                        user);
        if (!configured.isEmpty()) {
            name = configured.getFirst();
            named = true;
        }
        // Bound identity decoding independently of how many historical sessions a user owns.
        var identities =
                db.queryForList(
                        "SELECT identity_json FROM agent_session WHERE tenant_id=? AND user_id=?"
                            + " AND identity_json IS NOT NULL ORDER BY created_at DESC,session_id"
                            + " DESC LIMIT 128",
                        String.class,
                        tenant,
                        user);
        for (String body : identities) {
            if (body == null || body.length() > 65536) continue;
            try {
                JsonNode identity = json.readTree(body);
                if (identity == null
                        || !identity.path("tenant").isTextual()
                        || !identity.path("user").isTextual()
                        || !tenant.equals(identity.path("tenant").asText())
                        || !user.equals(identity.path("user").asText())) continue;
                JsonNode display = identity.path("profile").path("display_name");
                if (!named
                        && display.isTextual()
                        && !display.asText().isBlank()
                        && display.asText().length() <= 128
                        && display.asText().chars().noneMatch(Character::isISOControl)) {
                    name = display.asText();
                    named = true;
                }
                var scopes = identity.path("permissions");
                if (scopes.isArray() && scopes.size() <= 128)
                    for (JsonNode scope : scopes) {
                        if (scope.isTextual() && scope.asText().matches("[a-zA-Z0-9_.:-]{1,100}"))
                            permissions.add(scope.asText());
                    }
                while (permissions.size() > 128) permissions.pollLast();
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            }
        }
        return new ObservedIdentity(name, List.copyOf(permissions));
    }

    private Map<String, Object> auditDetails(String body) {
        if (body == null || body.length() > 65536) return Map.of();
        try {
            var node = json.readTree(body);
            if (node != null && node.isObject())
                return json.convertValue(
                        node,
                        new com.fasterxml.jackson.core.type.TypeReference<
                                Map<String, Object>>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException ignored) {
        }
        return Map.of();
    }

    private boolean tenantBlocked(String tenant) {
        return count(
                        "SELECT COUNT(*) FROM agent_identity_block WHERE tenant_id=? AND"
                                + " user_id=''",
                        tenant)
                > 0;
    }

    private long count(String sql, Object... args) {
        Long value = db.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private static long number(Object value, long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    private static void pageBounds(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0 || offset > 10000)
            throw new IllegalArgumentException("invalid directory page");
    }

    private static Map<String, Object> page(
            List<Map<String, Object>> items, int limit, int offset, boolean more) {
        return Map.of(
                "items", List.copyOf(items), "limit", limit, "offset", offset, "hasMore", more);
    }
}
