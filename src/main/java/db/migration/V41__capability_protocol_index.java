package db.migration;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.util.ArrayList;

/** Materialize protocol selection without relying on database-specific JSON operators. */
public class V41__capability_protocol_index extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var db = context.getConnection();
        var json = new ObjectMapper();
        try (var statement = db.createStatement()) {
            statement.execute(
                    "ALTER TABLE agent_api_capability ADD protocol_version INT NOT NULL DEFAULT 1");
        }
        String id = "", version = "";
        while (true) {
            record Row(String id, String version, boolean agent) {}
            var rows = new ArrayList<Row>();
            try (var query =
                    db.prepareStatement(
                            "SELECT capability_id,version,definition_json FROM agent_api_capability"
                                + " WHERE capability_id>? OR (capability_id=? AND version>?) ORDER"
                                + " BY capability_id,version LIMIT 256")) {
                query.setString(1, id);
                query.setString(2, id);
                query.setString(3, version);
                try (var result = query.executeQuery()) {
                    while (result.next())
                        rows.add(
                                new Row(
                                        result.getString(1),
                                        result.getString(2),
                                        json.readTree(result.getString(3))
                                                .hasNonNull("agentTaskPolicy")));
                }
            }
            if (rows.isEmpty()) break;
            try (var update =
                    db.prepareStatement(
                            "UPDATE agent_api_capability SET protocol_version=2 WHERE"
                                    + " capability_id=? AND version=?")) {
                for (var row : rows)
                    if (row.agent()) {
                        update.setString(1, row.id());
                        update.setString(2, row.version());
                        update.addBatch();
                    }
                update.executeBatch();
            }
            id = rows.getLast().id();
            version = rows.getLast().version();
        }
        try (var statement = db.createStatement()) {
            statement.execute(
                    "CREATE INDEX api_capability_protocol ON"
                            + " agent_api_capability(protocol_version,capability_id,version)");
        }
    }
}
