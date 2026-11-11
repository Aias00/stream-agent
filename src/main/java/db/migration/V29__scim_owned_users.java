package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V29__scim_owned_users extends BaseJavaMigration {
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
                    "CREATE TABLE agent_scim_user (tenant_id "
                            + identity
                            + ",resource_id "
                            + key
                            + ",user_id "
                            + identity
                            + ",provider_key "
                            + key
                            + ",subject_hash "
                            + key
                            + ",external_id VARCHAR(255)"
                            + exact
                            + " NULL,external_hash VARCHAR(64)"
                            + exact
                            + " NULL,revision BIGINT NOT NULL,account_revision BIGINT NOT"
                            + " NULL,member_revision BIGINT NOT NULL,deleted INT NOT"
                            + " NULL,created_at BIGINT NOT NULL,updated_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,resource_id),UNIQUE(tenant_id,user_id),UNIQUE(tenant_id,external_hash),FOREIGN"
                            + " KEY(tenant_id,user_id) REFERENCES"
                            + " agent_user_account(tenant_id,user_id))");
        }
    }
}
