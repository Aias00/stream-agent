package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.infrastructure.persistence.DurableStore.CapacityWaitResult.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.execution.WorkerNotifications;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

class ModelCapacityWaitStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static Stream<Arguments> unsafeHistories() {
        return databases()
                .flatMap(
                        backend ->
                                Stream.of("usage", "tool", "output", "audio")
                                        .map(kind -> Arguments.of(backend, kind)));
    }

    private record Task(String id, DurableStore.Run run) {}

    private static String submitted(
            ApiPlatformTest.Fixture f, ApiAccess.Principal caller, String key) {
        return (String) f.tasks.submit(caller, key, f.request()).get("id");
    }

    private static String runId(ApiPlatformTest.Fixture f, String task) {
        return f.base.db.queryForObject(
                "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
    }

    private static Task start(ApiPlatformTest.Fixture f, ApiAccess.Principal caller, String key) {
        String id = submitted(f, caller, key);
        var run = f.base.store.claim(runId(f, id), "worker", 60000);
        assertNotNull(run);
        return new Task(id, run);
    }

    private static long value(DurableStoreTest.Fixture f, String column, String run) {
        return f.db.queryForObject(
                "SELECT " + column + " FROM agent_run WHERE run_id=?", Long.class, run);
    }

    private static DurableStore reopened(DurableStoreTest.Fixture f) {
        return new DurableStore(
                f.db,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                new ObjectMapper());
    }

    private static DurableStore.Run nativeRun(DurableStoreTest.Fixture f) {
        var binding = DurableStoreTest.bind(f.store);
        return f.store.claim(
                f.store.accept(binding, DurableStoreTest.command(1, "capacity wait")).runId(),
                "worker",
                60000);
    }

    private static void due(DurableStoreTest.Fixture f, String run) {
        f.db.update("UPDATE agent_run SET model_not_before=0 WHERE run_id=?", run);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradePreservesExistingQueuedAndRunningRowsWithoutInventingWaits(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("59")
                            .load();
            old.clean();
            old.migrate();
            var queued = DurableStoreTest.bind(f.store);
            String queuedId = DurableStoreTest.legacyRun(f, queued, "queued before upgrade");
            var active = DurableStoreTest.bind(f.store);
            String activeId = DurableStoreTest.legacyRun(f, active, "running before upgrade");
            long at = f.store.now();
            f.db.update(
                    "UPDATE agent_run SET"
                        + " status='RUNNING',owner_id='old-worker',execution_epoch=3,lease_until=?,started_at=?,updated_at=?"
                        + " WHERE run_id=?",
                    at + 60000,
                    at,
                    at,
                    activeId);
            var before = f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("60").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var after = f.db.queryForList("SELECT * FROM agent_run ORDER BY run_id");
            for (var row : after)
                for (String key :
                        List.of("model_not_before", "model_wait_deadline", "model_wait_attempts"))
                    assertEquals(0, ((Number) row.remove(key)).longValue());
            assertEquals(before, after);
            // The current dispatcher also requires the later execution replay guard.
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            assertEquals(
                    "UNKNOWN",
                    f.db.queryForObject(
                            "SELECT recovery_mode FROM agent_run WHERE run_id=?",
                            String.class,
                            activeId));
            assertEquals(List.of(queuedId), f.store.candidates());
            assertNotNull(f.store.claim(queuedId, "new-worker", 60000));
            assertEquals(0, f.store.expireModelCapacityWaits(32));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void restartKeepsTheSameRunAndDeadlineWhileFencingEveryPreviousAttempt(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var command = DurableStoreTest.command(1, "same intent");
            String id = f.store.accept(binding, command).runId();
            var first = f.store.claim(id, "first", 60000);
            f.store.step(first, "RAG", "COMPLETED");
            f.store.step(first, "LLM", "RUNNING");
            long before = f.store.now();
            assertEquals(DEFERRED, f.store.deferModelCapacity(first, before, before + 90000));
            var waiting = f.store.run(id);
            assertEquals("CREATED", waiting.status());
            assertNull(waiting.owner());
            assertEquals(0, waiting.lease());
            assertEquals(first.epoch() + 1, waiting.epoch());
            assertEquals(first.createdAt(), waiting.createdAt());
            assertTrue(value(f, "model_not_before", id) >= before + 1000);
            assertEquals(1, value(f, "model_wait_attempts", id));
            long deadline = f.store.modelCapacityDeadline(id);
            assertTrue(deadline >= before + 59000 && deadline <= f.store.now() + 60000);
            assertFalse(f.store.renew(first, 60000));
            assertFalse(
                    f.store.output(
                            first,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("stale")
                                    .build()));
            f.store.fail(first, "stale failure");
            assertEquals(FENCED, f.store.deferModelCapacity(first, before, before + 90000));
            assertEquals("CREATED", f.store.run(id).status());
            assertEquals(
                    "COMPLETED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_step WHERE run_id=? AND step_key='RAG'",
                            String.class,
                            id));
            assertEquals(
                    "CREATED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_step WHERE run_id=? AND step_key='LLM'",
                            String.class,
                            id));
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT finished_at FROM agent_step WHERE run_id=? AND"
                                            + " step_key='LLM'",
                                    Long.class,
                                    id)
                            > 0);
            assertEquals(
                    "CREATED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run_attempt WHERE run_id=? AND"
                                    + " execution_epoch=?",
                            String.class,
                            id,
                            first.epoch()));
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT finished_at FROM agent_run_attempt WHERE run_id=? AND"
                                            + " execution_epoch=?",
                                    Long.class,
                                    id,
                                    first.epoch())
                            > 0);
            var duplicate = f.store.accept(binding, command);
            assertTrue(duplicate.duplicate());
            assertEquals(id, duplicate.runId());
            var secondStore = reopened(f);
            assertFalse(secondStore.candidates().contains(id));
            assertNull(secondStore.claim(id, "too-early", 60000));
            assertEquals(deadline, secondStore.modelCapacityDeadline(id));
            due(f, id);
            assertTrue(secondStore.candidates().contains(id));
            var second = secondStore.claim(id, "second", 60000);
            assertNotNull(second);
            assertTrue(second.epoch() > waiting.epoch());
            assertEquals(
                    DEFERRED,
                    secondStore.deferModelCapacity(second, deadline + 60000, deadline + 90000));
            assertEquals(deadline, secondStore.modelCapacityDeadline(id));
            assertEquals(deadline, value(f, "model_not_before", id));
            assertEquals(2, value(f, "model_wait_attempts", id));
            due(f, id);
            var third = secondStore.claim(id, "third", 60000);
            secondStore.complete(third, "completed");
            assertEquals("COMPLETED", f.store.run(id).status());
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(0, value(f, "recovery_attempts", id));
            assertEquals(
                    2,
                    f.store.events(binding.sessionId(), 0, 100).stream()
                            .filter(event -> event.getType().equals("run.requeued"))
                            .count());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void finalWaitFenceUsesAConcurrentlyRenewedLeaseAfterItsInitialSnapshotExpires(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var initial = nativeRun(f);
            long at = f.store.now(), originalLease = at + 30000;
            f.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    originalLease,
                    initial.id());
            var run = f.store.run(initial.id());
            var clock = new AtomicLong(at);
            var inspected = new CountDownLatch(1);
            var renewed = new CountDownLatch(1);
            var waitingStore =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            new ObjectMapper()) {
                        @Override
                        public long now() {
                            return clock.get();
                        }

                        @Override
                        public boolean active(Run candidate) {
                            boolean active = super.active(candidate);
                            inspected.countDown();
                            try {
                                if (!renewed.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("fixture renewal timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                            return active;
                        }
                    };
            var waiting =
                    threads.submit(
                            () -> waitingStore.deferModelCapacity(run, at + 1000, at + 120000));
            try {
                assertTrue(inspected.await(5, TimeUnit.SECONDS));
                // This heartbeat uses another connection while defer owns the session
                // lock and has already read the old run lease in its transaction.
                assertTrue(f.store.renew(run, 120000));
                long liveLease = value(f, "lease_until", run.id());
                assertTrue(liveLease > originalLease + 1);
                clock.set(originalLease + 1);
                renewed.countDown();
                assertEquals(DEFERRED, waiting.get(5, TimeUnit.SECONDS));
            } finally {
                renewed.countDown();
            }
            var deferred = f.store.run(run.id());
            assertEquals("CREATED", deferred.status());
            assertEquals(run.epoch() + 1, deferred.epoch());
            assertNull(deferred.owner());
            assertEquals(0, deferred.lease());
            assertEquals(1, value(f, "model_wait_attempts", run.id()));
            assertFalse(f.store.renew(run, 60000));
            assertEquals(
                    1,
                    f.store.events(run.sessionId(), 0, 100).stream()
                            .filter(event -> event.getType().equals("run.requeued"))
                            .count());
        }
    }

    @ParameterizedTest(name = "{0}, history={1}")
    @MethodSource("unsafeHistories")
    void anyPriorModelReservationToolOutputOrOriginalAudioPreventsReplay(
            String backend, String kind) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var command =
                    kind.equals("audio")
                            ? new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "audio.end",
                                    "",
                                    "",
                                    new byte[] {1, 2})
                            : DurableStoreTest.command(1, "input");
            var run = f.store.claim(f.store.accept(binding, command).runId(), "worker", 60000);
            switch (kind) {
                case "usage" -> {
                    try (var budget =
                            new ModelBudget(f.db, f.store, new ModelSettings()).open(run)) {
                        ModelBudget.reserve(10, 10, "chat");
                    }
                }
                case "tool" ->
                        new ToolLedger(f.db, f.store)
                                .start(run, 1, "call", "lookup", "{}", "schema");
                case "output" ->
                        assertTrue(
                                f.store.output(
                                        run,
                                        ServerEvent.newBuilder()
                                                .setType("text.delta")
                                                .setText("preview")
                                                .build()));
                case "audio" -> f.store.transcript(run, "completed transcription");
            }
            long at = f.store.now();
            assertEquals(UNSAFE, f.store.deferModelCapacity(run, at + 1000, at + 60000));
            assertEquals("RUNNING", f.store.run(run.id()).status());
            assertEquals(run.epoch(), f.store.run(run.id()).epoch());
            assertEquals(0, value(f, "model_wait_attempts", run.id()));
            assertEquals(0, f.store.modelCapacityDeadline(run.id()));
            assertFalse(
                    f.store.events(run.sessionId(), 0, 100).stream()
                            .anyMatch(event -> event.getType().equals("run.requeued")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedAdmissionRollsBackTenantAndModelChargesBeforeDeferring(String backend)
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var occupied = start(f, caller, "occupied");
            var rejected = start(f, caller, "rejected");
            var settings = new ModelCapacitySettings();
            settings.setEnabled(true);
            settings.getBuckets().get("default").setMaxConcurrent(1);
            var models = new ModelSettings();
            models.setMode("compatible");
            var capacity =
                    new ModelCapacity(
                            f.base.db,
                            f.base.store,
                            settings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var held = new AtomicReference<ModelCapacity.Permit>();
            assertTrue(
                    f.base.store.fenced(
                            occupied.run(),
                            () ->
                                    held.set(
                                            capacity.admit(
                                                    occupied.run(),
                                                    UUID.randomUUID().toString(),
                                                    "default",
                                                    "default",
                                                    20))));
            try (var permit = held.get()) {
                var budget = new ModelBudget(f.base.db, f.base.store, models);
                ReflectionTestUtils.setField(budget, "capacity", capacity);
                ReflectionTestUtils.setField(
                        budget,
                        "governance",
                        ReflectionTestUtils.getField(f.base.store, "governance"));
                try (var scope = budget.open(rejected.run())) {
                    assertThrows(
                            ModelCapacity.Limited.class, () -> ModelBudget.reserve(10, 10, "chat"));
                }
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                rejected.run().id()));
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tenant_usage", Integer.class));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT request_count FROM agent_model_capacity_window WHERE"
                                        + " bucket_id='default'",
                                Integer.class));
                assertEquals(
                        20,
                        f.base.db.queryForObject(
                                "SELECT reserved_tokens FROM agent_model_capacity_window WHERE"
                                        + " bucket_id='default'",
                                Integer.class));
                long at = f.base.store.now();
                assertEquals(
                        DEFERRED,
                        f.base.store.deferModelCapacity(rejected.run(), at + 1000, at + 60000));
                assertEquals("QUEUED", f.tasks.view(caller, rejected.id()).get("status"));
            }
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void waitingKeepsPendingQuotaButReleasesExecutionCapacityAndDoesNotHideLaterWork(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var client = f.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            client.grants(),
                            client.scopes(),
                            2,
                            1,
                            1000,
                            1000000,
                            120),
                    "admin");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var first = start(f, caller, "first");
            String second = submitted(f, caller, "second"), secondRun = runId(f, second);
            assertNull(f.base.store.claim(secondRun, "busy", 60000));
            long at = f.base.store.now();
            assertEquals(
                    DEFERRED, f.base.store.deferModelCapacity(first.run(), at + 30000, at + 60000));
            assertEquals(first.id(), submitted(f, caller, "first"));
            assertEquals(
                    "QUEUE_LIMITED",
                    assertThrows(ApiProblem.class, () -> submitted(f, caller, "third")).code);
            assertEquals(List.of(secondRun), f.base.store.candidates());
            var governance =
                    (TenantGovernance) ReflectionTestUtils.getField(f.base.store, "governance");
            assertEquals(List.of(secondRun), governance.candidates(f.base.store.now()));
            assertEquals(List.of(secondRun), governance.candidates(f.base.store.now(), false));
            var next = f.base.store.claim(secondRun, "available", 60000);
            assertNotNull(next);
            f.base.store.complete(next, "{\"answer\":\"ok\"}");
            assertNotNull(submitted(f, caller, "third"));
            assertEquals("QUEUED", f.tasks.view(caller, first.id()).get("status"));
            assertEquals(
                    List.of("task.accepted", "task.running", "task.queued"),
                    f.base.db.queryForList(
                            "SELECT event_type FROM agent_api_task_event WHERE task_id=? ORDER BY"
                                    + " event_seq",
                            String.class,
                            first.id()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void frozenGenerationBudgetExpiresWithoutAClaimAndCannotBeExtended(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var run = nativeRun(f);
            long at = f.store.now(), deadline = at + 30000;
            assertEquals(DEFERRED, f.store.deferModelCapacity(run, at + 60000, deadline));
            assertEquals(deadline, f.store.modelCapacityDeadline(run.id()));
            assertEquals(deadline, value(f, "model_not_before", run.id()));
            due(f, run.id());
            var next = f.store.claim(run.id(), "next", 60000);
            assertEquals(DEFERRED, f.store.deferModelCapacity(next, at + 2000, at + 120000));
            assertEquals(deadline, f.store.modelCapacityDeadline(run.id()));
            f.db.update(
                    "UPDATE agent_run SET model_wait_deadline=1,model_not_before=? WHERE run_id=?",
                    Long.MAX_VALUE,
                    run.id());
            assertEquals(1, reopened(f).expireModelCapacityWaits(1));
            assertEquals("FAILED", f.store.run(run.id()).status());
            assertEquals(0, f.store.expireModelCapacityWaits(1));
            assertFalse(f.store.renew(next, 60000));
            assertNull(f.store.claim(run.id(), "late", 60000));
            assertEquals(
                    1,
                    f.store.events(run.sessionId(), 0, 100).stream()
                            .filter(event -> event.getType().equals("generation.failed"))
                            .count());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void claimExpiresDueWaitingBeforeCheckingIncompatibleRuntimeOrNotBefore(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task = start(f, caller, "unsupported");
            long at = f.base.store.now();
            assertEquals(
                    DEFERRED, f.base.store.deferModelCapacity(task.run(), at + 30000, at + 60000));
            f.base.db.update(
                    "UPDATE agent_run SET model_wait_deadline=1,model_not_before=? WHERE run_id=?",
                    Long.MAX_VALUE,
                    task.run().id());
            ReflectionTestUtils.setField(
                    f.tasks,
                    "executionCapabilities",
                    (org.streamagent.domain.execution.ExecutionCapabilities) definition -> false);
            assertNull(f.base.store.claim(task.run().id(), "incompatible", 60000));
            assertEquals("FAILED", f.tasks.view(caller, task.id()).get("status"));
            assertEquals(
                    "MODEL_CAPACITY_WAIT_EXPIRED", f.tasks.view(caller, task.id()).get("error"));
            String body =
                    f.base.db.queryForObject(
                            "SELECT data_json FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            String.class,
                            task.id());
            assertEquals(
                    "MODEL_CAPACITY_WAIT_EXPIRED",
                    ApiPlatformTest.JSON.readTree(body).path("error").asText());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void originalApiDeadlineWinsAndIsNeverExtendedByWaitOrMaintenanceOrder(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task = start(f, caller, "deadline");
            long at = f.base.store.now(), deadline = at + 10000;
            f.base.db.update(
                    "UPDATE agent_api_task SET deadline=? WHERE task_id=?", deadline, task.id());
            assertEquals(
                    DEFERRED, f.base.store.deferModelCapacity(task.run(), at + 90000, at + 90000));
            assertEquals(deadline, f.base.store.modelCapacityDeadline(task.run().id()));
            assertEquals(
                    deadline,
                    f.base.db.queryForObject(
                            "SELECT deadline FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            task.id()));
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", task.id());
            f.base.db.update(
                    "UPDATE agent_run SET model_wait_deadline=1 WHERE run_id=?", task.run().id());
            assertEquals(1, f.base.store.expireModelCapacityWaits(32));
            f.tasks.expire();
            assertEquals(0, f.base.store.expireModelCapacityWaits(32));
            var view = f.tasks.view(caller, task.id());
            assertEquals("EXPIRED", view.get("status"));
            assertEquals("TASK_DEADLINE_EXCEEDED", view.get("error"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.expired'",
                            Integer.class,
                            task.id()));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task.id()));
            var alreadyExpired = start(f, caller, "expired-at-rejection");
            f.base.db.update(
                    "UPDATE agent_api_task SET deadline=1 WHERE task_id=?", alreadyExpired.id());
            assertEquals(
                    EXPIRED,
                    f.base.store.deferModelCapacity(alreadyExpired.run(), at + 1000, at + 60000));
            assertEquals("EXPIRED", f.tasks.view(caller, alreadyExpired.id()).get("status"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cancellationAndAuthorizationRevocationWinOverStaleWaitRequests(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var cancelled = start(f, caller, "cancelled");
            long at = f.base.store.now();
            f.tasks.cancel(caller, cancelled.id());
            assertEquals(
                    FENCED,
                    f.base.store.deferModelCapacity(cancelled.run(), at + 1000, at + 60000));
            var revoked = start(f, caller, "revoked");
            assertEquals(
                    DEFERRED,
                    f.base.store.deferModelCapacity(revoked.run(), at + 1000, at + 60000));
            f.access.enableCapability("generate.text", "1", false, "admin");
            due(f.base, revoked.run().id());
            assertNull(f.base.store.claim(revoked.run().id(), "revoked", 60000));
            assertEquals("CANCELLED", f.tasks.view(caller, revoked.id()).get("status"));
            assertEquals(
                    FENCED, f.base.store.deferModelCapacity(revoked.run(), at + 1000, at + 60000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rollbackDoesNotPublishWaitingOrWakeWorkers(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var notifications = new WorkerNotifications()) {
            var run = nativeRun(f);
            var signals = new AtomicInteger();
            ReflectionTestUtils.setField(f.store, "workerNotifications", notifications);
            try (var subscription = notifications.subscribe(signals::incrementAndGet)) {
                long at = f.store.now();
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                f.store.transaction(
                                        () -> {
                                            assertEquals(
                                                    DEFERRED,
                                                    f.store.deferModelCapacity(
                                                            run, at + 1000, at + 60000));
                                            assertEquals(0, signals.get());
                                            throw new IllegalStateException("rollback");
                                        }));
                assertEquals("RUNNING", f.store.run(run.id()).status());
                assertEquals(0, f.store.modelCapacityDeadline(run.id()));
                assertEquals(0, value(f, "model_wait_attempts", run.id()));
                assertEquals(0, signals.get());
                assertEquals(DEFERRED, f.store.deferModelCapacity(run, at + 1000, at + 60000));
                assertEquals(1, signals.get());
                assertEquals(
                        1,
                        f.store.events(run.sessionId(), 0, 100).stream()
                                .filter(event -> event.getType().equals("run.requeued"))
                                .count());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void boundedExpirySkipsBusyTenantAndAdvancesPastItsPrefix(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.client("alpha");
            f.client("beta");
            var a = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var b = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
            var first = start(f, a, "first");
            var second = start(f, b, "second");
            long at = f.base.store.now();
            assertEquals(
                    DEFERRED, f.base.store.deferModelCapacity(first.run(), at + 1000, at + 60000));
            assertEquals(
                    DEFERRED, f.base.store.deferModelCapacity(second.run(), at + 1000, at + 60000));
            f.base.db.update(
                    "UPDATE agent_run SET model_wait_deadline=1 WHERE run_id=?", first.run().id());
            f.base.db.update(
                    "UPDATE agent_run SET model_wait_deadline=2 WHERE run_id=?", second.run().id());
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var held =
                    threads.submit(
                            () ->
                                    f.base.store.transaction(
                                            () -> {
                                                f.base.db.queryForList(
                                                        "SELECT tenant_id FROM agent_tenant_policy"
                                                                + " WHERE tenant_id=? FOR UPDATE",
                                                        ApiAccess.tenant("alpha"));
                                                locked.countDown();
                                                try {
                                                    if (!release.await(10, TimeUnit.SECONDS))
                                                        throw new IllegalStateException(
                                                                "fixture lock timeout");
                                                } catch (InterruptedException ex) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(ex);
                                                }
                                                return null;
                                            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                assertTimeout(
                        Duration.ofSeconds(2),
                        () -> assertEquals(0, f.base.store.expireModelCapacityWaits(1)));
                assertEquals(1, f.base.store.expireModelCapacityWaits(1));
                assertEquals("CREATED", f.base.store.run(first.run().id()).status());
                assertEquals("FAILED", f.base.store.run(second.run().id()).status());
            } finally {
                release.countDown();
                held.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, f.base.store.expireModelCapacityWaits(1));
            assertEquals("FAILED", f.base.store.run(first.run().id()).status());
            assertEquals(0, f.base.store.expireModelCapacityWaits(1));
        }
    }
}
