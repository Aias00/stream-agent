package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.UUID;
import java.util.stream.Stream;

class ApiPlatformMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v35PreservesExistingSessionsRunsAndCredentials(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("34").load().migrate();
            var credentials = f.store.create("before_api");
            String run = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at)"
                        + " VALUES(?,?,?,'CREATED','legacy input','',10,10)",
                    run,
                    credentials.session_id(),
                    UUID.randomUUID().toString());
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            assertEquals(
                    "CHAT",
                    f.db.queryForObject(
                            "SELECT execution_kind FROM agent_session WHERE session_id=?",
                            String.class,
                            credentials.session_id()));
            assertEquals("legacy input", f.store.run(run).text());
            f.store.authenticate(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id());
            assertNotNull(f.store.claim(run, "legacy-worker", 60000));
            assertEquals(
                    0, f.db.queryForObject("SELECT COUNT(*) FROM agent_api_client", Integer.class));
        }
    }
}
