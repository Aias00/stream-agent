package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.execution.ExecutionCapabilities;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/** Durable model admission and preparation fences across independent transactions and restarts. */
class RecoveryReplayGuardStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static String submit(DurableStoreTest.Fixture f, boolean audio) {
        var binding = DurableStoreTest.bind(f.store);
        var command =
                audio
                        ? new DurableStore.Command(
                                UUID.randomUUID().toString(),
                                1,
                                "audio.end",
                                "",
                                "",
                                new byte[] {1, 2})
                        : DurableStoreTest.command(1, "recovery fixture");
        return f.store.accept(binding, command).runId();
    }

    private static DurableStore.Run start(DurableStoreTest.Fixture f, boolean audio) {
        return f.store.claim(submit(f, audio), "original", 60000);
    }

    private static void expire(DurableStoreTest.Fixture f, String run) {
        f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run);
    }

    private static String mode(DurableStoreTest.Fixture f, String run) {
        return f.db.queryForObject(
                "SELECT recovery_mode FROM agent_run WHERE run_id=?", String.class, run);
    }

    private static String reason(DurableStoreTest.Fixture f, String run) {
        return f.db.queryForObject(
                "SELECT reason_code FROM agent_run_transition WHERE run_id=? AND kind='RUN' ORDER"
                        + " BY transition_id DESC LIMIT 1",
                String.class,
                run);
    }

    private static int attempts(DurableStoreTest.Fixture f, String run) {
        return f.db.queryForObject(
                "SELECT recovery_attempts FROM agent_run WHERE run_id=?", Integer.class, run);
    }

    private static long events(DurableStoreTest.Fixture f, DurableStore.Run run, String type) {
        return f.store.events(run.sessionId(), 0, 100).stream()
                .filter(e -> e.getType().equals(type))
                .count();
    }

    private static DurableStore reopened(DurableStoreTest.Fixture f) {
        return new DurableStore(
                f.db,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                new ObjectMapper());
    }

    private static void usage(
            DurableStoreTest.Fixture f, DurableStore.Run run, String kind, long epoch) {
        f.db.update(
                "INSERT INTO"
                    + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                run.id(),
                run.sessionId(),
                epoch,
                kind,
                10,
                20,
                f.store.now());
    }

    private static void assertBlocked(
            DurableStoreTest.Fixture f, DurableStore.Run previous, String reason) {
        assertEquals("RECOVERY_REQUIRED", f.store.run(previous.id()).status());
        assertTrue(f.store.run(previous.id()).epoch() > previous.epoch());
        assertEquals(reason, reason(f, previous.id()));
        assertEquals(0, attempts(f, previous.id()));
        assertFalse(f.store.renew(previous, 60000));
        assertFalse(f.store.beginExecution(previous));
        assertFalse(f.store.allowAutomaticReplay(previous));
        assertFalse(
                f.store.output(
                        previous,
                        ServerEvent.newBuilder().setType("text.delta").setText("stale").build()));
        f.store.complete(previous, "stale");
        assertEquals("", f.store.run(previous.id()).output());
        assertEquals(1, events(f, previous, "run.recovery_required"));
        assertEquals(0, events(f, previous, "run.requeued"));
        assertNull(f.store.claim(previous.id(), "late", 60000));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradeMarksLegacyInFlightAndRequeuedWorkUnknownWithoutChangingOtherData(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("60")
                            .load();
            old.clean();
            old.migrate();
            String queued = DurableStoreTest.legacyRun(f, DurableStoreTest.bind(f.store), "queued"),
                    running =
                            DurableStoreTest.legacyRun(
                                    f, DurableStoreTest.bind(f.store), "running"),
                    requeued =
                            DurableStoreTest.legacyRun(
                                    f, DurableStoreTest.bind(f.store), "requeued"),
                    completed =
                            DurableStoreTest.legacyRun(
                                    f, DurableStoreTest.bind(f.store), "completed");
            f.db.update(
                    "UPDATE agent_run SET"
                            + " status='RUNNING',execution_epoch=1,owner_id='legacy',lease_until=0"
                            + " WHERE run_id=?",
                    running);
            f.db.update("UPDATE agent_run SET execution_epoch=2 WHERE run_id=?", requeued);
            f.db.update(
                    "UPDATE agent_run SET status='COMPLETED',execution_epoch=1,output_text='saved'"
                            + " WHERE run_id=?",
                    completed);
            var before = f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("61").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var after = f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id");
            after.forEach(row -> row.remove("recovery_mode"));
            assertEquals(before, after);
            assertEquals("UNSTARTED", mode(f, queued));
            assertEquals("UNSTARTED", mode(f, completed));
            assertEquals("UNKNOWN", mode(f, running));
            assertEquals("UNKNOWN", mode(f, requeued));
            // Exercise current dispatch only after the migration preservation assertions.
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            assertNull(f.store.claim(requeued, "new", 60000));
            assertEquals("RECOVERY_REQUIRED", f.store.run(requeued).status());
            assertEquals("preparation_unknown", reason(f, requeued));
            assertEquals(1, f.store.recoverExpired(32, 250, 2));
            assertEquals("lease_expired_blocked_preparation", reason(f, running));
            assertNotNull(f.store.claim(queued, "new", 60000));
            assertEquals("saved", f.store.run(completed).output());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void preparationStateIsTransactionalFencedAndCannotBeApprovedForOriginalAudio(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var run = start(f, false);
            assertEquals("UNSTARTED", mode(f, run.id()));
            assertFalse(f.store.allowAutomaticReplay(run));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        assertTrue(f.store.beginExecution(run));
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals("UNSTARTED", mode(f, run.id()));
            assertTrue(f.store.beginExecution(run));
            assertFalse(f.store.beginExecution(run));
            assertEquals("PREPARING", mode(f, run.id()));
            assertTrue(f.store.allowAutomaticReplay(run));
            assertFalse(f.store.allowAutomaticReplay(run));
            assertEquals("REPLAYABLE", mode(f, run.id()));
            assertEquals(
                    "REPLAYABLE",
                    f.store
                            .executionHistory(run.sessionId(), run.id(), 0, 100)
                            .get("recovery_mode"));
            expire(f, run.id());
            assertFalse(f.store.beginExecution(run));
            assertFalse(f.store.allowAutomaticReplay(run));
            var audio = start(f, true);
            assertTrue(f.store.beginExecution(audio));
            f.store.transcript(audio, "already transcribed");
            assertFalse(f.store.allowAutomaticReplay(audio));
            assertEquals("PREPARING", mode(f, audio.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unstartedAudioAndApprovedTextCanResumeButPreparationAndUnknownModesCannot(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (boolean audio : new boolean[] {false, true}) {
                var run = start(f, audio);
                if (!audio) {
                    assertTrue(f.store.beginExecution(run));
                    assertTrue(f.store.allowAutomaticReplay(run));
                }
                expire(f, run.id());
                assertEquals(1, reopened(f).recoverExpired(32, 250, 2));
                assertEquals("CREATED", f.store.run(run.id()).status());
                assertEquals("UNSTARTED", mode(f, run.id()));
                var replacement = f.store.claim(run.id(), "replacement", 60000);
                assertNotNull(replacement);
                assertFalse(f.store.beginExecution(run));
                assertTrue(f.store.beginExecution(replacement));
                f.store.fail(replacement, "fixture complete");
            }
            for (String mode : List.of("PREPARING", "UNKNOWN", "FUTURE_MODE")) {
                var run = start(f, false);
                f.db.update("UPDATE agent_run SET recovery_mode=? WHERE run_id=?", mode, run.id());
                expire(f, run.id());
                assertEquals(1, f.store.recoverExpired(32, 250, 2));
                assertBlocked(f, run, "lease_expired_blocked_preparation");
            }
            var audio = start(f, true);
            f.store.transcript(audio, "saved transcript");
            f.db.update(
                    "UPDATE agent_run SET recovery_mode='REPLAYABLE' WHERE run_id=?", audio.id());
            expire(f, audio.id());
            assertEquals(1, f.store.recoverExpired(32, 250, 2));
            assertBlocked(f, audio, "lease_expired_blocked_preparation");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void everyAdmittedModelHistoryBlocksReplayIncludingSummariesOlderEpochsAndUnsubscribedRequests(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (String kind : List.of("chat", "summary", "old_epoch", "unsubscribed")) {
                var run = start(f, false);
                assertTrue(f.store.beginExecution(run));
                assertTrue(f.store.allowAutomaticReplay(run));
                if (kind.equals("unsubscribed")) {
                    try (var scope =
                            new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                        ModelBudget.reserve(10, 10, "chat");
                    }
                } else
                    usage(
                            f,
                            run,
                            kind.equals("summary") ? "summary" : "chat",
                            kind.equals("old_epoch") ? 0 : run.epoch());
                expire(f, run.id());
                assertEquals(1, reopened(f).recoverExpired(32, 250, 2));
                assertBlocked(f, run, "lease_expired_blocked_model");
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void recoveryNeverReleasesAnInFlightModelPermitOrRefundsItsReservation(String backend) {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var run = start(f, false);
            assertTrue(f.store.beginExecution(run));
            assertTrue(f.store.allowAutomaticReplay(run));
            var settings = new ModelCapacitySettings();
            settings.setEnabled(true);
            var models = new ModelSettings();
            models.setMode("compatible");
            var capacity =
                    new ModelCapacity(
                            f.db,
                            f.store,
                            settings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var budget = new ModelBudget(f.db, f.store, models);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            try (var scope = budget.open(run)) {
                ModelBudget.reserve(10, 10, "chat");
                var permit =
                        f.db.queryForMap(
                                "SELECT * FROM agent_model_permit WHERE run_id=?", run.id());
                var window =
                        f.db.queryForMap(
                                "SELECT * FROM agent_model_capacity_window WHERE"
                                        + " bucket_id='default'");
                expire(f, run.id());
                assertEquals(1, f.store.recoverExpired(32, 250, 2));
                assertBlocked(f, run, "lease_expired_blocked_model");
                assertEquals(
                        permit,
                        f.db.queryForMap(
                                "SELECT * FROM agent_model_permit WHERE run_id=?", run.id()));
                assertEquals(
                        window,
                        f.db.queryForMap(
                                "SELECT * FROM agent_model_capacity_window WHERE"
                                        + " bucket_id='default'"));
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_permit WHERE run_id=?",
                            Integer.class,
                            run.id()));
            assertEquals(
                    20,
                    f.db.queryForObject(
                            "SELECT reserved_tokens FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run.id()));
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void capacityWaitingCannotEraseAnUnsafePreparationMarker(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (String marker : List.of("PREPARING", "UNKNOWN", "FUTURE_MODE")) {
                var run = start(f, false);
                f.db.update(
                        "UPDATE agent_run SET recovery_mode=? WHERE run_id=?", marker, run.id());
                var before = f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run.id());
                long at = f.store.now();
                assertEquals(
                        DurableStore.CapacityWaitResult.UNSAFE,
                        f.store.deferModelCapacity(run, at + 1000, at + 60000));
                assertEquals(
                        before,
                        f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run.id()));
                assertEquals(0, events(f, run, "run.requeued"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void admissionAndRecoverySerializeOnTheSessionAndLateAdmissionIsFenced(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var clock = new AtomicLong(f.store.now());
            var admission = spy(reopened(f));
            var second = spy(reopened(f));
            doAnswer(call -> clock.get()).when(admission).now();
            doAnswer(call -> clock.get()).when(second).now();
            var run = admission.claim(submit(f, false), "original", 1000);
            assertTrue(admission.beginExecution(run));
            assertTrue(admission.allowAutomaticReplay(run));
            var ready = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var admitted =
                    threads.submit(
                            () ->
                                    admission.fenced(
                                            run,
                                            () -> {
                                                usage(f, run, "chat", run.epoch());
                                                ready.countDown();
                                                try {
                                                    if (!release.await(10, TimeUnit.SECONDS))
                                                        throw new IllegalStateException(
                                                                "fixture timeout");
                                                } catch (InterruptedException ex) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(ex);
                                                }
                                            }));
            // The usage FK can hold a run-row lock. Advance authoritative time rather
            // than updating that row while admission is paused inside its transaction.
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                clock.set(run.lease() + 1);
                assertEquals(0, second.recoverExpired(32, 250, 2));
            } finally {
                release.countDown();
            }
            assertTrue(admitted.get(10, TimeUnit.SECONDS));
            assertEquals(1, second.recoverExpired(32, 250, 2));
            assertBlocked(f, run, "lease_expired_blocked_model");
            try (var scope = new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                assertThrows(CancellationException.class, () -> ModelBudget.reserve(1, 1, "late"));
            }
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run.id()));
        }
    }

    private record ApplicationTask(String id, ApiAccess.Principal caller, DurableStore.Run run) {}

    private static ApplicationTask applicationTask(ApiPlatformTest.Fixture f, String key) {
        f.client("alpha");
        var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
        String id = (String) f.tasks.submit(caller, key, f.request()).get("id");
        String run =
                f.base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
        return new ApplicationTask(id, caller, f.base.store.claim(run, "original", 60000));
    }

    private static void incompatible(ApiPlatformTest.Fixture f) {
        ReflectionTestUtils.setField(
                f.tasks, "executionCapabilities", (ExecutionCapabilities) definition -> false);
    }

    private static long terminals(ApiPlatformTest.Fixture f, String task) {
        return f.base.db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND event_type IN"
                        + " ('task.failed','task.expired','task.cancelled','task.completed')",
                Long.class,
                task);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void originalApiDeadlineWinsEvenWhenTheLocalModelIsUnavailableAndUsageExists(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = applicationTask(f, "expired-model");
            assertNotNull(task.run());
            usage(f.base, task.run(), "chat", task.run().epoch());
            expire(f.base, task.run().id());
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", task.id());
            incompatible(f);
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("EXPIRED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertEquals(
                    "TASK_DEADLINE_EXCEEDED", f.tasks.view(task.caller(), task.id()).get("error"));
            assertEquals(1, terminals(f, task.id()));
            assertEquals(
                    "task.expired",
                    f.base.db.queryForObject(
                            "SELECT event_type FROM agent_api_task_event WHERE task_id=? ORDER BY"
                                    + " event_seq DESC LIMIT 1",
                            String.class,
                            task.id()));
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void missingApiProjectionCannotConsumeLeaseRecoveryOrWaitingTerminals(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = applicationTask(f, "missing-projector");
            long now = f.base.store.now();
            assertEquals(
                    DurableStore.CapacityWaitResult.DEFERRED,
                    f.base.store.deferModelCapacity(task.run(), now + 1000, now + 60000));
            f.base.db.update(
                    "UPDATE agent_run SET model_wait_deadline=1 WHERE run_id=?", task.run().id());
            Object projector = ReflectionTestUtils.getField(f.base.store, "apiEvents");
            ReflectionTestUtils.setField(f.base.store, "apiEvents", null);
            assertEquals(0, f.base.store.expireModelCapacityWaits(32));
            assertNull(f.base.store.claim(task.run().id(), "unavailable", 60000));
            assertEquals("QUEUED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertEquals(0, terminals(f, task.id()));
            ReflectionTestUtils.setField(f.base.store, "apiEvents", projector);
            incompatible(f);
            assertEquals(1, f.base.store.expireModelCapacityWaits(32));
            assertEquals(
                    "MODEL_CAPACITY_WAIT_EXPIRED",
                    f.tasks.view(task.caller(), task.id()).get("error"));
            assertEquals(1, terminals(f, task.id()));
        }
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = applicationTask(f, "missing-adapter");
            usage(f.base, task.run(), "chat", task.run().epoch());
            expire(f.base, task.run().id());
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", task.id());
            Object adapter = ReflectionTestUtils.getField(f.base.store, "apiTasks");
            ReflectionTestUtils.setField(f.base.store, "apiTasks", null);
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("RUNNING", f.base.store.run(task.run().id()).status());
            assertEquals(0, terminals(f, task.id()));
            ReflectionTestUtils.setField(f.base.store, "apiTasks", adapter);
            incompatible(f);
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("EXPIRED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertEquals(1, terminals(f, task.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void modelAdmissionFailurePublishesOnePublicFailureAndExplicitRetryCreatesANewRun(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = applicationTask(f, "admitted-model");
            usage(f.base, task.run(), "chat", task.run().epoch());
            expire(f.base, task.run().id());
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("FAILED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertEquals(1, terminals(f, task.id()));
            assertEquals(
                    "task.failed",
                    f.base.db.queryForObject(
                            "SELECT event_type FROM agent_api_task_event WHERE task_id=? ORDER BY"
                                    + " event_seq DESC LIMIT 1",
                            String.class,
                            task.id()));
            assertEquals(
                    task.id(),
                    f.tasks.submit(task.caller(), "admitted-model", f.request()).get("id"));
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertEquals(1, terminals(f, task.id()));
        }
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "explicit")).runId();
            var old = f.store.claim(id, "original", 60000);
            usage(f, old, "chat", old.epoch());
            expire(f, id);
            assertEquals(1, f.store.recoverExpired(32, 250, 2));
            var retried =
                    f.store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(), 2, "run.retry", "", id, null));
            assertNotEquals(id, retried.runId());
            assertEquals("UNSTARTED", mode(f, retried.runId()));
            assertEquals(
                    id,
                    f.db.queryForObject(
                            "SELECT retry_of_run FROM agent_run WHERE run_id=?",
                            String.class,
                            retried.runId()));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            retried.runId()));
            assertNotNull(f.store.claim(retried.runId(), "explicit-worker", 60000));
        }
    }
}
