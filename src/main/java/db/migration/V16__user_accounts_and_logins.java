package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V16__user_accounts_and_logins extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String exact =
                "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                        ? " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin"
                        : "";
        String identity = "VARCHAR(128)" + exact + " NOT NULL",
                key = "VARCHAR(64)" + exact + " NOT NULL";
        try (var sql = connection.createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_user_account (tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",login_name "
                            + identity
                            + ",revision BIGINT NOT NULL,display_name VARCHAR(128) NOT NULL,enabled"
                            + " INT NOT NULL,password_hash VARCHAR(255) NULL,password_revision"
                            + " BIGINT NOT NULL,password_change_required INT NOT NULL,updated_at"
                            + " BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,user_id),UNIQUE(tenant_id,login_name),FOREIGN"
                            + " KEY(tenant_id,user_id) REFERENCES"
                            + " agent_org_member(tenant_id,user_id))");
            sql.execute(
                    "CREATE TABLE agent_login_session (session_id VARCHAR(36) PRIMARY"
                            + " KEY,cookie_hash "
                            + key
                            + ",csrf_token VARCHAR(64) NOT NULL,tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",password_revision BIGINT NOT NULL,revoked INT NOT NULL,expires_at"
                            + " BIGINT NOT NULL,created_at BIGINT NOT"
                            + " NULL,UNIQUE(cookie_hash),FOREIGN KEY(tenant_id,user_id) REFERENCES"
                            + " agent_user_account(tenant_id,user_id))");
            sql.execute(
                    "CREATE INDEX account_logins ON"
                            + " agent_login_session(tenant_id,user_id,revoked,expires_at)");
            sql.execute("CREATE INDEX login_session_expiry ON agent_login_session(expires_at)");
            sql.execute(
                    "CREATE TABLE agent_login_token (token_hash "
                            + key
                            + ",session_id VARCHAR(36) NOT NULL,permissions_json TEXT NOT"
                            + " NULL,expires_at BIGINT NOT NULL,created_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(token_hash),FOREIGN KEY(session_id) REFERENCES"
                            + " agent_login_session(session_id))");
            sql.execute("CREATE INDEX login_tokens ON agent_login_token(session_id,expires_at)");
            sql.execute("CREATE INDEX login_token_expiry ON agent_login_token(expires_at)");
            sql.execute(
                    "CREATE TABLE agent_login_throttle (bucket_hash "
                            + key
                            + ",window_start BIGINT NOT NULL,attempts INT NOT NULL,PRIMARY"
                            + " KEY(bucket_hash))");
            sql.execute("CREATE INDEX login_throttle_expiry ON agent_login_throttle(window_start)");
            sql.execute("ALTER TABLE agent_session ADD COLUMN login_session_id VARCHAR(36) NULL");
            sql.execute("CREATE INDEX session_login ON agent_session(login_session_id)");
            sql.execute("ALTER TABLE agent_run ADD COLUMN login_session_id VARCHAR(36) NULL");
            sql.execute("CREATE INDEX run_login ON agent_run(login_session_id,status,session_id)");
        }
    }
}
