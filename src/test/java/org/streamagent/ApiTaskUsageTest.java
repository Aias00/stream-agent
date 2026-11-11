package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.ApiProblem;

import java.util.stream.Stream;

class ApiTaskUsageTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void usageIsScopedAndDistinguishesPartialFromComplete(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            var creator = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(creator, "usage", f.request()).get("id");
            var row =
                    f.base.db.queryForMap(
                            "SELECT run_id,session_id FROM agent_api_task WHERE task_id=?", id);
            var empty = f.tasks.taskUsage(caller, id, 1);
            assertEquals(false, empty.get("complete"));
            assertNull(empty.get("total_tokens"));
            for (int i = 0; i < 2; i++)
                f.base.db.update(
                        "INSERT INTO"
                            + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,actual_input_tokens,actual_output_tokens,created_at)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                        java.util.UUID.randomUUID().toString(),
                        row.get("run_id"),
                        row.get("session_id"),
                        i,
                        "chat",
                        100,
                        1000,
                        i == 0 ? 10L : null,
                        i == 0 ? 20L : null,
                        1L);
            var partial = f.tasks.taskUsage(caller, id, 1);
            assertEquals(2L, partial.get("model_calls"));
            assertEquals(1L, partial.get("missing_usage_calls"));
            assertEquals(30L, partial.get("known_total_tokens"));
            assertNull(partial.get("total_tokens"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.taskUsage(other, id, 1)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.taskUsage(caller, id, 2)).status);
            f.base.db.update(
                    "UPDATE agent_model_usage SET actual_input_tokens=5,actual_output_tokens=7"
                            + " WHERE run_id=? AND actual_input_tokens IS NULL",
                    row.get("run_id"));
            assertEquals(false, f.tasks.taskUsage(caller, id, 1).get("complete"));
            f.base.store.complete(
                    f.base.store.claim((String) row.get("run_id"), "worker", 60000),
                    "{\"answer\":\"ok\"}");
            var done = f.tasks.taskUsage(caller, id, 1);
            assertEquals(true, done.get("complete"));
            assertEquals(42L, done.get("total_tokens"));
            assertEquals(15L, done.get("input_tokens"));
            assertEquals(27L, done.get("output_tokens"));
        }
    }
}
