package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Explicitly selected origin-only suite: all inherited ledger tests run on a fresh disposable MySQL
 * database, including concurrent transactions, rollback, revocation and restart fencing. The host
 * runner verifies the exact owned container and dynamically allocated loopback port before
 * supplying this URL. Never uses MYSQL_TEST_URL or application database settings. The name
 * deliberately excludes this suite from ordinary offline test discovery.
 */
class EngineHostPoolMySqlQualification extends EngineHostPoolStoreTest {
    /** Independently exports real history before the disposable schema is dropped. */
    @Test
    void completeMigrationHistoryMatchesEveryShippedMigration() throws Exception {
        Path proof = Path.of(System.getenv("EP_MYSQL_FLYWAY_PROOF"));
        assertFalse(Files.exists(proof), "proof must be new for this invocation");
        var expectedTypes = new TreeMap<Integer, String>();
        for (String dir :
                new String[] {"src/main/resources/db/migration", "src/main/java/db/migration"}) {
            try (var paths = Files.list(Path.of(dir))) {
                paths.map(p -> p.getFileName().toString())
                        .filter(n -> n.matches("V[0-9]+__.*\\.(sql|java)"))
                        .forEach(
                                n -> {
                                    int version = Integer.parseInt(n.substring(1, n.indexOf("__")));
                                    assertNull(
                                            expectedTypes.put(
                                                    version, n.endsWith(".sql") ? "SQL" : "JDBC"));
                                });
            }
        }
        var expected = new TreeSet<>(expectedTypes.keySet());
        assertEquals(1, expected.first());
        assertEquals(128, expected.last());
        try (var x = fixture()) {
            var rows =
                    x.f.db.queryForList(
                            "SELECT installed_rank,version,description,type,script,checksum,success"
                                    + " FROM flyway_schema_history ORDER BY installed_rank");
            var actual = new TreeSet<Integer>();
            for (var row : rows) {
                int version = Integer.parseInt(row.get("version").toString());
                assertEquals(expectedTypes.get(version), row.get("type"));
                assertEquals(Boolean.TRUE, row.get("success"));
                assertTrue(actual.add(Integer.parseInt(row.get("version").toString())));
                if ("SQL".equals(row.get("type"))) assertNotNull(row.get("checksum"));
            }
            assertEquals(expected, actual, "no missing, synthetic or extra migration history");
            assertEquals(expected.size(), rows.size());
            var value = new LinkedHashMap<String, Object>();
            value.put("version", x.f.db.queryForObject("SELECT VERSION()", String.class));
            value.put("schema", x.f.db.queryForObject("SELECT DATABASE()", String.class));
            value.put("success_count", rows.size());
            value.put("min_version", actual.first().toString());
            value.put("max_version", actual.last().toString());
            value.put("shipped_versions", expected);
            value.put("history", rows);
            Files.writeString(
                    proof,
                    new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(value)
                            + "\n");
        }
    }

    @Override
    Fixture fixture(int hosts, int slots, int tasks) {
        String url = System.getenv("EP_OWNED_MYSQL_URL");
        if (url == null
                || !url.matches(
                        "jdbc:mysql://127\\.0\\.0\\.1:[0-9]{1,5}/mysql\\?allowPublicKeyRetrieval=true&useSSL=false")
                || !System.getenv().getOrDefault("EP_OWNED_MYSQL_ID", "").matches("[a-f0-9]{64}"))
            throw new IllegalStateException("exact owned disposable MySQL endpoint required");
        return new Fixture(url, hosts, slots, tasks);
    }
}
