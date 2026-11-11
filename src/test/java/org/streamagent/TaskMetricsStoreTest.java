package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.stream.Stream;

class TaskMetricsStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void metricsFollowCommittedFencedFactsAcrossRetries(String backend) {
        var meters = new SimpleMeterRegistry();
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var store = fixture.store;
            var binding = DurableStoreTest.bind(store);
            String parent = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
            var accepted =
                    store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "text.submit",
                                    "metrics",
                                    "",
                                    null,
                                    parent));
            assertEquals(parent, store.traceParent(accepted.runId()));
            var run = store.claim(accepted.runId(), "worker", 10000);
            var output = ServerEvent.newBuilder().setType("text.delta").setText("A😀").build();
            assertTrue(store.output(run, output));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            store.transaction(
                                    () -> {
                                        store.output(run, output);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(
                    2,
                    fixture.db.queryForObject(
                            "SELECT text_characters FROM agent_run WHERE run_id=?",
                            Long.class,
                            run.id()));
            fixture.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            assertFalse(store.output(run, output));
            store.recoverExpired();
            assertEquals(
                    2,
                    fixture.db.queryForObject(
                            "SELECT text_characters FROM agent_run WHERE run_id=?",
                            Long.class,
                            run.id()));
            var retry =
                    store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    2,
                                    "run.retry",
                                    "",
                                    run.id(),
                                    null,
                                    parent));
            var next = store.claim(retry.runId(), "worker", 10000);
            store.output(next, output);
            store.complete(next, "A😀");
            var metrics = new TaskMetrics(fixture.db, meters);
            var summary = metrics.summary(binding.sessionId(), 0, Long.MAX_VALUE);
            @SuppressWarnings("unchecked")
            var groups = (List<Map<String, Object>>) summary.get("groups");
            assertEquals(
                    Set.of("COMPLETED", "RECOVERY_REQUIRED"),
                    new HashSet<>(groups.stream().map(g -> (String) g.get("status")).toList()));
            assertTrue(
                    groups.stream()
                            .allMatch(
                                    g ->
                                            ((Number) g.get("tasks")).longValue() == 1
                                                    && ((Number) g.get("text_characters"))
                                                                    .longValue()
                                                            == 2));
            assertTrue(
                    groups.stream()
                            .allMatch(g -> ((Number) g.get("finished_tasks")).longValue() == 1));
            assertTrue(
                    metrics.summary("another-session", 0, Long.MAX_VALUE)
                            .get("groups")
                            .equals(List.of()));
        } finally {
            meters.close();
        }
    }
}
