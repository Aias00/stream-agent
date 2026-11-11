package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.util.Locale;

/** Preserve indexes already installed by the former repeatable migrations on H2 or MySQL. */
public class V98__feature_indexes extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var db = context.getConnection();
        index(db, "agent_account_work", "account_work_owner", "tenant_id,user_id,work_id");
        index(
                db,
                "agent_application_schedule",
                "idx_application_schedule_due",
                "client_id,next_run_at");
        index(
                db,
                "agent_application_schedule_run",
                "idx_application_schedule_history",
                "client_id,finished_at");
        index(
                db,
                "agent_application_schedule",
                "idx_application_schedule_wheel_scan",
                "enabled,next_run_at");
        index(db, "agent_model_route_call", "idx_model_route_run", "session_id,run_id,admitted_at");
        index(db, "agent_router_call", "router_calls_account", "account_hash,started_at");
    }

    private static void index(Connection db, String table, String name, String columns)
            throws Exception {
        var metadata = db.getMetaData();
        String lookup =
                metadata.storesUpperCaseIdentifiers() ? table.toUpperCase(Locale.ROOT) : table;
        try (var rows =
                metadata.getIndexInfo(db.getCatalog(), db.getSchema(), lookup, false, false)) {
            while (rows.next()) if (name.equalsIgnoreCase(rows.getString("INDEX_NAME"))) return;
        }
        try (var sql = db.createStatement()) {
            sql.execute("CREATE INDEX " + name + " ON " + table + "(" + columns + ")");
        }
    }
}
