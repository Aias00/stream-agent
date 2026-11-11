package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V19__tenant_administration extends BaseJavaMigration {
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
        String identity = "VARCHAR(128)" + exact + " NOT NULL";
        try (var sql = context.getConnection().createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_tenant_admin (tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",revision BIGINT NOT NULL,enabled INT NOT NULL,capabilities_json"
                            + " TEXT NOT NULL,permissions_json TEXT NOT NULL,allowed_agents_json"
                            + " TEXT NOT NULL,updated_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,user_id),FOREIGN KEY(tenant_id,user_id) REFERENCES"
                            + " agent_org_member(tenant_id,user_id))");
        }
    }
}
