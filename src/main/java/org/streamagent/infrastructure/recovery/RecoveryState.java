package org.streamagent.infrastructure.recovery;

import java.sql.*;

import javax.sql.DataSource;

/**
 * A restored database cannot start any application role before explicit operational reconciliation.
 */
public final class RecoveryState {
    private RecoveryState() {}

    public static final String TABLE = "agent_recovery_state";
    public static final String DDL =
            "CREATE TABLE "
                    + TABLE
                    + " (state_id INT NOT NULL PRIMARY KEY,quarantined INT NOT NULL,backup_id"
                    + " VARCHAR(36) NULL,recovery_id VARCHAR(36) NULL,restored_at BIGINT NOT NULL"
                    + " DEFAULT 0)";

    public static void requireMigrationAllowed(DataSource source) {
        try (var connection = source.getConnection()) {
            boolean found = false;
            try (var tables =
                    connection
                            .getMetaData()
                            .getTables(
                                    connection.getCatalog(),
                                    null,
                                    null,
                                    new String[] {"TABLE", "BASE TABLE"})) {
                while (tables.next())
                    if (TABLE.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                        found = true;
                        break;
                    }
            }
            if (found) requireReady(connection);
            else if (reserved(connection))
                throw new IllegalStateException(
                        "database is quarantined after restore; recovery state is missing");
        } catch (SQLException ex) {
            throw new IllegalStateException("database recovery state cannot be verified", ex);
        }
    }

    private static boolean reserved(Connection connection) throws SQLException {
        String catalog = connection.getCatalog();
        return catalog != null
                && catalog.toLowerCase(java.util.Locale.ROOT).startsWith("agent_restore_");
    }

    public static void requireReady(DataSource source) {
        try (var connection = source.getConnection()) {
            requireReady(connection);
        } catch (SQLException ex) {
            throw new IllegalStateException("database recovery state cannot be verified", ex);
        }
    }

    public static void requireReady(Connection connection) throws SQLException {
        readReady(connection);
    }

    public static String cacheNamespace(DataSource source, String prefix) {
        try (var connection = source.getConnection()) {
            var id = readReady(connection);
            return id == null ? prefix : prefix + ":restore:" + id;
        } catch (SQLException ex) {
            throw new IllegalStateException("database recovery state cannot be verified", ex);
        }
    }

    private static String readReady(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
                var rows =
                        query.executeQuery(
                                "SELECT quarantined,backup_id,recovery_id,restored_at FROM "
                                        + TABLE
                                        + " WHERE state_id=1")) {
            if (!rows.next() || rows.getInt(1) != 0)
                throw new IllegalStateException(
                        "database is quarantined after restore; operational reconciliation is"
                                + " required");
            String backup = rows.getString(2), id = rows.getString(3);
            long at = rows.getLong(4);
            if (id == null && reserved(connection))
                throw new IllegalStateException(
                        "database is quarantined after restore; recovery state is missing");
            if (at < 0
                    || id == null && (at != 0 || backup != null)
                    || id != null
                            && (backup == null
                                    || !backup.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                                    || !id.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                                    || at <= 0)
                    || rows.next())
                throw new IllegalStateException("invalid database recovery state");
            return id;
        }
    }
}
