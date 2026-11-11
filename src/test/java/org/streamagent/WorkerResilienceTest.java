package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.AgentTools;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class WorkerResilienceTest {
    @Test
    void startupScansWithoutHttpAndScheduledScanRetriesStartupFailure() throws Exception {
        var store = mock(DurableStore.class);
        var scanned = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(store.recoverExpired(32, 250, 2))
                .thenAnswer(
                        invocation -> {
                            scanned.countDown();
                            if (calls.getAndIncrement() == 0)
                                throw new IllegalStateException("temporarily unavailable");
                            return 0;
                        });
        var worker =
                new RunWorker(
                        store,
                        mock(Models.class),
                        mock(AudioStorage.class),
                        10000,
                        mock(ExecutionTelemetry.class),
                        "worker",
                        0,
                        1,
                        mock(ContextService.class),
                        mock(AgentTools.class),
                        mock(ModelBudget.class));
        try {
            worker.start();
            assertTrue(scanned.await(5, TimeUnit.SECONDS));
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(2))
                    .until(
                            () ->
                                    !((java.util.concurrent.atomic.AtomicBoolean)
                                                    ReflectionTestUtils.getField(
                                                            worker, "recovering"))
                                            .get());
            worker.recover();
            verify(store, times(2)).recoverExpired(32, 250, 2);
        } finally {
            worker.close();
        }
    }

    static final class Running implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final CountDownLatch entered = new CountDownLatch(3), release = new CountDownLatch(1);
        final List<DurableStore.Run> runs = List.of(run("a"), run("b"), run("c"));
        final RunWorker worker;

        static DurableStore.Run run(String id) {
            return new DurableStore.Run(
                    id,
                    "session-" + id,
                    "command-" + id,
                    "RUNNING",
                    "text",
                    new byte[0],
                    "",
                    1,
                    "worker",
                    Long.MAX_VALUE);
        }

        Running(long drainMs) throws Exception {
            var budget = mock(ModelBudget.class);
            when(telemetry.open(anyString(), any(), anyMap()))
                    .thenReturn(mock(ExecutionTelemetry.Scope.class));
            when(store.candidates()).thenReturn(runs.stream().map(DurableStore.Run::id).toList());
            for (var run : runs) {
                when(store.claim(run.id(), "worker", 10000)).thenReturn(run, null);
                when(store.active(run)).thenReturn(true);
                when(store.beginExecution(run)).thenReturn(true);
            }
            when(budget.open(any()))
                    .thenAnswer(
                            call -> {
                                entered.countDown();
                                release.await(10, TimeUnit.SECONDS);
                                throw new CancellationException();
                            });
            worker =
                    new RunWorker(
                            store,
                            mock(Models.class),
                            mock(AudioStorage.class),
                            10000,
                            telemetry,
                            "worker",
                            drainMs,
                            3,
                            mock(ContextService.class),
                            mock(AgentTools.class),
                            budget);
            ReflectionTestUtils.setField(worker, "renewMs", 9000L);
            worker.start();
            worker.poll();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        }

        public void close() {
            release.countDown();
            worker.close();
        }
    }

    @Test
    void oneRenewalFailureDoesNotSkipOtherRuns() throws Exception {
        try (var f = new Running(0)) {
            var calls = new AtomicInteger();
            when(f.store.renew(any(), eq(10000L)))
                    .thenAnswer(
                            call -> {
                                if (calls.getAndIncrement() == 0)
                                    throw new IllegalStateException("database unavailable");
                                return true;
                            });
            assertDoesNotThrow(f.worker::renew);
            for (var run : f.runs) verify(f.store, timeout(2000)).renew(run, 10000);
            verify(f.telemetry, timeout(2000)).event("worker.renew", "error");
        }
    }

    @Test
    void shutdownAlwaysClosesAdmissionAndExecutorWhenRenewalsFail() throws Exception {
        try (var f = new Running(25)) {
            when(f.store.renew(any(), anyLong()))
                    .thenThrow(new IllegalStateException("database unavailable"));
            assertDoesNotThrow(f.worker::close);
            assertFalse(f.worker.isRunning());
            assertTrue(
                    ((ExecutorService) ReflectionTestUtils.getField(f.worker, "threads"))
                            .isShutdown());
            clearInvocations(f.store);
            f.worker.poll();
            verify(f.store, never()).candidates();
        }
    }

    @Test
    void blockedRenewalDoesNotDelayOtherRunsAndDoesNotOverlapItself() throws Exception {
        try (var f = new Running(0)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(f.store.renew(any(), anyLong())).thenReturn(true);
            when(f.store.renew(f.runs.getFirst(), 10000))
                    .thenAnswer(
                            call -> {
                                entered.countDown();
                                release.await(5, TimeUnit.SECONDS);
                                return true;
                            });
            try {
                f.worker.renew();
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (var run : f.runs.subList(1, 3))
                    verify(f.store, timeout(1000)).renew(run, 10000);
                f.worker.renew();
                verify(f.store, times(1)).renew(f.runs.getFirst(), 10000);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void shutdownDoesNotWaitForClaimSqlAndLateClaimCannotStartExecution() throws Exception {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var models = mock(Models.class);
        var budget = mock(ModelBudget.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var run = Running.run("late");
        when(store.candidates()).thenReturn(List.of(run.id()));
        when(store.claim(run.id(), "worker", 10000))
                .thenAnswer(
                        call -> {
                            entered.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            return run;
                        });
        var worker =
                new RunWorker(
                        store,
                        models,
                        mock(AudioStorage.class),
                        10000,
                        telemetry,
                        "worker",
                        0,
                        1,
                        mock(ContextService.class),
                        mock(AgentTools.class),
                        budget);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            worker.start();
            var poll = threads.submit(worker::poll);
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                threads.submit(worker::close).get(1, TimeUnit.SECONDS);
                assertFalse(worker.isRunning());
                worker.poll();
                verify(store, times(1)).candidates();
            } finally {
                release.countDown();
                poll.get(5, TimeUnit.SECONDS);
                worker.close();
            }
            verify(budget).requireModelConfiguration();
            verifyNoMoreInteractions(budget);
            verifyNoInteractions(models);
            verify(store, never()).traceParent(anyString());
            verify(telemetry, timeout(2000)).event("worker.claim", "abandoned");
        }
    }

    @Test
    void failurePersistenceUnavailableStillReleasesLocalExecutionSlot() {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var run = Running.run("failed-start");
        when(store.candidates()).thenReturn(List.of(run.id()));
        when(store.claim(run.id(), "worker", 10000)).thenReturn(run, null);
        when(store.traceParent(run.id()))
                .thenThrow(new IllegalStateException("trace lookup failed"));
        doThrow(new IllegalStateException("failure update failed"))
                .when(store)
                .fail(eq(run), anyString());
        var worker =
                new RunWorker(
                        store,
                        mock(Models.class),
                        mock(AudioStorage.class),
                        10000,
                        telemetry,
                        "worker",
                        0,
                        1,
                        mock(ContextService.class),
                        mock(AgentTools.class),
                        mock(ModelBudget.class));
        try {
            worker.start();
            worker.poll();
            verify(telemetry, timeout(2000)).event("worker.failure_persistence", "error");
            // The failed execution must release its local admission slot even when JDBC remains
            // unavailable.
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(2))
                    .untilAsserted(
                            () -> {
                                @SuppressWarnings("unchecked")
                                var active =
                                        (java.util.Map<String, ?>)
                                                ReflectionTestUtils.getField(worker, "running");
                                assertTrue(active.isEmpty());
                            });
        } finally {
            worker.close();
        }
    }
}
