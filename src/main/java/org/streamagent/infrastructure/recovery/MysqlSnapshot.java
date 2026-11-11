package org.streamagent.infrastructure.recovery;

import static org.streamagent.infrastructure.recovery.RecoveryFiles.*;

import org.flywaydb.core.Flyway;
import org.streamagent.proto.ServerEvent;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

final class MysqlSnapshot {
    record Table(String name, long rows, String sha256) {}

    record Blob(String name, long bytes, String sha256) {}

    private MysqlSnapshot() {}

    static List<String> tables(Connection connection) throws Exception {
        var tables = new ArrayList<String>();
        try (var query =
                        connection.prepareStatement(
                                "SELECT table_name,engine,table_type FROM information_schema.tables"
                                        + " WHERE table_schema=DATABASE() ORDER BY table_name");
                var rows = query.executeQuery()) {
            while (rows.next()) {
                String name = RecoveryConnection.name(rows.getString(1));
                if (!(name.startsWith("agent_") || name.equals("flyway_schema_history"))
                        || !"InnoDB".equals(rows.getString(2))
                        || !"BASE TABLE".equals(rows.getString(3)))
                    throw new Failure("unsupported_database_object");
                tables.add(name);
            }
        }
        for (String kind : List.of("triggers", "routines", "events"))
            try (var query =
                            connection.prepareStatement(
                                    "SELECT COUNT(*) FROM information_schema."
                                            + kind
                                            + " WHERE "
                                            + (kind.equals("triggers")
                                                    ? "trigger_schema"
                                                    : kind.equals("routines")
                                                            ? "routine_schema"
                                                            : "event_schema")
                                            + "=DATABASE()");
                    var rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(1) != 0) throw new Failure("unsupported_database_object");
            }
        if (!new TreeSet<>(tables).equals(Inventory.TABLES))
            throw new Failure("complete_matching_application_schema_required");
        return List.copyOf(tables);
    }

    /**
     * Derive the complete application inventory from the same migrations, not from the backup
     * user's visibility.
     */
    private static final class Inventory {
        static final Set<String> TABLES = load();

        private static Set<String> load() {
            try (var connection =
                    DriverManager.getConnection(
                            "jdbc:h2:mem:recovery_inventory_" + UUID.randomUUID() + ";MODE=MySQL",
                            "sa",
                            "")) {
                var source =
                        new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                                connection, true);
                Flyway.configure().dataSource(source).load().migrate();
                var names = new TreeSet<String>();
                try (var query = connection.createStatement();
                        var rows =
                                query.executeQuery(
                                        "SELECT table_name FROM information_schema.tables WHERE"
                                                + " table_schema='PUBLIC'")) {
                    while (rows.next()) names.add(rows.getString(1).toLowerCase(Locale.ROOT));
                }
                return Collections.unmodifiableSet(names);
            } catch (Exception ex) {
                throw new IllegalStateException("application recovery inventory unavailable", ex);
            }
        }
    }

    static String validate(RecoveryConnection config, String database) throws Exception {
        // Use the already configured TLS/cursor properties rather than creating a weaker validation
        // connection.
        try (var connection = config.open(database)) {
            var source =
                    new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                            connection, true);
            var flyway = Flyway.configure().dataSource(source).load();
            flyway.validate();
            var info = flyway.info();
            if (info.current() == null
                    || info.pending().length != 0
                    || Arrays.stream(info.all())
                            .anyMatch(m -> m.getState().name().startsWith("FUTURE")))
                throw new Failure("matching_application_schema_required");
            return info.current().getVersion().getVersion();
        }
    }

    static List<Table> fingerprint(Connection connection, List<String> tables) throws Exception {
        var result = new ArrayList<Table>();
        for (String table : tables) {
            if (table.equals(RecoveryState.TABLE)) continue;
            var keys = new TreeMap<Short, String>();
            try (var rows =
                    connection.getMetaData().getPrimaryKeys(connection.getCatalog(), null, table)) {
                while (rows.next())
                    keys.put(
                            rows.getShort("KEY_SEQ"),
                            RecoveryConnection.name(rows.getString("COLUMN_NAME")));
            }
            if (keys.isEmpty()) throw new Failure("table_primary_key_required");
            var hash = digest();
            long count = 0;
            try (var query =
                    connection.prepareStatement(
                            "SELECT * FROM `"
                                    + table
                                    + "` ORDER BY "
                                    + String.join(
                                            ",",
                                            keys.values().stream()
                                                    .map(key -> "`" + key + "`")
                                                    .toList()),
                            ResultSet.TYPE_FORWARD_ONLY,
                            ResultSet.CONCUR_READ_ONLY)) {
                query.setFetchSize(16);
                try (var rows = query.executeQuery()) {
                    var metadata = rows.getMetaData();
                    int columns = metadata.getColumnCount();
                    for (int column = 1; column <= columns; column++) {
                        hash.update(
                                metadata.getColumnName(column).getBytes(StandardCharsets.UTF_8));
                        number(hash, metadata.getColumnType(column));
                    }
                    while (rows.next()) {
                        count++;
                        for (int column = 1; column <= columns; column++)
                            try (var input = cell(rows, metadata, column)) {
                                if (input == null) {
                                    number(hash, -1);
                                    continue;
                                }
                                var cell =
                                        copy(input, OutputStream.nullOutputStream(), DEFAULT_LIMIT);
                                number(hash, cell.bytes());
                                hash.update(HexFormat.of().parseHex(cell.sha256()));
                            }
                    }
                }
            }
            result.add(new Table(table, count, hex(hash)));
        }
        return List.copyOf(result);
    }

    private static InputStream cell(ResultSet rows, ResultSetMetaData metadata, int column)
            throws SQLException {
        return switch (metadata.getColumnType(column)) {
            case Types.BINARY,
                    Types.VARBINARY,
                    Types.LONGVARBINARY,
                    Types.BLOB,
                    Types.CHAR,
                    Types.VARCHAR,
                    Types.LONGVARCHAR,
                    Types.CLOB,
                    Types.NCHAR,
                    Types.NVARCHAR,
                    Types.LONGNVARCHAR,
                    Types.NCLOB ->
                    rows.getBinaryStream(column);
            default -> {
                String value = rows.getString(column);
                yield value == null
                        ? null
                        : new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    static void lock(Connection connection, List<String> tables) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute(
                    "LOCK TABLES "
                            + String.join(
                                    ",",
                                    tables.stream().map(table -> "`" + table + "` READ").toList()));
        }
    }

    static void foreignKeys(Connection connection) throws Exception {
        record Key(String child, String parent, List<String> columns, List<String> referenced) {}
        var keys = new LinkedHashMap<String, Key>();
        try (var query =
                        connection.prepareStatement(
                                "SELECT"
                                    + " constraint_name,table_name,referenced_table_name,column_name,referenced_column_name,referenced_table_schema"
                                    + " FROM information_schema.key_column_usage WHERE"
                                    + " table_schema=DATABASE() AND referenced_table_name IS NOT"
                                    + " NULL ORDER BY table_name,constraint_name,ordinal_position");
                var rows = query.executeQuery()) {
            while (rows.next()) {
                if (!connection.getCatalog().equals(rows.getString(6)))
                    throw new Failure("cross_database_foreign_key");
                String id = rows.getString(2) + ":" + rows.getString(1);
                var key =
                        keys.computeIfAbsent(
                                id,
                                ignored ->
                                        new Key(
                                                uncheckedName(rows, 2),
                                                uncheckedName(rows, 3),
                                                new ArrayList<>(),
                                                new ArrayList<>()));
                key.columns().add(RecoveryConnection.name(rows.getString(4)));
                key.referenced().add(RecoveryConnection.name(rows.getString(5)));
            }
        }
        for (var key : keys.values()) {
            var nonNull =
                    key.columns().stream().map(column -> "c.`" + column + "` IS NOT NULL").toList();
            var join = new ArrayList<String>();
            for (int i = 0; i < key.columns().size(); i++)
                join.add("p.`" + key.referenced().get(i) + "`=c.`" + key.columns().get(i) + "`");
            try (var query = connection.createStatement();
                    var rows =
                            query.executeQuery(
                                    "SELECT COUNT(*) FROM `"
                                            + key.child()
                                            + "` c WHERE "
                                            + String.join(" AND ", nonNull)
                                            + " AND NOT EXISTS (SELECT 1 FROM `"
                                            + key.parent()
                                            + "` p WHERE "
                                            + String.join(" AND ", join)
                                            + ")")) {
                rows.next();
                if (rows.getLong(1) != 0) throw new Failure("foreign_key_integrity_failure");
            }
        }
    }

    private static String uncheckedName(ResultSet rows, int column) {
        try {
            return RecoveryConnection.name(rows.getString(column));
        } catch (Exception ex) {
            throw new IllegalStateException("invalid schema identifier");
        }
    }

    static void events(Connection connection, Map<String, Blob> blobs) throws Exception {
        events(connection, blobs, () -> {});
    }

    @FunctionalInterface
    interface Checkpoint {
        void check() throws Exception;
    }

    static void events(Connection connection, Map<String, Blob> blobs, Checkpoint checkpoint)
            throws Exception {
        String sql =
                "SELECT"
                    + " agent_session.session_id,agent_session.event_floor,agent_session.server_seq,agent_event.event_id,agent_event.server_seq,agent_event.event_payload"
                    + " FROM agent_session LEFT JOIN agent_event ON"
                    + " agent_event.session_id=agent_session.session_id ORDER BY"
                    + " agent_session.session_id,agent_event.server_seq";
        try (var query =
                connection.prepareStatement(
                        sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            query.setFetchSize(16);
            String session = null;
            long next = 0, high = 0;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    checkpoint.check();
                    String current = rows.getString(1);
                    if (!current.equals(session)) {
                        if (session != null && next != high + 1)
                            throw new Failure("output_log_gap");
                        session = current;
                        next = rows.getLong(2) + 1;
                        high = rows.getLong(3);
                        if (next < 1 || high < next - 1)
                            throw new Failure("invalid_output_watermark");
                    }
                    String eventId = rows.getString(4);
                    if (eventId == null) continue;
                    if (rows.getLong(5) != next++) throw new Failure("output_log_gap");
                    ServerEvent event;
                    try (var input = rows.getBinaryStream(6)) {
                        event = ServerEvent.parseFrom(input);
                    }
                    if (!event.getSessionId().equals(session)
                            || !event.getEventId().equals(eventId)
                            || event.getServerSeq() != rows.getLong(5))
                        throw new Failure("output_payload_mismatch");
                    if (!event.getAudioRef().isEmpty()) {
                        var blob = blobs.get("audio/" + event.getAudioRef());
                        if (blob == null
                                || !event.getAudioRef().equals(event.getAudioSha256() + ".pcm")
                                || !blob.sha256().equals(event.getAudioSha256())
                                || blob.bytes() != event.getAudioLength())
                            throw new Failure("audio_reference_integrity_failure");
                    }
                }
            }
            if (session != null && next != high + 1) throw new Failure("output_log_gap");
        }
    }

    static Map<String, Integer> quarantine(
            Connection connection, String backupId, String recoveryId) throws Exception {
        connection.setAutoCommit(false);
        try (var sql = connection.createStatement()) {
            long at;
            try (var rows =
                    sql.executeQuery(
                            "SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) AS"
                                    + " DECIMAL(20,3))*1000")) {
                rows.next();
                at = rows.getLong(1);
            }
            var counts = new LinkedHashMap<String, Integer>();
            counts.put(
                    "runs",
                    sql.executeUpdate(
                            "UPDATE agent_run SET"
                                + " status='RECOVERY_REQUIRED',execution_epoch=execution_epoch+1,owner_id=NULL,lease_until=0,finished_at="
                                    + at
                                    + ",updated_at="
                                    + at
                                    + " WHERE status IN ('CREATED','RUNNING')"));
            counts.put(
                    "tools",
                    sql.executeUpdate(
                            "UPDATE agent_tool_call SET"
                                + " status='UNKNOWN',error_code='database_restored',finished_at="
                                    + at
                                    + " WHERE status='STARTED'"));
            counts.put(
                    "steps",
                    sql.executeUpdate(
                            "UPDATE agent_step SET status='RECOVERY_REQUIRED',finished_at="
                                    + at
                                    + ",updated_at="
                                    + at
                                    + " WHERE status='RUNNING'"));
            counts.put(
                    "connections",
                    sql.executeUpdate(
                            "UPDATE agent_session SET"
                                + " connection_epoch=connection_epoch+1,connection_lease_until=0,identity_expires_at=-1,token_hash=''"));
            counts.put("logins", sql.executeUpdate("UPDATE agent_login_session SET revoked=1"));
            counts.put(
                    "invitations",
                    sql.executeUpdate(
                            "UPDATE agent_user_account SET"
                                + " invitation_hash=NULL,invitation_expires=0 WHERE invitation_hash"
                                + " IS NOT NULL"));
            // Database ownership loss does not prove that a remote physical container stopped.
            // Keep its original fenced permit charged until the independent journal confirms
            // cleanup.
            sql.executeUpdate(
                    "DELETE FROM agent_tool_permit WHERE NOT EXISTS (SELECT 1 FROM"
                        + " agent_sandbox_execution e WHERE e.call_id=agent_tool_permit.call_id AND"
                        + " e.status<>'CLEANED')");
            sql.executeUpdate("UPDATE agent_tool_permit SET release_requested=1");
            for (String table :
                    List.of(
                            "agent_login_token",
                            "agent_oidc_flow",
                            "agent_output_maintenance",
                            "agent_output_active",
                            "agent_output_projection_scope"))
                sql.executeUpdate("DELETE FROM " + table);
            try (var update =
                    connection.prepareStatement(
                            "UPDATE "
                                    + RecoveryState.TABLE
                                    + " SET quarantined=1,backup_id=?,recovery_id=?,restored_at=?"
                                    + " WHERE state_id=1")) {
                update.setString(1, backupId);
                update.setString(2, recoveryId);
                update.setLong(3, at);
                update.executeUpdate();
            }
            connection.commit();
            return Map.copyOf(counts);
        } catch (Exception ex) {
            connection.rollback();
            throw ex;
        } finally {
            connection.setAutoCommit(true);
        }
    }
}
