package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Agent identifiers, policy owners and authentication hashes compare exactly on MySQL. */
public class V11__case_sensitive_admin_keys extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!"MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) return;
        String id = "VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL";
        String agent = "VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL";
        try (var sql = connection.createStatement()) {
            sql.execute(
                    "ALTER TABLE agent_session MODIFY COLUMN agent_id "
                            + agent
                            + " DEFAULT 'default'");
            sql.execute("ALTER TABLE agent_runtime_config MODIFY COLUMN config_id " + agent);
            sql.execute(
                    "ALTER TABLE agent_user_policy MODIFY COLUMN tenant_id "
                            + id
                            + ", MODIFY COLUMN user_id "
                            + id);
            sql.execute(
                    "ALTER TABLE agent_admin_session MODIFY COLUMN session_hash "
                            + agent
                            + ", MODIFY COLUMN csrf_hash "
                            + agent
                            + ", MODIFY COLUMN key_fingerprint "
                            + agent
                            + ", MODIFY COLUMN actor_id "
                            + id);
        }
    }
}
