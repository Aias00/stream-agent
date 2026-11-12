package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

class ApplicationScheduleRecoveryTest {
    static final class Fixture implements AutoCloseable {
        final ApiPlatformTest.Fixture f;
        final ApplicationSchedules schedules;
        final ApiAccess.Principal caller;
        final String key;
        final Map<String, Object> run;
        final String id, token;

        Fixture(String backend, String policy) throws Exception {
            f = new ApiPlatformTest.Fixture(backend);
            f.client("alpha");
            key = f.key("alpha").apiKey();
            caller = f.access.authenticate(key, "schedules:execute");
            schedules = ApplicationSchedulesTest.service(f);
            schedules.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            0, "process", "", "", true, 30, 0, policy),
                    "admin");
            run = schedules.claim(caller, List.of("process"));
            id = (String) run.get("run_id");
            token = (String) run.get("lease_token");
        }

        void expire(boolean online) {
            long now = DatabaseClock.now(f.base.db);
            f.base.db.update(
                    "UPDATE agent_application_schedule_run SET lease_until=? WHERE run_id=?",
                    now - 1000,
                    id);
            f.base.db.update(
                    "UPDATE agent_application_schedule_executor SET last_seen_at=? WHERE"
                            + " client_id='alpha'",
                    now - (online ? 20000 : 120000));
        }

        Map<String, Object> row() {
            return f.base.db.queryForMap(
                    "SELECT * FROM agent_application_schedule_run WHERE run_id=?", id);
        }

        Map<String, Object> complete(boolean success, String code) {
            return schedules.updateRun(caller, id, token, false, success, code);
        }

        int audit(String action) {
            return f.base.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_admin_audit WHERE action_name=?",
                    Integer.class,
                    action);
        }

        public void close() {
            f.close();
        }
    }

    static void problem(String code, Runnable operation) {
        var error = assertThrows(ApiProblem.class, operation::run);
        assertEquals(409, error.status);
        assertEquals(code, error.code);
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void workerSweepClassifiesLivenessWithoutAnyClaimAndBlockRemainsActive(String backend)
            throws Exception {
        for (boolean online : List.of(false, true)) {
            try (var f = new Fixture(backend, "BLOCK")) {
                f.expire(online);
                new ApplicationScheduleMaintenance(f.schedules).sweep();
                assertEquals("UNKNOWN", f.row().get("status"));
                assertEquals(
                        online ? "EXECUTOR_LEASE_EXPIRED" : "EXECUTOR_OFFLINE",
                        f.row().get("code"));
                assertEquals(f.id, f.schedules.view("alpha", "job").get("active_run"));
                assertEquals(0, f.schedules.sweepExpired(1));
                problem(
                        "SCHEDULE_LEASE_LOST",
                        () -> f.schedules.updateRun(f.caller, f.id, f.token, true, null, null));
                assertEquals(true, f.schedules.claim(f.caller, List.of("process")).get("empty"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void expirySweepIsBoundedAndUnrelatedUnknownCannotAcceptReceipt(String backend)
            throws Exception {
        try (var f = new Fixture(backend, "BLOCK")) {
            for (String schedule : List.of("second", "third")) {
                f.schedules.save(
                        "alpha",
                        schedule,
                        new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                        "admin");
                f.schedules.claim(f.caller, List.of("process"));
            }
            f.f.base.db.update("UPDATE agent_application_schedule_run SET lease_until=1");
            assertEquals(1, f.schedules.sweepExpired(1));
            assertEquals(
                    1,
                    f.f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_schedule_run WHERE"
                                    + " status='UNKNOWN'",
                            Integer.class));
            assertEquals(2, f.schedules.sweepExpired(256));
            assertEquals(0, f.schedules.sweepExpired(256));
            f.f.base.db.update(
                    "UPDATE agent_application_schedule_run SET code=NULL WHERE run_id=?", f.id);
            problem("SCHEDULE_LEASE_LOST", () -> f.complete(true, "OK"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void lateReceiptIsAcceptedOnceReplaysExactlyAndUsesNormalFailureDelay(String backend)
            throws Exception {
        try (var f = new Fixture(backend, "BLOCK")) {
            f.expire(false);
            assertEquals(1, f.schedules.sweepExpired(256));
            f.f.base.db.update(
                    "UPDATE agent_application_schedule SET failures=2 WHERE client_id='alpha'");
            var result = f.complete(false, "FAILED_EXTERNAL");
            assertEquals("FAILED", result.get("status"));
            assertEquals(true, result.get("late"));
            assertEquals(result, f.complete(false, "FAILED_EXTERNAL"));
            problem("SCHEDULE_RECEIPT_CONFLICT", () -> f.complete(true, "FAILED_EXTERNAL"));
            problem("SCHEDULE_RECEIPT_CONFLICT", () -> f.complete(false, "OTHER"));
            assertEquals(1, f.audit("schedule_completed_late"));
            assertTrue(((Number) f.row().get("completed_late_at")).longValue() > 0);
            var schedule = f.schedules.view("alpha", "job");
            assertNull(schedule.get("active_run"));
            assertEquals(3, ((Number) schedule.get("failures")).intValue());
            assertEquals(
                    ((Number) f.row().get("finished_at")).longValue() + 120000,
                    result.get("next_run_at"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void receiptCanArriveAfterDeadlineBeforeSweepAndWrongTokenCannotResolveIt(String backend)
            throws Exception {
        try (var f = new Fixture(backend, "BLOCK")) {
            f.expire(false);
            problem(
                    "SCHEDULE_LEASE_LOST",
                    () -> f.schedules.updateRun(f.caller, f.id, "wrong", false, true, "OK"));
            var result = f.complete(true, "OK");
            assertEquals(true, result.get("late"));
            assertEquals(result, f.complete(true, "OK"));
            assertNull(f.schedules.view("alpha", "job").get("active_run"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void advanceLeavesUnknownForAuditAndLateReceiptCannotTouchNewRunOrDueMarker(String backend)
            throws Exception {
        try (var f = new Fixture(backend, "ADVANCE")) {
            f.expire(true);
            assertEquals(1, f.schedules.sweepExpired(256));
            assertEquals("UNKNOWN", f.row().get("status"));
            var schedule = f.schedules.view("alpha", "job");
            assertNull(schedule.get("active_run"));
            long next = ((Number) schedule.get("next_run_at")).longValue();
            assertTrue(next > DatabaseClock.now(f.f.base.db) + 28000);
            assertEquals(true, f.schedules.claim(f.caller, List.of("process")).get("empty"));
            f.f.base.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=1 WHERE client_id='alpha'");
            var newer = f.schedules.claim(f.caller, List.of("process"));
            f.f.base.db.update(
                    "INSERT INTO agent_application_schedule_due VALUES('alpha','job',1,1,1)");
            var before =
                    f.f.base.db.queryForMap(
                            "SELECT * FROM agent_application_schedule WHERE client_id='alpha'");
            var result = f.complete(true, "OK");
            assertEquals(Map.of("status", "COMPLETED", "late", true), result);
            assertEquals(result, f.complete(true, "OK"));
            assertEquals(
                    before,
                    f.f.base.db.queryForMap(
                            "SELECT * FROM agent_application_schedule WHERE client_id='alpha'"));
            assertEquals(
                    1,
                    f.f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_schedule_due", Integer.class));
            assertEquals(newer.get("run_id"), f.schedules.view("alpha", "job").get("active_run"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void operatorDecisionWinsForBlockAndDetachedAdvanceAndRejectedReceiptIsAudited(String backend)
            throws Exception {
        for (String policy : List.of("BLOCK", "ADVANCE")) {
            try (var f = new Fixture(backend, policy)) {
                f.expire(false);
                f.schedules.sweepExpired(256);
                Map<String, Object> advancing = null;
                if ("ADVANCE".equals(policy)) {
                    f.f.base.db.update(
                            "UPDATE agent_application_schedule SET next_run_at=1 WHERE"
                                    + " client_id='alpha'");
                    assertNotNull(f.schedules.claim(f.caller, List.of("process")).get("run_id"));
                    advancing =
                            f.f.base.db.queryForMap(
                                    "SELECT * FROM agent_application_schedule WHERE"
                                            + " client_id='alpha'");
                }
                f.schedules.reconcile("alpha", "job", f.id, "Checked external effects", "admin");
                if (advancing != null)
                    assertEquals(
                            advancing,
                            f.f.base.db.queryForMap(
                                    "SELECT * FROM agent_application_schedule WHERE"
                                            + " client_id='alpha'"));
                var before = f.schedules.view("alpha", "job");
                problem("SCHEDULE_RUN_RECONCILED", () -> f.complete(true, "OK"));
                problem(
                        "SCHEDULE_LEASE_LOST",
                        () -> f.schedules.updateRun(f.caller, f.id, f.token, true, null, null));
                assertEquals("RECONCILED", f.row().get("status"));
                assertEquals(before, f.schedules.view("alpha", "job"));
                assertEquals(1, f.audit("schedule_receipt_rejected"));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void successfulControlPlaneAuthenticationIsThrottledAndFailuresDoNotRefreshLiveness(
            String backend) throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(backend);
                var http = new ApplicationSchedulesTest.Http(f)) {
            var run = http.claim();
            String path = "runs/" + run.path("run_id").asText();
            var body = http.receipt(run.path("lease_token").asText());
            long seen =
                    f.base.db.queryForObject(
                            "SELECT last_seen_at FROM agent_application_schedule_executor WHERE"
                                    + " client_id='alpha'",
                            Long.class);
            http.post(path + "/heartbeat", body).expectStatus().isOk();
            assertEquals(
                    seen,
                    f.base.db.queryForObject(
                            "SELECT last_seen_at FROM agent_application_schedule_executor WHERE"
                                    + " client_id='alpha'",
                            Long.class));
            f.base.db.update(
                    "UPDATE agent_application_schedule_executor SET last_seen_at=1 WHERE"
                            + " client_id='alpha'");
            http.post(path + "/heartbeat", "bad-key", "family:A", "alice", body)
                    .expectStatus()
                    .isUnauthorized();
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT last_seen_at FROM agent_application_schedule_executor WHERE"
                                    + " client_id='alpha'",
                            Long.class));
            // Authentication succeeds even when the run token is rejected.
            http.post(path + "/heartbeat", http.receipt("wrong")).expectStatus().isEqualTo(409);
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT last_seen_at FROM agent_application_schedule_executor"
                                            + " WHERE client_id='alpha'",
                                    Long.class)
                            > seen - 1000);
            f.base.db.update(
                    "UPDATE agent_application_schedule_executor SET last_seen_at=1 WHERE"
                            + " client_id='alpha'");
            http.post(path + "/complete", body).expectStatus().isOk();
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT last_seen_at FROM agent_application_schedule_executor"
                                            + " WHERE client_id='alpha'",
                                    Long.class)
                            > seen - 1000);
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void adminHttpValidatesPolicyDefaultsAndRevision(String backend) throws Exception {
        var database = new DatabaseTasks();
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var s = ApplicationSchedulesTest.service(f);
            var security = org.mockito.Mockito.mock(AdminSecurity.class);
            org.mockito.Mockito.when(
                            security.authenticate(
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.anyBoolean()))
                    .thenReturn(new AdminSecurity.Session("admin", "csrf", Long.MAX_VALUE));
            var http =
                    WebTestClient.bindToController(
                                    new ApplicationSchedulesAdminController(
                                            s, security, new ApiTransport(false), database))
                            .controllerAdvice(new ApiProblems())
                            .configureClient()
                            .baseUrl("https://example.test")
                            .build();
            String path = "/api/admin/console/integrations/clients/alpha/schedules/job";
            var body =
                    new HashMap<String, Object>(
                            Map.of(
                                    "revision",
                                    0,
                                    "jobKey",
                                    "process",
                                    "businessTenant",
                                    "",
                                    "businessSubject",
                                    "",
                                    "enabled",
                                    true,
                                    "intervalSeconds",
                                    30,
                                    "nextRunAt",
                                    0));
            http.put()
                    .uri(path)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.on_unknown")
                    .isEqualTo("BLOCK");
            body.put("revision", 1);
            body.put("onUnknown", "IGNORE");
            http.put().uri(path).bodyValue(body).exchange().expectStatus().isBadRequest();
            body.put("onUnknown", "ADVANCE");
            http.put()
                    .uri(path)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.revision")
                    .isEqualTo(2)
                    .jsonPath("$.on_unknown")
                    .isEqualTo("ADVANCE");
            http.put()
                    .uri(path)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("REVISION_CONFLICT");
            http.get()
                    .uri(path)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.on_unknown")
                    .isEqualTo("ADVANCE");
            http.get()
                    .uri(path.substring(0, path.lastIndexOf('/')))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items[0].on_unknown")
                    .isEqualTo("ADVANCE");
        } finally {
            database.close();
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void migrationPreservesExistingSchedulesRunningUnknownAndCompletedRows(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("98")
                            .load();
            old.clean();
            old.migrate();
            f.db.update(
                    "INSERT INTO"
                        + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at,active_run,failures)"
                        + " VALUES('legacy','job',7,'process','','',TRUE,30,1234,'running',2)");
            for (String state : List.of("RUNNING", "UNKNOWN", "COMPLETED")) {
                f.db.update(
                        "INSERT INTO"
                            + " agent_application_schedule_run(run_id,client_id,schedule_id,business_tenant,business_subject,job_key,lease_hash,lease_until,status,created_at,finished_at)"
                            + " VALUES(?,'legacy','job','','','process','hash',999999,?,123,456)",
                        state.toLowerCase(Locale.ROOT),
                        state);
            }
            f.db.update(
                    "INSERT INTO agent_application_schedule_due"
                            + " VALUES('legacy','job',7,1234,1234)");
            var before =
                    f.db.queryForList(
                            "SELECT run_id,status,created_at,finished_at,lease_hash FROM"
                                    + " agent_application_schedule_run ORDER BY run_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("99").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var schedule = f.db.queryForMap("SELECT * FROM agent_application_schedule");
            assertEquals("BLOCK", schedule.get("on_unknown"));
            assertEquals("running", schedule.get("active_run"));
            assertEquals(7, ((Number) schedule.get("revision")).intValue());
            assertEquals(1234, ((Number) schedule.get("next_run_at")).intValue());
            assertEquals(2, ((Number) schedule.get("failures")).intValue());
            assertEquals(
                    before,
                    f.db.queryForList(
                            "SELECT run_id,status,created_at,finished_at,lease_hash FROM"
                                    + " agent_application_schedule_run ORDER BY run_id"));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT SUM(completed_late_at) FROM agent_application_schedule_run",
                            Long.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_schedule_due", Integer.class));
        }
    }
}
