package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V17__oidc_login extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        String exact =
                "MySQL"
                                .equalsIgnoreCase(
                                        context.getConnection()
                                                .getMetaData()
                                                .getDatabaseProductName())
                        ? " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin"
                        : "";
        String identity = "VARCHAR(128)" + exact + " NOT NULL",
                key = "VARCHAR(64)" + exact + " NOT NULL";
        try (var sql = context.getConnection().createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_oidc_binding (tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",provider_key "
                            + key
                            + ",subject_hash "
                            + key
                            + ",subject_value VARCHAR(255)"
                            + exact
                            + " NOT NULL,PRIMARY"
                            + " KEY(tenant_id,user_id,provider_key),UNIQUE(tenant_id,provider_key,subject_hash),FOREIGN"
                            + " KEY(tenant_id,user_id) REFERENCES"
                            + " agent_user_account(tenant_id,user_id))");
            sql.execute(
                    "CREATE TABLE agent_oidc_flow (state_hash "
                            + key
                            + ",browser_hash "
                            + key
                            + ",tenant_id "
                            + identity
                            + ",provider_key "
                            + key
                            + ",configuration_key "
                            + key
                            + ",expected_account_key VARCHAR(64) NULL,nonce_hash "
                            + key
                            + ",code_verifier VARCHAR(128) NOT NULL,created_at BIGINT NOT"
                            + " NULL,expires_at BIGINT NOT NULL,PRIMARY KEY(state_hash))");
            sql.execute("CREATE INDEX oidc_flow_expiry ON agent_oidc_flow(expires_at)");
            sql.execute(
                    "ALTER TABLE agent_login_session ADD COLUMN auth_source VARCHAR(16) NOT NULL"
                            + " DEFAULT 'password'");
            sql.execute("ALTER TABLE agent_login_session ADD COLUMN provider_key VARCHAR(64) NULL");
            sql.execute("ALTER TABLE agent_login_session ADD COLUMN subject_hash VARCHAR(64) NULL");
        }
    }
}
