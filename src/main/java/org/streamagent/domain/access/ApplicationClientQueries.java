package org.streamagent.domain.access;

import java.util.*;
import org.streamagent.domain.admin.CatalogPage;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.access.ApiAccess.Client;

/** Application identity reads and keyset paging; callers own authorization and transactions. */
final class ApplicationClientQueries {
    private final JdbcTemplate db;
    private final Function<String,Set<String>> decodeStrings;
    ApplicationClientQueries(JdbcTemplate db, Function<String,Set<String>> decodeStrings) {
        this.db=db; this.decodeStrings=decodeStrings;
    }
    Client read(String id, boolean lock) {
        var rows =
                db.query(
                        "SELECT * FROM agent_api_client WHERE client_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        this::clientRow,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "CLIENT_NOT_FOUND");
        return rows.getFirst();
    }

    private Client clientRow(java.sql.ResultSet r, int index) throws java.sql.SQLException {
        return new Client(
                r.getString("client_id"),
                r.getString("name"),
                r.getString("environment"),
                r.getBoolean("enabled"),
                r.getLong("revision"),
                decodeStrings.apply(r.getString("grants_json")),
                decodeStrings.apply(r.getString("scopes_json")),
                r.getInt("max_pending"),
                r.getInt("max_running"),
                r.getInt("requests_per_minute"),
                r.getLong("daily_tokens"),
                r.getInt("max_task_seconds"));
    }

    CatalogPage<Client> page(int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        var position = CatalogPage.position(cursor, "clients", 1);
        var args = new ArrayList<Object>();
        if (position != null) args.add(position[0]);
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT * FROM agent_api_client"
                                + (position == null ? "" : " WHERE client_id>?")
                                + " ORDER BY client_id LIMIT ?",
                        this::clientRow,
                        args.toArray());
        return CatalogPage.of(rows, limit, value -> CatalogPage.cursor("clients", value.id()));
    }

}
