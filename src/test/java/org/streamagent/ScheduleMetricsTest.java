package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.observability.ScheduleMetrics;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;
import java.util.stream.Stream;

class ScheduleMetricsTest {
    private static final class Meters extends SimpleMeterRegistry implements AutoCloseable {}

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static void schedule(
            DurableStoreTest.Fixture f,
            String client,
            String id,
            boolean enabled,
            int interval,
            long due) {
        f.db.update(
                "INSERT INTO agent_application_schedule"
                    + " (client_id,schedule_id,revision,job_key,business_tenant,business_subject,"
                    + " enabled,interval_seconds,next_run_at)"
                    + " VALUES(?,?,0,'job','tenant','user',?,?,?)",
                client,
                id,
                enabled,
                interval,
                due);
    }

    private static String run(
            DurableStoreTest.Fixture f,
            String client,
            String id,
            String status,
            long leaseUntil,
            long createdAt) {
        String run = UUID.randomUUID().toString();
        f.db.update(
                "INSERT INTO agent_application_schedule_run"
                        + " (run_id,client_id,schedule_id,business_tenant,business_subject,job_key,"
                        + " lease_hash,lease_until,status,created_at)"
                        + " VALUES(?,?,?,'tenant','user','job','hash',?,?,?)",
                run,
                client,
                id,
                leaseUntil,
                status,
                createdAt);
        f.db.update(
                "UPDATE agent_application_schedule SET active_run=? WHERE client_id=? AND"
                        + " schedule_id=?",
                run,
                client,
                id);
        return run;
    }

