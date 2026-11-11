package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** JWT tenant and subject identifiers are case sensitive, regardless of database defaults. */
public class V9__case_sensitive_identity extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!"MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) return;

        // H2 VARCHAR already compares case sensitively. On MySQL preserve the V7/V8
        // nullability, lengths and Session defaults while replacing inherited collation.
        String identity = "VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL";
        try (var statement = connection.createStatement()) {
            statement.execute(
                    "ALTER TABLE agent_session MODIFY COLUMN tenant_id "
                            + identity
                            + " DEFAULT '', MODIFY COLUMN user_id "
                            + identity
                            + " DEFAULT ''");
            statement.execute(
                    "ALTER TABLE agent_tenant_policy MODIFY COLUMN tenant_id " + identity);
            statement.execute(
                    "ALTER TABLE agent_identity_block MODIFY COLUMN tenant_id "
                            + identity
                            + ", MODIFY COLUMN user_id "
                            + identity);
            statement.execute("ALTER TABLE agent_tenant_usage MODIFY COLUMN tenant_id " + identity);
            statement.execute(
                    "ALTER TABLE agent_admin_audit MODIFY COLUMN tenant_id "
                            + identity
                            + ", MODIFY COLUMN user_id "
                            + identity);
        }
    }
}
