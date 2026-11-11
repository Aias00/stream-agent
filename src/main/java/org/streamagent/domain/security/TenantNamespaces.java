package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

/** Internal execution/control tenants must never become end-user identities. */
public final class TenantNamespaces {
    private TenantNamespaces() {}

    public static boolean reserved(String tenant) {
        if (tenant == null) return false;
        String normalized = tenant.toLowerCase(Locale.ROOT);
        return normalized.startsWith("api:") || normalized.startsWith("api-control:");
    }

    public static void requireUserTenant(String tenant) {
        TenantGovernance.validateId(tenant);
        if (reserved(tenant))
            throw new IllegalArgumentException(
                    "tenant namespace is reserved for application execution");
    }

    public static boolean hasNativeRecords(JdbcTemplate db, String tenant) {
        return Boolean.TRUE.equals(
                db.execute(
                        (org.springframework.jdbc.core.ConnectionCallback<Boolean>)
                                connection -> hasNativeRecords(connection, tenant)));
    }

    /** Also used by V38: read only, retaining all historical identities and tasks. */
    public static boolean hasNativeRecords(Connection connection, String tenant)
            throws SQLException {
        boolean conversations = false;
        try (var tables =
                connection
                        .getMetaData()
                        .getTables(connection.getCatalog(), null, null, new String[] {"TABLE"})) {
            while (tables.next())
                if ("agent_conversation".equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                    conversations = true;
                    break;
                }
        }
        // Accounts, roles, SCIM ownership and shared libraries all reference an
        // organization. JWT-only tenants may instead have policies or sessions.
        for (String query :
                new String[] {
                    "SELECT 1 FROM agent_organization WHERE tenant_id=? LIMIT 1",
                    "SELECT 1 FROM agent_user_policy WHERE tenant_id=? LIMIT 1",
                    "SELECT 1 FROM agent_session s WHERE s.tenant_id=? AND NOT EXISTS (SELECT 1"
                            + " FROM agent_api_task t WHERE t.session_id=s.session_id) "
                            + (conversations
                                    ? " AND NOT EXISTS (SELECT 1 FROM agent_conversation c WHERE"
                                            + " c.session_id=s.session_id)"
                                    : "")
                            + " LIMIT 1"
                })
            try (var statement = connection.prepareStatement(query)) {
                statement.setString(1, tenant);
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) return true;
                }
            }
        return false;
    }
}
