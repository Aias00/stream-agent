package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.List;
import java.util.stream.Stream;

class ModelCapacityFailurePublicationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private record Task(String id, DurableStore.Run worker) {}

    private static ApiAccess.Principal caller(ApiPlatformTest.Fixture f) {
        f.client("alpha");
        return f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
    }

    private static Task start(ApiPlatformTest.Fixture f, ApiAccess.Principal caller, String key) {
        String task = (String) f.tasks.submit(caller, key, f.request()).get("id");
        String run =
                f.base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        var worker = f.base.store.claim(run, "worker", 60000);
        assertNotNull(worker);
        return new Task(task, worker);
    }

    private static String storedCode(ApiPlatformTest.Fixture f, Task task) {
        return f.base.db.queryForObject(
                "SELECT error_code FROM agent_api_task WHERE task_id=?", String.class, task.id());
    }

    private static void assertFailure(
            ApiPlatformTest.Fixture f, ApiAccess.Principal caller, Task task, String code)
            throws Exception {
        var view = f.tasks.view(caller, task.id());
        assertEquals("FAILED", view.get("status"));
        assertEquals(code, view.get("error"));
        var result = assertThrows(ApiProblem.class, () -> f.tasks.result(caller, task.id()));
        assertEquals(409, result.status);
        assertEquals(
                "TASK_HAS_NO_RESULT",
                result.code,
                "result keeps its no-result contract; task status carries the cause");
        var subscription = f.events.open(caller, task.id(), null, false);
        try {
            var batch = f.events.read(subscription, 0);
            assertTrue(batch.terminal());
            var failed =
                    batch.events().stream()
                            .filter(event -> event.type().equals("task.failed"))
                            .toList();
            assertEquals(1, failed.size());
            assertEquals(code, failed.getFirst().data().get("error"));
        } finally {
            f.events.close(subscription);
        }
        String data =
                f.base.db.queryForObject(
                        "SELECT data_json FROM agent_api_task_event WHERE task_id=? AND"
                                + " event_type='task.failed'",
                        String.class,
                        task.id());
        assertEquals(code, ApiPlatformTest.JSON.readTree(data).path("error").asText());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void capacityFailureIsPublishedAtomicallyToTaskAndDurableEventsWithoutChangingResultContract(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f);
            var task = start(f, caller, "capacity");
            f.base.store.fail(
                    task.worker(), "MODEL_CAPACITY_EXCEEDED", "Shared model capacity rejected.");
            assertEquals("MODEL_CAPACITY_EXCEEDED", storedCode(f, task));
            assertFailure(f, caller, task, "MODEL_CAPACITY_EXCEEDED");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void staleOwnerCannotWriteErrorOrPublishAFailureForItsReplacement(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f);
            var task = start(f, caller, "stale");
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=0 WHERE run_id=?", task.worker().id());
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            var replacement = f.base.store.claim(task.worker().id(), "replacement", 60000);
            assertNotNull(replacement);
            assertTrue(replacement.epoch() > task.worker().epoch());
            f.base.store.fail(task.worker(), "MODEL_CAPACITY_EXCEEDED", "Stale owner.");
            assertNull(storedCode(f, task));
            assertEquals("RUNNING", f.tasks.view(caller, task.id()).get("status"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task.id()));
            f.base.store.fail(replacement, "MODEL_CAPACITY_EXCEEDED", "Current owner.");
            assertFailure(f, caller, task, "MODEL_CAPACITY_EXCEEDED");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rollbackDoesNotPublishAnErrorCodeWithoutTheFailedRunAndEvent(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f);
            var task = start(f, caller, "rollback");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.base.store.fail(
                                                task.worker(),
                                                "MODEL_CAPACITY_EXCEEDED",
                                                "Rolled back.");
                                        throw new IllegalStateException("rollback fixture");
                                    }));
            assertNull(storedCode(f, task));
            assertEquals("RUNNING", f.base.store.run(task.worker().id()).status());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task.id()));
            f.base.store.fail(task.worker(), "MODEL_CAPACITY_EXCEEDED", "Committed.");
            assertFailure(f, caller, task, "MODEL_CAPACITY_EXCEEDED");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void codesAreBoundedExistingCausesArePreservedAndLegacyFailureStillWorks(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f);
            var task = start(f, caller, "validation");
            for (String invalid :
                    List.of("lowercase", "PRIVATE URL https://example.test", "A".repeat(65), " "))
                assertThrows(
                        IllegalArgumentException.class,
                        () -> f.base.store.fail(task.worker(), invalid, "Invalid code."));
            assertNull(storedCode(f, task));
            assertEquals("RUNNING", f.base.store.run(task.worker().id()).status());
            f.base.db.update(
                    "UPDATE agent_api_task SET error_code='EXISTING_FAILURE' WHERE task_id=?",
                    task.id());
            f.base.store.fail(
                    task.worker(), "MODEL_CAPACITY_EXCEEDED", "Do not replace a known cause.");
            assertFailure(f, caller, task, "EXISTING_FAILURE");
            var legacy = start(f, caller, "legacy");
            f.base.store.fail(legacy.worker(), "Existing generic failure.");
            assertNull(storedCode(f, legacy));
            assertFailure(f, caller, legacy, "EXECUTION_FAILED");
            var empty = start(f, caller, "empty");
            f.base.store.fail(empty.worker(), "", "Existing generic failure.");
            assertNull(storedCode(f, empty));
            assertFailure(f, caller, empty, "EXECUTION_FAILED");
        }
    }
}
