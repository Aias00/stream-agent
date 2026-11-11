package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.worker.model.ModelBudget;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

class ModelUsagePublicationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String UPDATE =
            "UPDATE agent_model_usage SET"
                + " actual_input_tokens=?,actual_output_tokens=?,cached_input_tokens=?,cache_write_input_tokens=?,cache_usage_status=?"
                + " WHERE call_id=? AND run_id=?";

    static com.fasterxml.jackson.databind.JsonNode usage(long output) {
        return JSON.createObjectNode()
                .put("prompt_tokens", output * 2)
                .put("completion_tokens", output);
    }

    @Test
    void finishAndClosePersistEachReportedVersionOnlyOnceAndIgnoreLateCallbacks() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(1, "usage")).runId(),
                            "worker",
                            60000);
            var db = spy(f.db);
            var budgets = new ModelBudget(db, f.store, new ModelSettings());
            try (var scope = budgets.open(run)) {
                var ticket = ModelBudget.reserve(1, 1, "chat");
                ticket.usage(usage(7));
                scope.flush();
                scope.flush();
                scope.finish();
                ticket.usage(usage(99));
                // A redundant cleanup UPDATE would now throw after the task has completed.
                doThrow(new IllegalStateException("unexpected duplicate usage write"))
                        .when(db)
                        .update(eq(UPDATE), any(Object[].class));
                f.store.complete(run, "done");
            }
            assertEquals("COMPLETED", f.store.run(run.id()).status());
            assertEquals(
                    14L,
                    f.db.queryForObject(
                            "SELECT actual_input_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            assertEquals(
                    7L,
                    f.db.queryForObject(
                            "SELECT actual_output_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            verify(db, times(1)).update(eq(UPDATE), any(Object[].class));
        }
    }

    @Test
    void failedFlushDoesNotMarkTheVersionPersistedAndCanBeRetried() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "usage retry"))
                                    .runId(),
                            "worker",
                            60000);
            var db = spy(f.db);
            try (var scope = new ModelBudget(db, f.store, new ModelSettings()).open(run)) {
                var ticket = ModelBudget.reserve(1, 1, "chat");
                ticket.usage(usage(3));
                doThrow(new IllegalStateException("temporary failure"))
                        .doCallRealMethod()
                        .when(db)
                        .update(eq(UPDATE), any(Object[].class));
                assertThrows(IllegalStateException.class, scope::flush);
                assertDoesNotThrow(scope::flush);
            }
            assertEquals(
                    6L,
                    f.db.queryForObject(
                            "SELECT actual_input_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            verify(db, times(2)).update(eq(UPDATE), any(Object[].class));
        }
    }

    @Test
    void closeFailureRecordsProviderUsageAndQueuesFrozenCompensation() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "close retry"))
                                    .runId(),
                            "worker",
                            60000);
            var db = spy(f.db);
            var fail = new AtomicBoolean(true);
            doAnswer(
                            call -> {
                                if (fail.get())
                                    throw new IllegalStateException("database unavailable");
                                return call.callRealMethod();
                            })
                    .when(db)
                    .update(eq(UPDATE), any(Object[].class));
            try (var retries =
                    new org.streamagent.infrastructure.persistence.ModelUsageRetries(db, meters)) {
                var budget = new ModelBudget(db, f.store, new ModelSettings());
                org.springframework.test.util.ReflectionTestUtils.setField(
                        budget, "meters", meters);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        budget, "usageRetries", retries);
                var scope = budget.open(run);
                var ticket = ModelBudget.reserve(1, 1, "chat");
                ticket.usage(usage(7));
                try {
                    assertThrows(IllegalStateException.class, scope::close);
                } finally {
                    scope.close();
                }
                assertEquals(
                        1,
                        meters.get("agent.model.usage.persistence")
                                .tag("outcome", "write_error")
                                .counter()
                                .count());
                assertEquals(
                        14,
                        meters.get("agent.model.tokens")
                                .tags("type", "actual_input", "kind", "all")
                                .counter()
                                .count());
                assertNull(meters.find("agent.model.usage.missing").counter());
                assertEquals(1, meters.get("agent.model.usage.retry.pending").gauge().value());
                fail.set(false);
                retries.retry();
                assertEquals(0, meters.get("agent.model.usage.retry.pending").gauge().value());
                assertEquals(
                        1,
                        meters.get("agent.model.usage.persistence")
                                .tag("outcome", "recovered")
                                .counter()
                                .count());
                assertEquals(
                        7L,
                        f.db.queryForObject(
                                "SELECT actual_output_tokens FROM agent_model_usage WHERE run_id=?",
                                Long.class,
                                run.id()));
            }
        } finally {
            meters.close();
        }
    }

    @Test
    void compensationHasBoundedAttemptsAndCapacity() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class)))
                .thenThrow(new IllegalStateException("database unavailable"));
        try (var retries =
                new org.streamagent.infrastructure.persistence.ModelUsageRetries(db, meters)) {
            assertTrue(retries.defer("call", "run", 2, 1));
            retries.retry();
            retries.retry();
            retries.retry();
            retries.retry();
            verify(db, times(3)).update(anyString(), any(Object[].class));
            assertEquals(
                    1,
                    meters.get("agent.model.usage.persistence")
                            .tag("outcome", "exhausted")
                            .counter()
                            .count());
            for (int i = 0; i < 1024; i++) assertTrue(retries.defer("call-" + i, "run", 2, 1));
            assertFalse(retries.defer("overflow", "run", 2, 1));
        } finally {
            meters.close();
        }
    }

    @Test
    void concurrentUsageCallbacksNeverPersistAHalfPublishedPair() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "usage race"))
                                    .runId(),
                            "worker",
                            60000);
            try (var scope = new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                var ticket = ModelBudget.reserve(1, 1, "chat");
                var stop = new AtomicBoolean();
                var started = new CountDownLatch(1);
                Future<?> writer =
                        threads.submit(
                                () -> {
                                    long value = 1;
                                    while (!stop.get()) {
                                        ticket.usage(usage(value++));
                                        started.countDown();
                                        java.util.concurrent.locks.LockSupport.parkNanos(100000);
                                    }
                                });
                try {
                    assertTrue(started.await(2, TimeUnit.SECONDS));
                    for (int i = 0; i < 100; i++) {
                        scope.flush();
                        var pair =
                                f.db.queryForMap(
                                        "SELECT actual_input_tokens,actual_output_tokens FROM"
                                                + " agent_model_usage WHERE run_id=?",
                                        run.id());
                        assertNotNull(pair.get("actual_output_tokens"));
                        assertEquals(
                                ((Number) pair.get("actual_output_tokens")).longValue() * 2,
                                ((Number) pair.get("actual_input_tokens")).longValue());
                    }
                    scope.finish();
                } finally {
                    stop.set(true);
                    writer.get(5, TimeUnit.SECONDS);
                }
            }
        }
    }
}
