package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Retain stored client IDs and align case-insensitive references and quotas. */
public class V38__canonical_api_client_identity extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var query =
                        connection.prepareStatement(
                                "SELECT client_id,max_pending,max_running,daily_tokens FROM"
                                        + " agent_api_client");
                var clients = query.executeQuery();
                var keys =
                        connection.prepareStatement(
                                "UPDATE agent_api_key SET client_id=? WHERE client_id=?");
                var tasks =
                        connection.prepareStatement(
                                "UPDATE agent_api_task SET client_id=? WHERE client_id=?");
                var leases =
                        connection.prepareStatement(
                                "UPDATE agent_api_stream_lease SET client_id=? WHERE client_id=?");
                var policy =
                        connection.prepareStatement(
                                """
                                INSERT INTO agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at,max_connections,max_running_runs)
                                VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE max_active_runs=?,daily_tokens=?,monthly_tokens=?,updated_at=?,max_connections=?,max_running_runs=?
                                """)) {
            while (clients.next()) {
                String id = clients.getString(1);
                int pending = clients.getInt(2), running = clients.getInt(3);
                long daily = clients.getLong(4), at = System.currentTimeMillis();
                // Use each database's existing equality semantics. MySQL folds
                // legacy aliases; case-sensitive H2 IDs remain separate clients.
                for (var update : new java.sql.PreparedStatement[] {keys, tasks, leases}) {
                    update.setString(1, id);
                    update.setString(2, id);
                    update.executeUpdate();
                }
                // Legacy user identities could use the now-reserved prefix. Do
                // not overwrite their policy while repairing API references.
                if (org.streamagent.domain.security.TenantNamespaces.hasNativeRecords(
                        connection, "api:" + id)) continue;
                policy.setString(1, "api:" + id);
                policy.setInt(2, pending);
                policy.setLong(3, daily);
                policy.setLong(4, daily * 31);
                policy.setLong(5, at);
                policy.setInt(6, Math.min(10000, pending));
                policy.setInt(7, running);
                policy.setInt(8, pending);
                policy.setLong(9, daily);
                policy.setLong(10, daily * 31);
                policy.setLong(11, at);
                policy.setInt(12, Math.min(10000, pending));
                policy.setInt(13, running);
                policy.executeUpdate();
                // Usage, last_dispatch_at, historical audit and alias policies
                // remain intact; existing credentials and tasks are not rotated.
            }
        }
    }
}