    private static double gauge(SimpleMeterRegistry meters, String name, String client) {
        return meters.get("agent.schedule." + name).tag("client_id", client).gauge().value();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void snapshotsReportHealthyBlockedExpiredAndOverdueSchedules(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var meters = new Meters()) {
            var metrics = new ScheduleMetrics(f.db, meters, false);
            metrics.collect();
            assertTrue(meters.find("agent.schedule.blocked.runs").gauges().isEmpty());
            assertEquals(0, meters.get("agent.outbox.relay.enabled").gauge().value());
            long now = DatabaseClock.now(f.db);
            schedule(f, "alpha", "unknown", true, 30, now + 600000);
            schedule(f, "alpha", "expired", false, 30, now - 600000);
            schedule(f, "alpha", "overdue", true, 60, now + 600000);
            schedule(f, "alpha", "shorter", true, 30, now + 600000);
            schedule(f, "alpha", "disabled", false, 30, 0);
            schedule(f, "beta", "healthy", true, 30, 0);
            schedule(f, "disabled-only", "job", false, 30, 0);
            run(f, "beta", "healthy", "RUNNING", now + 600000, now - 30000);
            metrics.collect();
            var original =
                    meters.get("agent.schedule.blocked.runs").tag("client_id", "alpha").gauge();
            for (String client : List.of("alpha", "beta", "disabled-only")) {
                assertEquals(0, gauge(meters, "blocked.runs", client));
                assertEquals(0, gauge(meters, "blocked.oldest.seconds", client));
                assertEquals(0, gauge(meters, "overdue.intervals", client));
            }
            run(f, "alpha", "unknown", "UNKNOWN", now - 30000, now - 120000);
            metrics.collect();
            assertEquals(1, gauge(meters, "blocked.runs", "alpha"));
            assertEquals(120, gauge(meters, "blocked.oldest.seconds", "alpha"), 5);
            assertEquals(0, gauge(meters, "overdue.intervals", "alpha"));
            // An expired RUNNING lease blocks even before a claim converts it to UNKNOWN;
            // disabling a schedule does not clear an active run requiring reconciliation.
            String expired = run(f, "alpha", "expired", "RUNNING", now - 10000, now - 60000);
            f.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=? WHERE client_id='alpha'"
                            + " AND schedule_id='overdue'",
                    now - 240000);
            f.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=? WHERE client_id='alpha'"
                            + " AND schedule_id='shorter'",
                    now - 90000);
            metrics.collect();
            assertSame(
                    original,
                    meters.get("agent.schedule.blocked.runs").tag("client_id", "alpha").gauge());
            assertEquals(2, gauge(meters, "blocked.runs", "alpha"));
            assertEquals(120, gauge(meters, "blocked.oldest.seconds", "alpha"), 5);
            assertEquals(4, gauge(meters, "overdue.intervals", "alpha"), 0.1);
            assertEquals(0, gauge(meters, "blocked.runs", "beta"));
            assertEquals(0, gauge(meters, "overdue.intervals", "disabled-only"));
            assertEquals(
                    "RUNNING",
                    f.db.queryForObject(
                            "SELECT status FROM agent_application_schedule_run WHERE run_id=?",
                            String.class,
                            expired));
            f.db.update(
                    "UPDATE agent_application_schedule SET active_run=NULL WHERE"
                            + " client_id='alpha'");
            metrics.collect();
            assertEquals(0, gauge(meters, "blocked.runs", "alpha"));
            assertEquals(0, gauge(meters, "blocked.oldest.seconds", "alpha"));
            f.db.update("DELETE FROM agent_application_schedule_run WHERE client_id='alpha'");
            f.db.update("DELETE FROM agent_application_schedule WHERE client_id='alpha'");
            metrics.collect();
            assertNull(
                    meters.find("agent.schedule.blocked.runs").tag("client_id", "alpha").gauge());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void livenessEnabledAndUnreconciledIncludeDetachedAdvanceRuns(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var meters = new Meters()) {
            long now = DatabaseClock.now(f.db);
            schedule(f, "alpha", "block", false, 30, now);
            schedule(f, "alpha", "advance", true, 30, now);
            schedule(f, "beta", "disabled", false, 30, now);
            f.db.update(
                    "UPDATE agent_application_schedule SET on_unknown='ADVANCE' WHERE"
                            + " schedule_id='advance'");
            String block = run(f, "alpha", "block", "UNKNOWN", now - 1000, now - 120000);
            String advance = run(f, "alpha", "advance", "UNKNOWN", now - 1000, now - 60000);
            f.db.update(
                    "UPDATE agent_application_schedule SET active_run=NULL WHERE"
                            + " schedule_id='advance'");
            f.db.update(
                    "INSERT INTO agent_application_schedule_executor VALUES('alpha',?)",
                    now - 650000);
            var metrics = new ScheduleMetrics(f.db, meters, false);
            metrics.collect();
            assertEquals(1, gauge(meters, "blocked.runs", "alpha"));
            assertEquals(2, gauge(meters, "unreconciled.runs", "alpha"));
            assertEquals(1, gauge(meters, "enabled", "alpha"));
            assertEquals(0, gauge(meters, "enabled", "beta"));
            assertEquals(650, gauge(meters, "executor.last.seen.seconds", "alpha"), 5);
            assertTrue(gauge(meters, "executor.last.seen.seconds", "beta") > 600);
            f.db.update(
                    "UPDATE agent_application_schedule_run SET"
                            + " status='COMPLETED',completed_late_at=? WHERE run_id=?",
                    now,
                    advance);
            f.db.update(
                    "UPDATE agent_application_schedule_run SET status='RECONCILED' WHERE run_id=?",
                    block);
            f.db.update(
                    "UPDATE agent_application_schedule_executor SET last_seen_at=? WHERE"
                            + " client_id='alpha'",
                    now);
            metrics.collect();
            assertEquals(0, gauge(meters, "unreconciled.runs", "alpha"));
            assertEquals(0, gauge(meters, "blocked.runs", "alpha"));
            assertEquals(0, gauge(meters, "executor.last.seen.seconds", "alpha"), 5);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void relayEnabledIsDeploymentLocal(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var enabled = new Meters();
                var disabled = new Meters()) {
            new ScheduleMetrics(f.db, enabled, true);
            new ScheduleMetrics(f.db, disabled, false);
            assertEquals(1, enabled.get("agent.outbox.relay.enabled").gauge().value());
            assertEquals(0, disabled.get("agent.outbox.relay.enabled").gauge().value());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void clientSeriesStayBoundedAndEvictedClientsAreRemoved(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend);
                var meters = new Meters()) {
            for (int i = 0; i <= ScheduleMetrics.MAX_CLIENTS; i++) {
                schedule(f, "client-%03d".formatted(i), "job", false, 30, 0);
            }
            var metrics = new ScheduleMetrics(f.db, meters, false);
            metrics.collect();
            for (String name :
                    List.of(
                            "blocked.runs",
                            "blocked.oldest.seconds",
                            "overdue.intervals",
                            "unreconciled.runs",
                            "enabled",
                            "executor.last.seen.seconds")) {
                assertEquals(256, meters.find("agent.schedule." + name).gauges().size());
            }
            assertNull(
                    meters.find("agent.schedule.blocked.runs")
                            .tag("client_id", "client-256")
                            .gauge());
            f.db.update("DELETE FROM agent_application_schedule WHERE client_id='client-000'");
            metrics.collect();
            assertEquals(256 * 6 + 1, meters.getMeters().size());
            assertNull(
                    meters.find("agent.schedule.blocked.runs")
                            .tag("client_id", "client-000")
                            .gauge());
            assertNotNull(
                    meters.find("agent.schedule.blocked.runs")
                            .tag("client_id", "client-256")
                            .gauge());

            String sql = (String) ReflectionTestUtils.getField(ScheduleMetrics.class, "QUERY");
            long now = DatabaseClock.now(f.db);
            var plan = f.db.queryForList("EXPLAIN " + sql, now, now, now, now);
            System.out.println(
                    "Schedule metrics EXPLAIN ("
                            + (backend.equals("h2") ? "H2" : "MySQL")
                            + "): "
                            + plan);
            if (backend.equals("h2")) {
                String explain = plan.toString().toUpperCase(Locale.ROOT);
                assertTrue(explain.contains("GROUP SORTED"), explain);
                assertTrue(
                        explain.contains("IDX_APPLICATION_SCHEDULE_DUE")
                                || explain.split("PRIMARY_KEY", -1).length >= 3,
                        explain);
                assertTrue(
                        explain.contains("PRIMARY_KEY")
                                && explain.contains("RUN_ID = S.ACTIVE_RUN"),
                        explain);
                assertFalse(explain.contains("AGENT_APPLICATION_SCHEDULE_RUN.TABLESCAN"), explain);
            }
        }
    }
}
