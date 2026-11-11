package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Keep identity and role keys exact on both supported databases, including foreign keys. */
public class V15__organization_roles extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String collation =
                "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                        ? " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin"
                        : "";
        String identity = "VARCHAR(128)" + collation + " NOT NULL",
                role = "VARCHAR(64)" + collation + " NOT NULL";
        try (var sql = connection.createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_organization (tenant_id "
                            + identity
                            + ",revision BIGINT NOT NULL,name VARCHAR(128) NOT NULL,managed INT NOT"
                            + " NULL,enabled INT NOT NULL,updated_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id))");
            sql.execute(
                    "CREATE TABLE agent_org_role (tenant_id "
                            + identity
                            + ",role_id "
                            + role
                            + ",revision BIGINT NOT NULL,name VARCHAR(128) NOT NULL,enabled INT NOT"
                            + " NULL,permissions_json TEXT NOT NULL,allowed_agents_json TEXT"
                            + " NULL,updated_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,role_id),FOREIGN KEY(tenant_id) REFERENCES"
                            + " agent_organization(tenant_id))");
            sql.execute(
                    "CREATE TABLE agent_org_member (tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",revision BIGINT NOT NULL,display_name VARCHAR(128) NOT NULL,enabled"
                            + " INT NOT NULL,updated_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,user_id),FOREIGN KEY(tenant_id) REFERENCES"
                            + " agent_organization(tenant_id))");
            sql.execute(
                    "CREATE TABLE agent_org_member_role (tenant_id "
                            + identity
                            + ",user_id "
                            + identity
                            + ",role_id "
                            + role
                            + ",PRIMARY KEY(tenant_id,user_id,role_id),FOREIGN"
                            + " KEY(tenant_id,user_id) REFERENCES"
                            + " agent_org_member(tenant_id,user_id),FOREIGN KEY(tenant_id,role_id)"
                            + " REFERENCES agent_org_role(tenant_id,role_id))");
            sql.execute(
                    "CREATE INDEX org_role_members ON"
                            + " agent_org_member_role(tenant_id,role_id,user_id)");
        }
    }
}
