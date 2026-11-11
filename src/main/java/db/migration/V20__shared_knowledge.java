package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Shared resources keep their tenant key in every foreign key. Libraries are disabled, never
 * deleted.
 */
public class V20__shared_knowledge extends BaseJavaMigration {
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
        String id = "VARCHAR(128)" + exact + " NOT NULL";
        try (var sql = context.getConnection().createStatement()) {
            sql.execute(
                    "CREATE TABLE agent_knowledge_library (tenant_id "
                            + id
                            + ",library_id "
                            + id
                            + ",revision BIGINT NOT NULL,name VARCHAR(256) NOT NULL,enabled INT NOT"
                            + " NULL,read_users_json TEXT NOT NULL,read_roles_json TEXT NOT"
                            + " NULL,allowed_agents_json TEXT NOT NULL,updated_at BIGINT NOT"
                            + " NULL,PRIMARY KEY(tenant_id,library_id),FOREIGN KEY(tenant_id)"
                            + " REFERENCES agent_organization(tenant_id))");
            sql.execute(
                    "CREATE TABLE agent_shared_document (tenant_id "
                            + id
                            + ",library_id "
                            + id
                            + ",document_id VARCHAR(36) NOT NULL,fingerprint VARCHAR(64) NOT"
                            + " NULL,title VARCHAR(256) NOT NULL,source VARCHAR(512) NOT"
                            + " NULL,created_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,library_id,document_id),UNIQUE(tenant_id,library_id,fingerprint),FOREIGN"
                            + " KEY(tenant_id,library_id) REFERENCES"
                            + " agent_knowledge_library(tenant_id,library_id))");
            sql.execute(
                    "CREATE TABLE agent_shared_chunk (tenant_id "
                            + id
                            + ",library_id "
                            + id
                            + ",document_id VARCHAR(36) NOT NULL,chunk_id VARCHAR(36) NOT"
                            + " NULL,ordinal INT NOT NULL,body TEXT NOT NULL,term_frequencies TEXT"
                            + " NOT NULL,token_count INT NOT NULL,PRIMARY"
                            + " KEY(tenant_id,library_id,chunk_id),FOREIGN"
                            + " KEY(tenant_id,library_id,document_id) REFERENCES"
                            + " agent_shared_document(tenant_id,library_id,document_id))");
            sql.execute(
                    "CREATE INDEX idx_shared_chunk_document ON"
                            + " agent_shared_chunk(tenant_id,library_id,document_id)");
            sql.execute(
                    "CREATE UNIQUE INDEX idx_session_tenant_identity ON"
                            + " agent_session(session_id,tenant_id)");
            sql.execute(
                    "CREATE TABLE agent_session_knowledge (session_id VARCHAR(36) NOT"
                            + " NULL,tenant_id "
                            + id
                            + ",library_id "
                            + id
                            + ",first_used_at BIGINT NOT NULL,PRIMARY"
                            + " KEY(session_id,tenant_id,library_id),FOREIGN"
                            + " KEY(session_id,tenant_id) REFERENCES"
                            + " agent_session(session_id,tenant_id),FOREIGN"
                            + " KEY(tenant_id,library_id) REFERENCES"
                            + " agent_knowledge_library(tenant_id,library_id))");
            sql.execute(
                    "CREATE INDEX idx_session_knowledge_library ON"
                            + " agent_session_knowledge(tenant_id,library_id,session_id)");
        }
    }
}
