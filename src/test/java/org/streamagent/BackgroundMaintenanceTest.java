package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.infrastructure.observability.TaskMetrics;

import java.util.concurrent.*;
import java.util.stream.Stream;

class BackgroundMaintenanceTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static TaskMetrics metrics(
            DurableStoreTest.Fixture f, SimpleMeterRegistry meters, String role) {
        return new TaskMetrics(
                f.db,
                meters,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                new DeploymentSettings(role),
                5000);
    }

    static String expired(DurableStoreTest.Fixture f, String text) {
        var binding = DurableStoreTest.bind(f.store);
        var accepted = f.store.accept(binding, DurableStoreTest.command(1, text));
        var run = f.store.claim(accepted.runId(), "worker", 10000);
        f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
        return run.id();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void recoveryProcessesOnlyTheConfiguredBatchAndPreservesFencing(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var ids = java.util.List.of(expired(f, "a"), expired(f, "b"), expired(f, "c"));
            assertEquals(1, f.store.recoverExpired(1, 5000));
            assertEquals(
                    1,
                    ids.stream()
                            .filter(id -> f.store.run(id).status().equals("RECOVERY_REQUIRED"))
                            .count());
            assertEquals(2, f.store.recoverExpired(32, 5000));
            assertEquals(0, f.store.recoverExpired(32, 5000));
            for (String id : ids) assertEquals("RECOVERY_REQUIRED", f.store.run(id).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void slowCandidateQueryDoesNotConsumeTheProcessingBudget(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            String id = expired(f, "slow candidate selection");
            var db = org.mockito.Mockito.spy(f.db);
            org.mockito.Mockito.doAnswer(
                            call -> {
                                Thread.sleep(30);
                                return call.callRealMethod();
                            })
                    .when(db)
                    .queryForList(
                            org.mockito.ArgumentMatchers.startsWith(
                                    "SELECT run_id,session_id,lease_until"),
                            org.mockito.ArgumentMatchers.any(Object[].class));
            var store =
                    new org.streamagent.infrastructure.persistence.DurableStore(
                            db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(db.getDataSource())),
                            new com.fasterxml.jackson.databind.ObjectMapper());
            assertEquals(1, store.recoverExpired(1, 1));
            assertEquals("RECOVERY_REQUIRED", store.run(id).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void recoverySkipsLockedSessionsAndContinuesOtherSessions(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String locked = expired(f, "locked"), other = expired(f, "other");
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Future<?> holder =
                    threads.submit(
                            () ->
                                    f.store.sessionTransaction(
                                            f.store.run(locked).sessionId(),
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    if (!release.await(10, TimeUnit.SECONDS))
                                                        throw new IllegalStateException(
                                                                "fixture lock deadline");
                                                } catch (InterruptedException failure) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(failure);
                                                }
                                                return null;
                                            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(1, f.store.recoverExpired(32, 5000));
                assertEquals("RUNNING", f.store.run(locked).status());
                assertEquals("RECOVERY_REQUIRED", f.store.run(other).status());
            } finally {
                release.countDown();
                holder.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, f.store.recoverExpired(32, 5000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void lockedFirstPageCannotStarveLaterExpiredRuns(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String locked = expired(f, "locked-first"), other = expired(f, "later");
            f.db.update("UPDATE agent_run SET lease_until=1 WHERE run_id=?", other);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Future<?> holder =
                    threads.submit(
                            () ->
                                    f.store.sessionTransaction(
                                            f.store.run(locked).sessionId(),
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    if (!release.await(10, TimeUnit.SECONDS))
                                                        throw new IllegalStateException(
                                                                "fixture deadline");
                                                } catch (InterruptedException ex) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(ex);
                                                }
                                                return null;
                                            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, f.store.recoverExpired(1, 5000));
                assertEquals(1, f.store.recoverExpired(1, 5000));
                assertEquals("RECOVERY_REQUIRED", f.store.run(other).status());
            } finally {
                release.countDown();
                holder.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, f.store.recoverExpired(1, 5000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void workerRepairsMalformedAndNullSnapshotsWithoutGatewayPublishing(String backend)
            throws Exception {
        var workerMeters = new SimpleMeterRegistry();
        var gatewayMeters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var worker = metrics(f, workerMeters, "worker");
            var gateway = metrics(f, gatewayMeters, "gateway");
            worker.collect();
            gateway.collect();
            for (String invalid : java.util.List.of("{broken", "null", "{}")) {
                f.db.update(
                        "UPDATE agent_task_metrics_snapshot SET snapshot_json=?,next_at=0",
                        invalid);
                assertDoesNotThrow(gateway::collect);
                assertEquals(
                        invalid,
                        f.db.queryForObject(
                                "SELECT snapshot_json FROM agent_task_metrics_snapshot",
                                String.class));
                assertDoesNotThrow(worker::collect);
                assertNotEquals(
                        invalid,
                        f.db.queryForObject(
                                "SELECT snapshot_json FROM agent_task_metrics_snapshot",
                                String.class));
            }
            String encoded =
                    f.db.queryForObject(
                            "SELECT snapshot_json FROM agent_task_metrics_snapshot", String.class);
            var future =
                    (com.fasterxml.jackson.databind.node.ObjectNode)
                            new com.fasterxml.jackson.databind.ObjectMapper().readTree(encoded);
            ((com.fasterxml.jackson.databind.node.ObjectNode) future.path("counts"))
                    .put("COMPLETED", 7);
            future.put("futureField", true);
            f.db.update(
                    "UPDATE agent_task_metrics_snapshot SET snapshot_json=?", future.toString());
            assertDoesNotThrow(gateway::collect);
            assertEquals(
                    7,
                    gatewayMeters
                            .get("agent.tasks.persisted")
                            .tag("status", "COMPLETED")
                            .gauge()
                            .value());
        } finally {
            workerMeters.close();
            gatewayMeters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void replicasShareOneSnapshotAndOnlyWorkerRefreshesAfterTheInterval(String backend) {
        var firstMeters = new SimpleMeterRegistry();
        var secondMeters = new SimpleMeterRegistry();
        var gatewayMeters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var first = metrics(f, firstMeters, "worker");
            var second = metrics(f, secondMeters, "worker");
            var gateway = metrics(f, gatewayMeters, "gateway");
            first.collect();
            long at =
                    f.db.queryForObject(
                            "SELECT collected_at FROM agent_task_metrics_snapshot", Long.class);
            var binding = DurableStoreTest.bind(f.store);
            f.store.accept(binding, DurableStoreTest.command(1, "new task"));
            second.collect();
            assertEquals(
                    0,
                    secondMeters
                            .get("agent.tasks.persisted")
                            .tag("status", "CREATED")
                            .gauge()
                            .value());
            assertEquals(
                    at,
                    f.db.queryForObject(
                            "SELECT collected_at FROM agent_task_metrics_snapshot", Long.class));
            f.db.update("UPDATE agent_task_metrics_snapshot SET next_at=0");
            gateway.collect();
            assertEquals(
                    0,
                    gatewayMeters
                            .get("agent.tasks.persisted")
                            .tag("status", "CREATED")
                            .gauge()
                            .value());
            second.collect();
            assertEquals(
                    1,
                    secondMeters
                            .get("agent.tasks.persisted")
                            .tag("status", "CREATED")
                            .gauge()
                            .value());
            gateway.collect();
            assertEquals(
                    1,
                    gatewayMeters
                            .get("agent.tasks.persisted")
                            .tag("status", "CREATED")
                            .gauge()
                            .value());
        } finally {
            firstMeters.close();
            secondMeters.close();
            gatewayMeters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredCollectorLeaseCanBeTakenOverButActiveLeaseCannot(String backend) {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var metrics = metrics(f, meters, "worker");
            f.db.update(
                    "UPDATE agent_task_metrics_snapshot SET lease_token='prior',lease_until=?",
                    f.store.now() + 60000);
            metrics.collect();
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT collected_at FROM agent_task_metrics_snapshot", Long.class));
            f.db.update("UPDATE agent_task_metrics_snapshot SET lease_until=0");
            metrics.collect();
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT collected_at FROM agent_task_metrics_snapshot",
                                    Long.class)
                            > 0);
            assertNull(
                    f.db.queryForObject(
                            "SELECT lease_token FROM agent_task_metrics_snapshot", String.class));
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredOwnerCannotPublishOverANewOwnersSnapshot(String backend) {
        var firstMeters = new SimpleMeterRegistry();
        var secondMeters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var first = metrics(f, firstMeters, "worker");
            var second = metrics(f, secondMeters, "worker");
            String oldToken =
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(first, "claim");
            assertNotNull(oldToken);
            f.db.update("UPDATE agent_task_metrics_snapshot SET lease_until=0");
            String newToken =
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(second, "claim");
            assertNotNull(newToken);
            assertNotEquals(oldToken, newToken);
            var next =
                    new TaskMetrics.Snapshot(
                            java.util.Map.of("COMPLETED", 7L),
                            java.util.Map.of(),
                            0,
                            0,
                            0,
                            f.store.now());
            assertEquals(
                    Boolean.FALSE,
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                            first, "publish", oldToken, next));
            assertEquals(
                    "{}",
                    f.db.queryForObject(
                            "SELECT snapshot_json FROM agent_task_metrics_snapshot", String.class));
            assertEquals(
                    Boolean.TRUE,
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                            second, "publish", newToken, next));
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT snapshot_json FROM agent_task_metrics_snapshot",
                                    String.class)
                            .contains("COMPLETED"));
        } finally {
            firstMeters.close();
            secondMeters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedAggregationRetainsPriorSnapshotAndReleasesItsLeaseWithBackoff(String backend) {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var metrics = metrics(f, meters, "worker");
            metrics.collect();
            String prior =
                    f.db.queryForObject(
                            "SELECT snapshot_json FROM agent_task_metrics_snapshot", String.class);
            f.db.update("UPDATE agent_task_metrics_snapshot SET next_at=0");
            f.db.execute("ALTER TABLE agent_tool_permit RENAME TO metric_test_permit");
            try {
                assertThrows(RuntimeException.class, metrics::collect);
            } finally {
                f.db.execute("ALTER TABLE metric_test_permit RENAME TO agent_tool_permit");
            }
            assertEquals(
                    prior,
                    f.db.queryForObject(
                            "SELECT snapshot_json FROM agent_task_metrics_snapshot", String.class));
            assertNull(
                    f.db.queryForObject(
                            "SELECT lease_token FROM agent_task_metrics_snapshot", String.class));
            assertTrue(
                    f.db.queryForObject(
                                    "SELECT next_at FROM agent_task_metrics_snapshot", Long.class)
                            > f.store.now());
        } finally {
            meters.close();
        }
    }
}
