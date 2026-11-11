package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.util.*;

/** externalId is client-controlled correlation, not a provider-enforced unique identity. */
public class V30__scim_external_id_lookup extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        boolean mysql = "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        String table =
                mysql || connection.getMetaData().storesLowerCaseIdentifiers()
                        ? "agent_scim_user"
                        : "AGENT_SCIM_USER";
        var indexes = new HashMap<String, Set<String>>();
        try (var rows =
                connection
                        .getMetaData()
                        .getIndexInfo(connection.getCatalog(), null, table, true, false)) {
            while (rows.next()) {
                String index = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (index != null && column != null)
                    indexes.computeIfAbsent(index, key -> new HashSet<>())
                            .add(column.toLowerCase(Locale.ROOT));
            }
        }
        var matches =
                indexes.entrySet().stream()
                        .filter(e -> e.getValue().equals(Set.of("tenant_id", "external_hash")))
                        .toList();
        if (matches.size() != 1)
            throw new IllegalStateException("expected external identifier constraint");
        String index = matches.getFirst().getKey();
        try (var sql = connection.createStatement()) {
            if (mysql)
                sql.execute(
                        "ALTER TABLE agent_scim_user DROP INDEX `"
                                + index.replace("`", "``")
                                + "`");
            else {
                String constraint;
                try (var query =
                        connection.prepareStatement(
                                "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS"
                                    + " WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND INDEX_NAME=?")) {
                    query.setString(1, connection.getSchema());
                    query.setString(2, table);
                    query.setString(3, index);
                    try (var rows = query.executeQuery()) {
                        if (!rows.next())
                            throw new IllegalStateException(
                                    "external identifier constraint missing");
                        constraint = rows.getString(1);
                        if (rows.next())
                            throw new IllegalStateException(
                                    "ambiguous external identifier constraint");
                    }
                }
                sql.execute(
                        "ALTER TABLE agent_scim_user DROP CONSTRAINT \""
                                + constraint.replace("\"", "\"\"")
                                + "\"");
            }
            sql.execute(
                    "CREATE INDEX scim_external_lookup ON"
                            + " agent_scim_user(tenant_id,external_hash)");
        }
    }
}
