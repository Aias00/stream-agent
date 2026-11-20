package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.infrastructure.observability.WorkerObservations.Stage.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.observability.WorkerObservations;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.concurrent.CancellationException;

class WorkerObservationsTest {
    @Test
    void traceInitializationFailuresAttemptFencedFailurePersistenceWithoutStartingModels() {
        var store = org.mockito.Mockito.mock(DurableStore.class);
        var telemetry =
                org.mockito.Mockito.mock(
                        org.streamagent.infrastructure.observability.ExecutionTelemetry.class);
        var run =
                new DurableStore.Run(
                        "run",
                        "session",
                        "command",
                        "RUNNING",
                        "text",
                        new byte[0],
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        org.mockito.Mockito.when(store.candidates()).thenReturn(java.util.List.of("run"));
        // A real claim changes CREATED to RUNNING; immediate slot refill cannot
        // claim the same execution again after failure persistence is attempted.
        org.mockito.Mockito.when(store.claim("run", "worker", 10000))
                .thenReturn(run)
                .thenReturn(null);
        org.mockito.Mockito.when(store.traceParent("run"))
                .thenThrow(new IllegalStateException("private exception text"));
        var worker =
                new org.streamagent.worker.execution.RunWorker(
                        store,
                        org.mockito.Mockito.mock(org.streamagent.domain.model.Models.class),
                        org.mockito.Mockito.mock(
                                org.streamagent.infrastructure.output.AudioStorage.class),
                        10000,
                        telemetry,
                        "worker",
                        0,
                        1,
                        org.mockito.Mockito.mock(
                                org.streamagent.domain.context.ContextService.class),
                        org.mockito.Mockito.mock(org.streamagent.worker.tools.AgentTools.class),
                        org.mockito.Mockito.mock(org.streamagent.worker.model.ModelBudget.class));
        try {
            worker.start();
            worker.poll();
            org.mockito.Mockito.verify(telemetry, org.mockito.Mockito.timeout(2000))
                    .event("worker.execution", "error");
            org.mockito.Mockito.verify(store, org.mockito.Mockito.timeout(2000))
                    .fail(
                            org.mockito.Mockito.eq(run),
                            org.mockito.ArgumentMatchers.<Throwable>argThat(
                                    e ->
                                            e instanceof IllegalStateException
                                                    && "private exception text"
                                                            .equals(e.getMessage())));
            org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).recoverExpired();
        } finally {
            worker.close();
        }
    }

    @Test
    void stagesPreserveResultsAndFailuresWithoutIdentityOrExceptionLabels() {
        var meters = new SimpleMeterRegistry();
        try {
            var observations = new WorkerObservations(meters);
            assertEquals("result", observations.measure(CONTEXT, () -> "result"));
            var failure = new IllegalStateException("secret tenant body");
            assertSame(
                    failure,
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    observations.measure(
                                            OUTPUT,
                                            () -> {
                                                throw failure;
                                            })));
            assertThrows(
                    CancellationException.class,
                    () ->
                            observations.measure(
                                    AUTHORIZATION,
                                    () -> {
                                        throw new CancellationException("private");
                                    }));
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "context", "outcome", "success")
                            .timer()
                            .count());
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "output", "outcome", "error")
                            .timer()
                            .count());
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "authorization", "outcome", "cancelled")
                            .timer()
                            .count());
            assertTrue(
                    meters.getMeters().stream()
                            .allMatch(
                                    m ->
                                            m.getId().getTags().stream()
                                                    .allMatch(
                                                            t ->
                                                                    t.getKey().equals("stage")
                                                                            || t.getKey()
                                                                                    .equals(
                                                                                            "outcome"))));
        } finally {
            meters.close();
        }
    }

    @Test
    void nestedTransactionsUseOneConnectionAndCommitObservationDoesNotCountRollback() {
        var meters = new SimpleMeterRegistry();
        try (var source = new HikariDataSource()) {
            source.setJdbcUrl("jdbc:h2:mem:worker-observations-" + java.util.UUID.randomUUID());
            source.setUsername("sa");
            source.setMaximumPoolSize(1);
            source.setMinimumIdle(1);
            source.setConnectionTimeout(300);
            var db = new JdbcTemplate(source);
            db.execute("CREATE TABLE sample(value_id INT)");
            var store =
                    new DurableStore(
                            db,
                            new TransactionTemplate(new DataSourceTransactionManager(source)),
                            new ObjectMapper());
            ReflectionTestUtils.setField(store, "observations", new WorkerObservations(meters));
            store.transaction(
                    () -> store.transaction(() -> db.update("INSERT INTO sample VALUES(1)")));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM sample", Integer.class));
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "commit", "outcome", "success")
                            .timer()
                            .count());
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            store.transaction(
                                    () -> {
                                        db.update("INSERT INTO sample VALUES(2)");
                                        throw new IllegalStateException();
                                    }));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM sample", Integer.class));
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "commit", "outcome", "success")
                            .timer()
                            .count());
            assertEquals(0, source.getHikariPoolMXBean().getActiveConnections());
        } finally {
            meters.close();
        }
    }

    @Test
    void successfulClaimRecordsDatabaseQueueTimeOnceAndPreservesFencing() {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var accepted = f.store.accept(binding, DurableStoreTest.command(1, "work"));
            ReflectionTestUtils.setField(f.store, "observations", new WorkerObservations(meters));
            var claimed = f.store.claim(accepted.runId(), "worker", 10000);
            assertNotNull(claimed);
            assertTrue(claimed.createdAt() > 0);
            assertTrue(claimed.startedAt() >= claimed.createdAt());
            assertNull(f.store.claim(accepted.runId(), "other-worker", 10000));
            assertEquals(
                    1,
                    meters.get("agent.worker.phase")
                            .tags("stage", "queue", "outcome", "success")
                            .timer()
                            .count());
            assertTrue(f.store.active(claimed));
        } finally {
            meters.close();
        }
    }
}
