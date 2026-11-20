package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.worker.model.ModelBudget;

import java.util.stream.Stream;

class EngineUsageAccountingTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void missingUsageSurvivesCrashAndLateEpochCannotChangeAccounting(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "engine usage"))
                                    .runId(),
                            "worker",
                            60000);
            try (var scope = new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                scope.engineEvent(new EngineEvent.ModelStarted(1, "chat"), null);
                scope.engineEvent(new EngineEvent.ModelCompleted(1, "chat", 4L, 2L, 1L, 0L), null);
                scope.engineEvent(new EngineEvent.ModelStarted(2, "chat"), null);
                scope.engineEvent(new EngineEvent.ModelStarted(3, "compaction"), null);
                scope.engineEvent(
                        new EngineEvent.ModelCompleted(3, "compaction", 3L, 1L, null, null), null);
                var incomplete =
                        f.db.queryForList(
                                        "SELECT actual_input_tokens,actual_output_tokens FROM"
                                                + " agent_model_usage WHERE run_id=? AND"
                                                + " kind='ENGINE_COMPACT'",
                                        run.id())
                                .getFirst();
                assertNull(incomplete.get("actual_input_tokens"));
                assertEquals(1L, ((Number) incomplete.get("actual_output_tokens")).longValue());
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                    + " kind='ENGINE_REPORTED' AND actual_output_tokens IS NULL",
                                Integer.class,
                                run.id()));
                f.store.complete(run, "done");
                assertThrows(
                        java.util.concurrent.CancellationException.class,
                        () ->
                                scope.engineEvent(
                                        new EngineEvent.ModelCompleted(2, "chat", 99L, 99L, 0L, 0L),
                                        null));
            }
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                    + " actual_output_tokens IS NULL",
                            Integer.class,
                            run.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void overflowCannotBecomeNegativeOrKnownZero(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "engine overflow"))
                                    .runId(),
                            "worker",
                            60000);
            try (var scope = new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                scope.engineEvent(new EngineEvent.ModelStarted(1, "chat"), null);
                scope.engineEvent(
                        new EngineEvent.ModelCompleted(1, "chat", Long.MAX_VALUE, 1L, 1L, 0L),
                        null);
                assertNull(
                        f.db.queryForObject(
                                "SELECT actual_input_tokens FROM agent_model_usage WHERE run_id=?",
                                Long.class,
                                run.id()));
            }
        }
    }
}
