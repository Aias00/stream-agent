package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class DurableStepStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    record Step(String status, long started, long updated, long finished) {}

    static Step step(DurableStoreTest.Fixture fixture, DurableStore.Run run, String key) {
        return fixture.db.queryForObject(
                "SELECT status,started_at,updated_at,finished_at FROM agent_step WHERE run_id=? AND"
                        + " step_key=?",
                (row, index) ->
                        new Step(row.getString(1), row.getLong(2), row.getLong(3), row.getLong(4)),
                run.id(),
                key);
    }

    static DurableStore.Run run(DurableStoreTest.Fixture fixture, String owner) {
        var binding = DurableStoreTest.bind(fixture.store);
        return fixture.store.claim(
                fixture.store
                        .accept(binding, DurableStoreTest.command(1, "concurrent steps"))
                        .runId(),
                owner,
                60000);
    }

    @ParameterizedTest
    @MethodSource("databases")
    @Timeout(60)
    void concurrentFirstStepsForDifferentSessionsCommitWithoutDeadlocks(String backend)
            throws Exception {
        try (var fixture = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            int count = 12;
            var runs = new ArrayList<DurableStore.Run>();
            for (int i = 0; i < count; i++) runs.add(run(fixture, "step-worker-" + i));
            var barrier = new CyclicBarrier(count);
            var futures = new ArrayList<Future<?>>();
            var keys = List.of("RAG", "MEMORY", "LLM", "TTS");
            for (var run : runs)
                futures.add(
                        threads.submit(
                                () -> {
                                    for (String key : keys) {
                                        // All sessions first insert the same stage concurrently,
                                        // including an empty table.
                                        barrier.await(10, TimeUnit.SECONDS);
                                        fixture.store.step(run, key, "RUNNING");
                                    }
                                    return null;
                                }));
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
            assertEquals(
                    count * keys.size(),
                    fixture.db.queryForObject("SELECT COUNT(*) FROM agent_step", Integer.class));
            for (var run : runs)
                for (String key : keys) {
                    var row = step(fixture, run, key);
                    assertEquals("RUNNING", row.status());
                    assertTrue(row.started() > 0);
                    assertTrue(row.updated() >= row.started());
                    assertEquals(0, row.finished());
                }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void updatesStepTimesWithoutReplacingTheOriginalStart(String backend) {
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var run = run(fixture, "time-worker");
            fixture.store.step(run, "RAG", "RUNNING");
            var started = step(fixture, run, "RAG");
            assertTrue(started.started() > 0);
            assertTrue(started.updated() >= started.started());
            assertEquals(0, started.finished());
            for (int i = 0; i < 3; i++) fixture.store.step(run, "RAG", "RUNNING");
            assertEquals(started.started(), step(fixture, run, "RAG").started());
            assertEquals(
                    1,
                    fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_step WHERE run_id=?",
                            Integer.class,
                            run.id()));

            fixture.store.step(run, "RAG", "COMPLETED");
            var completed = step(fixture, run, "RAG");
            assertEquals("COMPLETED", completed.status());
            assertEquals(started.started(), completed.started());
            assertTrue(completed.finished() >= started.started());
            assertTrue(completed.updated() >= started.updated());
            fixture.store.step(run, "RAG", "RUNNING");
            var restarted = step(fixture, run, "RAG");
            assertEquals("RUNNING", restarted.status());
            assertEquals(started.started(), restarted.started());
            assertEquals(0, restarted.finished());
            assertTrue(restarted.updated() >= completed.updated());
            fixture.store.step(run, "RAG", "FAILED");
            var failed = step(fixture, run, "RAG");
            assertEquals("FAILED", failed.status());
            assertEquals(started.started(), failed.started());
            assertTrue(failed.finished() >= restarted.updated());
            assertTrue(failed.updated() >= restarted.updated());

            fixture.store.step(run, "MEMORY", "COMPLETED");
            var terminalFirst = step(fixture, run, "MEMORY");
            assertTrue(terminalFirst.started() > 0);
            assertTrue(terminalFirst.finished() >= terminalFirst.started());
            // Rows created before step timing was introduced initialize their missing start on
            // update.
            fixture.db.update(
                    "UPDATE agent_step SET started_at=0 WHERE run_id=? AND step_key='MEMORY'",
                    run.id());
            fixture.store.step(run, "MEMORY", "RUNNING");
            var legacy = step(fixture, run, "MEMORY");
            assertTrue(legacy.started() > 0);
            assertEquals(0, legacy.finished());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void staleExecutionEpochCannotInsertOrUpdateSteps(String backend) {
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var previous = run(fixture, "fenced-worker");
            fixture.store.step(previous, "RAG", "RUNNING");
            var original = step(fixture, previous, "RAG");
            fixture.db.update(
                    "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                    previous.id());
            var current = fixture.store.run(previous.id());
            assertEquals(previous.epoch() + 1, current.epoch());
            fixture.store.step(previous, "RAG", "COMPLETED");
            fixture.store.step(previous, "MEMORY", "RUNNING");
            assertEquals(original, step(fixture, previous, "RAG"));
            assertEquals(
                    1,
                    fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_step WHERE run_id=?",
                            Integer.class,
                            previous.id()));
            fixture.store.step(current, "RAG", "COMPLETED");
            var accepted = step(fixture, current, "RAG");
            assertEquals("COMPLETED", accepted.status());
            assertEquals(original.started(), accepted.started());
            assertTrue(accepted.finished() >= original.started());
            fixture.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", current.id());
            fixture.store.step(current, "RAG", "RUNNING");
            fixture.store.step(current, "MEMORY", "RUNNING");
            assertEquals(accepted, step(fixture, current, "RAG"));
            assertEquals(
                    1,
                    fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_step WHERE run_id=?",
                            Integer.class,
                            current.id()));
        }
    }
}
