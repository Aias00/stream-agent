package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.observability.LoginCleanupMetrics;

import java.util.*;
import java.util.stream.Stream;

class LoginCleanupTest {
    static final class Meters extends SimpleMeterRegistry implements AutoCloseable {}

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentWorkersReportActualDeletesAndEventuallyDrainWithoutDeletingLiveAccess(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var first = new Meters();
                var second = new Meters();
                var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var login = s.login("alice");
            String id = s.logins.cookie(login.cookie()).id();
            ReflectionTestUtils.setField(
                    s.logins, "cleanupMetrics", new LoginCleanupMetrics(first, s.settings));
            ReflectionTestUtils.setField(
                    s.second, "cleanupMetrics", new LoginCleanupMetrics(second, s.settings));
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 2005; i++)
                rows.add(new Object[] {String.format(Locale.ROOT, "%064d", i), id});
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_login_token(token_hash,session_id,permissions_json,expires_at,created_at)"
                        + " VALUES(?,?,'[]',1,1)",
                    rows);
            var gate = new java.util.concurrent.CountDownLatch(1);
            var jobs = new ArrayList<java.util.concurrent.Future<?>>();
            for (var node : List.of(s.logins, s.second))
                jobs.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    node.cleanup();
                                    return null;
                                }));
            gate.countDown();
            for (var job : jobs) job.get(15, java.util.concurrent.TimeUnit.SECONDS);
            double deleted =
                    first.get("agent.login.cleanup.deleted")
                                    .tag("table", "tokens")
                                    .counter()
                                    .count()
                            + second.get("agent.login.cleanup.deleted")
                                    .tag("table", "tokens")
                                    .counter()
                                    .count();
            assertEquals(
                    2005,
                    deleted
                            + f.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_login_token WHERE expires_at=1",
                                    Integer.class));
            assertTrue(deleted <= 2000);
            for (int i = 0; i < 3; i++) {
                s.logins.cleanup();
                s.second.cleanup();
            }
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_token", Integer.class));
            assertNotNull(s.identity(login));
            assertEquals(
                    2005,
                    first.get("agent.login.cleanup.deleted")
                                    .tag("table", "tokens")
                                    .counter()
                                    .count()
                            + second.get("agent.login.cleanup.deleted")
                                    .tag("table", "tokens")
                                    .counter()
                                    .count());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cleanupFailureDoesNotStarveOtherTablesAndSuccessReportsOnlyBoundedWork(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var meters = new Meters()) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var login = s.login("alice");
            String id = s.logins.cookie(login.cookie()).id();
            ReflectionTestUtils.setField(
                    s.logins, "cleanupMetrics", new LoginCleanupMetrics(meters, s.settings));
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 1005; i++)
                rows.add(new Object[] {String.format(Locale.ROOT, "%064d", i), id});
            f.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_login_token(token_hash,session_id,permissions_json,expires_at,created_at)"
                        + " VALUES(?,?,'[]',1,1)",
                    rows);
            f.db.update(
                    "INSERT INTO agent_login_throttle(bucket_hash,window_start,attempts)"
                            + " VALUES('expired',1,1)");
            // Existing constraints make this a real SQL failure; other tables still run.
            f.db.execute("ALTER TABLE agent_oidc_flow RENAME TO saved_oidc_flow");
            s.logins.cleanup();
            assertEquals(
                    6,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token WHERE session_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    1000,
                    meters.get("agent.login.cleanup.deleted")
                            .tag("table", "tokens")
                            .counter()
                            .count());
            assertEquals(
                    1,
                    meters.get("agent.login.cleanup.batch.full")
                            .tag("table", "tokens")
                            .gauge()
                            .value());
            assertEquals(
                    1,
                    meters.get("agent.login.cleanup.failures")
                            .tag("table", "oidc_flows")
                            .counter()
                            .count());
            assertEquals(
                    0,
                    meters.get("agent.login.cleanup.last.success")
                            .tag("table", "oidc_flows")
                            .gauge()
                            .value());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_throttle WHERE bucket_hash='expired'",
                            Integer.class));
            assertNotNull(s.identity(login));
            f.db.execute("ALTER TABLE saved_oidc_flow RENAME TO agent_oidc_flow");
            s.logins.cleanup();
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token WHERE session_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    1005,
                    meters.get("agent.login.cleanup.deleted")
                            .tag("table", "tokens")
                            .counter()
                            .count());
            assertEquals(
                    0,
                    meters.get("agent.login.cleanup.batch.full")
                            .tag("table", "tokens")
                            .gauge()
                            .value());
            assertTrue(
                    meters.get("agent.login.cleanup.last.success")
                                    .tag("table", "oidc_flows")
                                    .gauge()
                                    .value()
                            > 0);
            assertEquals(1, meters.get("agent.login.cleanup.enabled").gauge().value());
            for (var meter : meters.getMeters())
                assertTrue(
                        meter.getId().getTags().stream()
                                .allMatch(tag -> tag.getKey().equals("table")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void firstTableAndClockFailuresAreObservableAndNonWorkerDoesNotClean(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var meters = new Meters()) {
            var s = new UserLoginsTest.Setup(f);
            ReflectionTestUtils.setField(
                    s.logins, "cleanupMetrics", new LoginCleanupMetrics(meters, s.settings));
            f.db.update(
                    "INSERT INTO agent_login_throttle(bucket_hash,window_start,attempts)"
                            + " VALUES('expired',1,1)");
            ReflectionTestUtils.setField(
                    s.logins,
                    "deployment",
                    new org.streamagent.bootstrap.deployment.DeploymentSettings("gateway"));
            s.logins.cleanup();
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_throttle", Integer.class));
            ReflectionTestUtils.setField(
                    s.logins,
                    "deployment",
                    new org.streamagent.bootstrap.deployment.DeploymentSettings("worker"));
            f.db.execute("ALTER TABLE agent_login_token RENAME TO saved_login_token");
            s.logins.cleanup();
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_throttle", Integer.class));
            assertEquals(
                    1,
                    meters.get("agent.login.cleanup.failures")
                            .tag("table", "tokens")
                            .counter()
                            .count());
            f.db.execute("ALTER TABLE saved_login_token RENAME TO agent_login_token");
            var broken = org.mockito.Mockito.spy(f.store);
            org.mockito.Mockito.doThrow(
                            new org.springframework.jdbc.CannotGetJdbcConnectionException(
                                    "injected"))
                    .when(broken)
                    .now();
            ReflectionTestUtils.setField(s.logins, "store", broken);
            s.logins.cleanup();
            assertEquals(
                    2,
                    meters.get("agent.login.cleanup.failures")
                            .tag("table", "tokens")
                            .counter()
                            .count());
        }
    }
}
