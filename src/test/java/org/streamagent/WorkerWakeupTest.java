package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.execution.WorkerNotifications;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** No scheduler invokes poll(): acceptance and slot release must themselves start work. */
class WorkerWakeupTest {
    static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base = new DurableStoreTest.Fixture("h2");
        final DurableStore store = spy(base.store);
        final WorkerNotifications notifications = new WorkerNotifications();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final Map<String, Sinks.One<String>> answers = new ConcurrentHashMap<>();
        final AtomicInteger active = new AtomicInteger(),
                peak = new AtomicInteger(),
                opened = new AtomicInteger();
        final RunWorker worker;

        Fixture(int maxActive) {
            ReflectionTestUtils.setField(store, "workerNotifications", notifications);
            var models = mock(Models.class);
            when(models.synthesize(anyString())).thenReturn(Flux.empty());
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            AgentRuntime runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                org.streamagent.domain.execution.ExecutionContext execution,
                                List<Models.Message> messages) {
                            var answer = Sinks.<String>one();
                            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                            opened.incrementAndGet();
                            answers.put(execution.runId(), answer);
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return answer.asMono()
                                            .map(text -> new Models.ChatChunk(text, List.of()))
                                            .flux()
                                            .doFinally(ignored -> active.decrementAndGet());
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.ALL_TURNS;
                                }
                            };
                        }
                    };
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(List.of(new Models.Message("user", "fixture")));
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            worker =
                    new RunWorker(
                            store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "wakeup-fixture",
                            0,
                            maxActive,
                            context,
                            runtime,
                            new ModelBudget(base.db, store, new ModelSettings()));
            ReflectionTestUtils.setField(worker, "workerNotifications", notifications);
        }

        String submit(String text) {
            var binding = DurableStoreTest.bind(store);
            return store.accept(binding, DurableStoreTest.command(1, text)).runId();
        }

        void started(String id) {
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> answers.containsKey(id));
        }

        void finish(String id) {
            answers.get(id).tryEmitValue("done");
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> store.run(id).status().equals("COMPLETED"));
        }

        public void close() {
            worker.close();
            notifications.close();
            meters.close();
            base.close();
        }
    }

    @Test
    void startupFindsQueuedWorkAndCompletionImmediatelyFillsTheFreedSlot() throws Exception {
        try (var f = new Fixture(1)) {
            String first = f.submit("before-start");
            f.worker.start();
            f.started(first);
            String second = f.submit("while-full");
            Thread.sleep(50);
            assertFalse(f.answers.containsKey(second));
            clearInvocations(f.store);
            for (int i = 0; i < 1000; i++) f.notifications.committed();
            verify(f.store, after(100).never()).candidates();
            f.finish(first);
            f.started(second);
            assertEquals(1, f.peak.get());
            f.finish(second);
            String third = f.submit("idle-commit");
            f.started(third);
            f.finish(third);
            assertEquals(3, f.opened.get());
        }
    }

    @Test
    void concurrentSignalsCannotOverfillCapacityAndStoppedWorkersNeverClaimAgain()
            throws Exception {
        try (var f = new Fixture(2);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.worker.start();
            var tasks = new ArrayList<String>();
            for (int i = 0; i < 8; i++) tasks.add(f.submit("task-" + i));
            var signals = new ArrayList<Future<?>>();
            for (int i = 0; i < 20; i++)
                signals.add(
                        threads.submit(
                                () -> {
                                    for (int n = 0; n < 100; n++) f.notifications.committed();
                                }));
            for (var signal : signals) signal.get(2, TimeUnit.SECONDS);
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> f.answers.size() == 2);
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE status='RUNNING'",
                            Integer.class));
            assertEquals(2, f.peak.get());
            for (int i = 0; i < 8; i++) {
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(4))
                        .until(
                                () ->
                                        f.answers.keySet().stream()
                                                .anyMatch(
                                                        id ->
                                                                f.store
                                                                        .run(id)
                                                                        .status()
                                                                        .equals("RUNNING")));
                String id =
                        f.answers.keySet().stream()
                                .filter(key -> f.store.run(key).status().equals("RUNNING"))
                                .findFirst()
                                .orElseThrow();
                f.finish(id);
            }
            assertEquals(8, f.opened.get());
            assertTrue(f.peak.get() <= 2);
            f.worker.close();
            clearInvocations(f.store);
            f.submit("after-stop");
            f.notifications.committed();
            f.worker.poll();
            verify(f.store, after(100).never()).candidates();
            assertEquals(8, f.opened.get());
        }
    }

    @Test
    void signalDuringAnEmptyScanIsNotLostAndMissingSignalsStillUsePeriodicPoll() throws Exception {
        try (var f = new Fixture(1)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var first = new AtomicBoolean(true);
            doAnswer(
                            call -> {
                                if (first.getAndSet(false)) {
                                    entered.countDown();
                                    assertTrue(release.await(4, TimeUnit.SECONDS));
                                    return List.of();
                                }
                                return call.callRealMethod();
                            })
                    .when(f.store)
                    .candidates();
            f.worker.start();
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            String raced = f.submit("during-scan");
            release.countDown();
            f.started(raced);
            f.finish(raced);
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .until(
                            () ->
                                    !((AtomicBoolean)
                                                    ReflectionTestUtils.getField(
                                                            f.worker, "polling"))
                                            .get());
            ReflectionTestUtils.setField(f.store, "workerNotifications", null);
            String fallback = f.submit("notification-lost");
            Thread.sleep(50);
            assertFalse(f.answers.containsKey(fallback));
            f.worker.poll();
            f.started(fallback);
            f.finish(fallback);
        }
    }

    @Test
    void recoveredRunCannotReplaceAnOldExecutionThatHasNotExited() throws Exception {
        try (var f = new Fixture(2)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var first = new AtomicBoolean(true);
            doAnswer(
                            call -> {
                                if (first.getAndSet(false)) {
                                    entered.countDown();
                                    assertTrue(release.await(4, TimeUnit.SECONDS));
                                }
                                return call.callRealMethod();
                            })
                    .when(f.store)
                    .traceParent(anyString());
            f.worker.start();
            String id = f.submit("lease-expired");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            @SuppressWarnings("unchecked")
            var running = (Map<String, Object>) ReflectionTestUtils.getField(f.worker, "running");
            Object old = running.get(id);
            assertNotNull(old);
            try {
                f.base.db.update("UPDATE agent_run SET lease_until=1 WHERE run_id=?", id);
                assertEquals(1, f.store.recoverExpired(32, 250, 2));
                f.worker.poll();
                verify(f.store, after(100).times(1)).claim(id, "wakeup-fixture", 10000);
                assertEquals("CREATED", f.store.run(id).status());
                assertSame(old, running.get(id));
                assertEquals(0, f.opened.get());
            } finally {
                release.countDown();
            }
            f.started(id);
            assertEquals(3, f.store.run(id).epoch());
            assertNotSame(old, running.get(id));
            f.finish(id);
            verify(f.store, times(2)).claim(id, "wakeup-fixture", 10000);
        }
    }

    @Test
    void oneTenantFairSelectionFillsAllItsAllowedSlotsWithoutWaitingForAnotherNotification() {
        try (var f = new Fixture(4)) {
            for (int i = 0; i < 8; i++) f.submit("tenant-backlog-" + i);
            f.base.db.update("UPDATE agent_session SET tenant_id='tenant-a'");
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    f.base.db.getDataSource()));
            var governance =
                    new org.streamagent.domain.security.TenantGovernance(
                            f.base.db, tx, true, 16, 1000000, 20000000);
            governance.updateResources(
                    "tenant-a",
                    new org.streamagent.domain.security.TenantGovernance.Resources(16, 4),
                    "fixture");
            ReflectionTestUtils.setField(f.store, "governance", governance);
            assertEquals(
                    1,
                    f.store.candidates().size(),
                    "the real fairness query returns only one task for this tenant");
            f.worker.start();
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> f.opened.get() == 4);
            assertEquals(
                    4,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE status='RUNNING'",
                            Integer.class));
            assertEquals(
                    4,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE status='CREATED'",
                            Integer.class));
            assertEquals(4, f.peak.get());
        }
    }

    @Test
    void rejectedOnlyCandidatePageDoesNotSpinWithAnIdleSlot() {
        try (var f = new Fixture(4)) {
            String id = f.submit("not-eligible");
            doReturn(null).when(f.store).claim(id, "wakeup-fixture", 10000);
            f.worker.start();
            verify(f.store, timeout(2000)).claim(id, "wakeup-fixture", 10000);
            verify(f.store, after(100).times(1)).candidates();
            assertEquals(0, f.opened.get());
            assertEquals("CREATED", f.store.run(id).status());
        }
    }
}
