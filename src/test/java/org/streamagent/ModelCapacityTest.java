package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.execution.WorkerNotifications;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

class ModelCapacityTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final class Nodes implements AutoCloseable {
        final DurableStoreTest.Fixture f;
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final ModelCapacitySettings settings = new ModelCapacitySettings();
        final ModelSettings models = new ModelSettings();
        final DurableStore second;
        final ModelCapacity first, other;

        Nodes(String backend, int concurrent, long rpm, long tpm) {
            f = new DurableStoreTest.Fixture(backend);
            models.setMode("compatible");
            settings.setEnabled(true);
            var bucket = settings.getBuckets().get("default");
            bucket.setMaxConcurrent(concurrent);
            bucket.setRequestsPerMinute(rpm);
            bucket.setTokensPerMinute(tpm);
            for (String id : List.of("route-a", "route-b")) {
                var route = new ModelSettings.Route();
                route.setBaseUrl("http://localhost:1/v1");
                models.getRoutes().put(id, route);
            }
            second =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            new ObjectMapper());
            first = node(f.db, f.store);
            other = node(f.db, second);
        }

        ModelCapacity node(JdbcTemplate db, DurableStore store) {
            return new ModelCapacity(db, store, settings, models, telemetry);
        }

        DurableStore.Run run() {
            var b = DurableStoreTest.bind(f.store);
            var accepted = f.store.accept(b, DurableStoreTest.command(1, "fixture"));
            return f.store.claim(accepted.runId(), UUID.randomUUID().toString(), 60000);
        }

        ModelCapacity.Permit acquire(
                ModelCapacity node,
                DurableStore store,
                DurableStore.Run run,
                String call,
                String route,
                String bucket,
                long tokens) {
            var result = new AtomicReference<ModelCapacity.Permit>();
            if (!store.fenced(run, () -> result.set(node.admit(run, call, route, bucket, tokens))))
                throw new CancellationException("fenced");
            return result.get();
        }

        ModelCapacity.Permit acquire(
                ModelCapacity node, DurableStore store, DurableStore.Run run, long tokens) {
            return acquire(
                    node, store, run, UUID.randomUUID().toString(), "default", "default", tokens);
        }

        int size() {
            return f.db.queryForObject("SELECT COUNT(*) FROM agent_model_permit", Integer.class);
        }

        long requests() {
            return f.db.queryForObject(
                    "SELECT COALESCE(SUM(request_count),0) FROM agent_model_capacity_window",
                    Long.class);
        }

        long tokens() {
            return f.db.queryForObject(
                    "SELECT COALESCE(SUM(reserved_tokens),0) FROM agent_model_capacity_window",
                    Long.class);
        }

        public void close() {
            meters.close();
            f.close();
        }
    }

    @Test
    void legacyFailureConstructionDoesNotAuthorizeRetry() {
        for (String code :
                List.of(
                        "model_capacity_exceeded",
                        "model_capacity_policy_mismatch",
                        "model_capacity_call_expired")) {
            var failure = new ModelCapacity.Limited(code);
            assertEquals(code, failure.code());
            assertFalse(failure.temporary());
            assertEquals(0, failure.retryAt());
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelCapacity.Limited("model_capacity_policy_mismatch", 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelCapacity.Limited("model_capacity_exceeded", -1));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentSaturationHasBoundedRetryWithoutChargingRejectedAdmission(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var first = n.run();
            var waiting = n.run();
            try (var held = n.acquire(n.first, n.f.store, first, 40)) {
                long before = n.second.now();
                var failure =
                        assertThrows(
                                ModelCapacity.Limited.class,
                                () -> n.acquire(n.other, n.second, waiting, 20));
                long after = n.second.now();
                assertEquals("model_capacity_exceeded", failure.code());
                assertTrue(failure.temporary());
                assertTrue(failure.retryAt() >= before + 1000);
                assertTrue(failure.retryAt() <= after + 1000);
                assertEquals(1, n.size());
                assertEquals(1, n.requests());
                assertEquals(40, n.tokens());
                assertEquals(
                        1,
                        n.meters
                                .get("agent.operations")
                                .tags("operation", "agent.model.admission", "outcome", "accepted")
                                .counter()
                                .count());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oversizedRequestNeverWaitsBehindAConcurrentCallOrChargesTheWindow(String backend) {
        try (var n = new Nodes(backend, 1, 1, 100)) {
            var waiting = n.run();
            var initial =
                    assertThrows(
                            ModelCapacity.Limited.class,
                            () -> n.acquire(n.other, n.second, waiting, 101));
            assertEquals("model_capacity_exceeded", initial.code());
            assertFalse(initial.temporary());
            assertEquals(0, initial.retryAt());
            assertEquals(0, n.size());
            assertEquals(0, n.requests());
            assertEquals(0, n.tokens());
            try (var held = n.acquire(n.first, n.f.store, n.run(), 80)) {
                var failure =
                        assertThrows(
                                ModelCapacity.Limited.class,
                                () -> n.acquire(n.other, n.second, waiting, 101));
                assertEquals("model_capacity_exceeded", failure.code());
                assertFalse(failure.temporary());
                assertEquals(0, failure.retryAt());
                assertEquals(1, n.size());
                assertEquals(1, n.requests());
                assertEquals(80, n.tokens());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tokenSaturationWaitsForThePersistedWindowEvenWhenTheClockMovesBackwards(String backend) {
        try (var n = new Nodes(backend, 2, 0, 100)) {
            var run = n.run();
            try (var permit = n.acquire(n.first, n.f.store, run, 60)) {}
            n.f.db.update("UPDATE agent_model_capacity_window SET minute_start=minute_start+60000");
            long minute =
                    n.f.db.queryForObject(
                            "SELECT minute_start FROM agent_model_capacity_window WHERE"
                                    + " bucket_id='default'",
                            Long.class);
            var failure =
                    assertThrows(
                            ModelCapacity.Limited.class,
                            () -> n.acquire(n.other, n.second, run, 41));
            assertTrue(failure.temporary());
            assertEquals(minute + 60000, failure.retryAt());
            assertEquals(0, n.size());
            assertEquals(1, n.requests());
            assertEquals(60, n.tokens());
            assertEquals(
                    1,
                    n.meters
                            .get("agent.operations")
                            .tags("operation", "agent.model.admission", "outcome", "accepted")
                            .counter()
                            .count());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentWorkersAndSessionsShareTheBucket(String backend) throws Exception {
        try (var n = new Nodes(backend, 3, 0, 0);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var runs = new ArrayList<DurableStore.Run>();
            for (int i = 0; i < 16; i++) runs.add(n.run());
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<ModelCapacity.Permit>>();
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(i);
                boolean first = i % 2 == 0;
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return n.acquire(
                                                first ? n.first : n.other,
                                                first ? n.f.store : n.second,
                                                run,
                                                20);
                                    } catch (ModelCapacity.Limited limited) {
                                        assertEquals("model_capacity_exceeded", limited.code());
                                        return null;
                                    }
                                }));
            }
            gate.countDown();
            var permits = new ArrayList<ModelCapacity.Permit>();
            for (var attempt : attempts) {
                var permit = attempt.get(20, TimeUnit.SECONDS);
                if (permit != null) permits.add(permit);
            }
            assertEquals(3, permits.size());
            assertEquals(3, n.size());
            assertEquals(3, n.requests());
            assertEquals(60, n.tokens());
            var metrics = new TaskMetrics(n.f.db, n.meters);
            metrics.collect();
            assertEquals(3, n.meters.get("agent.models.permits").gauge().value());
            assertEquals(
                    3,
                    n.meters
                            .get("agent.operations")
                            .tags("operation", "agent.model.admission", "outcome", "accepted")
                            .counter()
                            .count());
            permits.forEach(ModelCapacity.Permit::close);
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void routeAliasesShareCapacityAndCannotChooseArbitraryBuckets(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var a = n.run();
            var b = n.run();
            try (var held =
                    n.acquire(
                            n.first,
                            n.f.store,
                            a,
                            UUID.randomUUID().toString(),
                            "route-a",
                            "default",
                            10)) {
                assertEquals(
                        "model_capacity_exceeded",
                        assertThrows(
                                        ModelCapacity.Limited.class,
                                        () ->
                                                n.acquire(
                                                        n.other,
                                                        n.second,
                                                        b,
                                                        UUID.randomUUID().toString(),
                                                        "route-b",
                                                        "default",
                                                        10))
                                .code());
                var mismatch =
                        assertThrows(
                                ModelCapacity.Limited.class,
                                () ->
                                        n.acquire(
                                                n.other,
                                                n.second,
                                                b,
                                                UUID.randomUUID().toString(),
                                                "route-b",
                                                "unknown",
                                                10));
                assertEquals("model_capacity_policy_mismatch", mismatch.code());
                assertFalse(mismatch.temporary());
                assertEquals(0, mismatch.retryAt());
            }
            try (var permit = n.acquire(n.other, n.second, b, 10)) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void independentBucketsHaveIndependentLimits(String backend) {
        try (var n = new Nodes(backend, 1, 1, 20)) {
            var separate = new ModelCapacitySettings.Bucket();
            separate.setMaxConcurrent(1);
            separate.setRequestsPerMinute(1);
            separate.setTokensPerMinute(20);
            n.settings.getBuckets().put("separate", separate);
            n.models.getRoutes().get("route-b").setCapacityBucket("separate");
            var first = n.node(n.f.db, n.f.store);
            var other = n.node(n.f.db, n.second);
            var a = n.run();
            var b = n.run();
            try (var left = n.acquire(first, n.f.store, a, 20);
                    var right =
                            n.acquire(
                                    other,
                                    n.second,
                                    b,
                                    UUID.randomUUID().toString(),
                                    "route-b",
                                    "separate",
                                    20)) {
                assertEquals(2, n.size());
                assertEquals(2, n.requests());
                assertEquals(40, n.tokens());
                assertThrows(ModelCapacity.Limited.class, () -> n.acquire(other, n.second, b, 1));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void fixedMinuteRateAndTokenReservationsAreNotRefunded(String backend) {
        try (var n = new Nodes(backend, 3, 2, 100)) {
            var run = n.run();
            try (var ignored = n.acquire(n.first, n.f.store, run, 60)) {}
            assertEquals(
                    "model_capacity_exceeded",
                    assertThrows(
                                    ModelCapacity.Limited.class,
                                    () -> n.acquire(n.other, n.second, run, 41))
                            .code());
            try (var ignored = n.acquire(n.other, n.second, run, 40)) {}
            assertThrows(ModelCapacity.Limited.class, () -> n.acquire(n.first, n.f.store, run, 0));
            assertEquals(2, n.requests());
            assertEquals(100, n.tokens());
            assertEquals(0, n.size());
            n.f.db.update("UPDATE agent_model_capacity_window SET minute_start=minute_start-60000");
            assertThrows(
                    ModelCapacity.Limited.class, () -> n.acquire(n.first, n.f.store, run, 101));
            try (var ignored = n.acquire(n.first, n.f.store, run, 100)) {
                assertEquals(1, n.requests());
                assertEquals(100, n.tokens());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void backwardsClockCannotRefreshQuota(String backend) {
        try (var n = new Nodes(backend, 2, 1, 0)) {
            var run = n.run();
            try (var ignored = n.acquire(n.first, n.f.store, run, 1)) {}
            n.f.db.update("UPDATE agent_model_capacity_window SET minute_start=minute_start+60000");
            long minute =
                    n.f.db.queryForObject(
                            "SELECT minute_start FROM agent_model_capacity_window WHERE"
                                    + " bucket_id='default'",
                            Long.class);
            var failure =
                    assertThrows(
                            ModelCapacity.Limited.class,
                            () -> n.acquire(n.other, n.second, run, 1));
            assertTrue(failure.temporary());
            assertEquals(minute + 60000, failure.retryAt());
            assertEquals(1, n.requests());
            assertEquals(1, n.tokens());
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void admissionRollbackDoesNotChargeOrPublishAcceptance(String backend) {
        try (var n = new Nodes(backend, 2, 1, 100)) {
            n.first.checkConfiguration();
            var run = n.run();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            n.f.store.fenced(
                                    run,
                                    () -> {
                                        n.first.admit(
                                                run,
                                                UUID.randomUUID().toString(),
                                                "default",
                                                "default",
                                                100);
                                        throw new IllegalStateException(
                                                "later application quota rejected");
                                    }));
            assertEquals(0, n.size());
            assertEquals(0, n.requests());
            assertEquals(0, n.tokens());
            assertNull(
                    n.meters
                            .find("agent.operations")
                            .tags("operation", "agent.model.admission", "outcome", "accepted")
                            .counter());
            try (var ignored = n.acquire(n.other, n.second, run, 100)) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void policyDriftIncludesRouteMappingAndEnableSwitchButNotSecrets(String backend) {
        try (var n = new Nodes(backend, 2, 10, 1000)) {
            n.first.checkConfiguration();
            String original =
                    n.f.db.queryForObject(
                            "SELECT policy_json FROM agent_model_capacity_policy WHERE policy_id=1",
                            String.class);
            n.models.setApiKey("rotated-secret-fixture");
            n.models.setBaseUrl("http://localhost:3/v1");
            n.node(n.f.db, n.second).checkConfiguration();
            n.settings.getBuckets().get("default").setMaxConcurrent(8);
            var mismatch =
                    assertThrows(
                            ModelCapacity.Limited.class,
                            () -> n.node(n.f.db, n.second).checkConfiguration());
            assertEquals("model_capacity_policy_mismatch", mismatch.code());
            assertFalse(mismatch.temporary());
            assertEquals(0, mismatch.retryAt());
            n.settings.getBuckets().get("default").setMaxConcurrent(2);
            n.settings.getBuckets().put("extra", new ModelCapacitySettings.Bucket());
            n.models.getRoutes().get("route-a").setCapacityBucket("extra");
            assertThrows(
                    ModelCapacity.Limited.class,
                    () -> n.node(n.f.db, n.second).checkConfiguration());
            n.settings.setEnabled(false);
            var disabled = n.node(n.f.db, n.second);
            assertThrows(ModelCapacity.Limited.class, disabled::checkConfiguration);
            assertThrows(
                    ModelCapacity.Limited.class, () -> n.acquire(disabled, n.second, n.run(), 1));
            assertEquals(
                    original,
                    n.f.db.queryForObject(
                            "SELECT policy_json FROM agent_model_capacity_policy WHERE policy_id=1",
                            String.class));
            assertFalse(original.contains("localhost"));
            assertFalse(original.contains("secret"));
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledPolicyAlsoPreventsMixedWorkerEnablement(String backend) {
        try (var n = new Nodes(backend, 2, 0, 0)) {
            n.settings.setEnabled(false);
            var disabled = n.node(n.f.db, n.f.store);
            disabled.checkConfiguration();
            assertNull(n.acquire(disabled, n.f.store, n.run(), 10));
            assertEquals(0, n.size());
            assertEquals(0, n.requests());
            assertThrows(ModelCapacity.Limited.class, n.first::checkConfiguration);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredPermitAndLateOldReleaseCannotDeleteReplacement(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var run = n.run();
            String call = UUID.randomUUID().toString();
            var notifications = mock(WorkerNotifications.class);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    n.first, "workerNotifications", notifications);
            var old = n.acquire(n.first, n.f.store, run, call, "default", "default", 1);
            assertTrue(old.remaining().toSeconds() <= 120);
            n.f.db.update("UPDATE agent_model_permit SET lease_until=1 WHERE call_id=?", call);
            try (var next = n.acquire(n.other, n.second, run, call, "default", "default", 1)) {
                old.close();
                old.close();
                assertEquals(1, n.size());
                verifyNoInteractions(notifications);
            }
            assertEquals(0, n.size());
            var expired = assertThrows(ModelCapacity.Limited.class, old::remaining);
            assertFalse(expired.temporary());
            assertEquals(0, expired.retryAt());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void runLeaseExpiryDoesNotFreeThePhysicalModelSlot(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var run = n.run();
            var other = n.run();
            try (var permit = n.acquire(n.first, n.f.store, run, 10)) {
                n.f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
                assertThrows(
                        ModelCapacity.Limited.class, () -> n.acquire(n.other, n.second, other, 1));
            }
            try (var ignored = n.acquire(n.other, n.second, other, 1)) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedReleaseCanBeRetriedWithTheSameFencedToken(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var db = spy(n.f.db);
            var node = n.node(db, n.f.store);
            var run = n.run();
            var permit = n.acquire(node, n.f.store, run, 1);
            doThrow(
                            new org.springframework.dao.DataAccessResourceFailureException(
                                    "fixture unavailable"))
                    .doCallRealMethod()
                    .when(db)
                    .update(
                            eq("DELETE FROM agent_model_permit WHERE call_id=? AND permit_token=?"),
                            any(Object[].class));
            assertThrows(
                    org.springframework.dao.DataAccessResourceFailureException.class,
                    permit::close);
            assertEquals(1, n.size());
            permit.close();
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void releaseWakeupOnlyFollowsACommittedDeletionAndNotificationFailureCannotUndoIt(
            String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var db = spy(n.f.db);
            var node = n.node(db, n.f.store);
            var permit = n.acquire(node, n.f.store, n.run(), 1);
            var notifications = mock(WorkerNotifications.class);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    node, "workerNotifications", notifications);
            doAnswer(
                            invocation -> {
                                invocation.callRealMethod();
                                throw new org.springframework.dao
                                        .DataAccessResourceFailureException("fixture rollback");
                            })
                    .doCallRealMethod()
                    .when(db)
                    .update(
                            eq("DELETE FROM agent_model_permit WHERE call_id=? AND permit_token=?"),
                            any(Object[].class));
            assertThrows(
                    org.springframework.dao.DataAccessResourceFailureException.class,
                    permit::close);
            assertEquals(1, n.size());
            verifyNoInteractions(notifications);
            doAnswer(
                            invocation -> {
                                try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
                                    assertEquals(
                                            0,
                                            reader.submit(n::size)
                                                    .get(10, TimeUnit.SECONDS)
                                                    .intValue());
                                }
                                throw new IllegalStateException("fixture notification unavailable");
                            })
                    .when(notifications)
                    .committed();
            assertDoesNotThrow(permit::close);
            assertEquals(0, n.size());
            permit.close();
            verify(notifications, times(1)).committed();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void observationFailureCannotLoseAnAlreadyCommittedPermit(String backend) {
        try (var n = new Nodes(backend, 1, 0, 0)) {
            var broken = mock(ExecutionTelemetry.class);
            doThrow(new IllegalStateException("registry unavailable"))
                    .when(broken)
                    .event(anyString(), anyString());
            var node = new ModelCapacity(n.f.db, n.f.store, n.settings, n.models, broken);
            try (var permit = n.acquire(node, n.f.store, n.run(), 1)) {
                assertEquals(1, n.size());
                assertEquals(1, n.requests());
            }
            assertEquals(0, n.size());
        }
    }
}
