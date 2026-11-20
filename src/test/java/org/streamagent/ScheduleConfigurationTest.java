package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

class ScheduleConfigurationTest {
    static ScheduleTiming.Specification cron(String expression, String zone) {
        return new ScheduleTiming.Specification("CRON", 30, expression, zone);
    }

    static ApplicationSchedules.Editable config(
            long revision, boolean enabled, String type, String expression) {
        return new ApplicationSchedules.Editable(
                revision,
                "reviews:apache/shenyu",
                "",
                "",
                enabled,
                type,
                30,
                expression,
                "America/New_York");
    }

    @Test
    void migrationPreservesExistingRows() {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource();
        source.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        source.setUsername("sa");
        org.flywaydb.core.Flyway.configure().dataSource(source).target("118").load().migrate();
        var db = new org.springframework.jdbc.core.JdbcTemplate(source);
        db.update(
                "INSERT INTO"
                    + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at,on_unknown,active_run)"
                    + " VALUES('client','enabled',8,'reviews:apache/shenyu','','',TRUE,3600,123456789,'BLOCK',NULL)");
        db.update(
                "INSERT INTO"
                    + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at,on_unknown,active_run)"
                    + " VALUES('client','disabled',3,'reviews:aias00/stream-agent','','',FALSE,3600,987654321,'BLOCK','held')");
        var before =
                db.queryForList(
                        "SELECT"
                            + " client_id,schedule_id,revision,job_key,enabled,interval_seconds,next_run_at,on_unknown,active_run"
                            + " FROM agent_application_schedule ORDER BY schedule_id");
        org.flywaydb.core.Flyway.configure().dataSource(source).load().migrate();
        assertEquals(
                before,
                db.queryForList(
                        "SELECT"
                            + " client_id,schedule_id,revision,job_key,enabled,interval_seconds,next_run_at,on_unknown,active_run"
                            + " FROM agent_application_schedule ORDER BY schedule_id"));
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_application_schedule WHERE"
                                + " schedule_type='FIXED_INTERVAL' AND timezone='UTC' AND"
                                + " cron_expression IS NULL",
                        Integer.class));
    }

    @Test
    void validationAndDst() {
        assertThrows(ApiProblem.class, () -> cron("* * * * * *", "UTC"));
        assertThrows(ApiProblem.class, () -> cron("0 0 0 * * *", "PST"));
        assertThrows(ApiProblem.class, () -> cron("0 nonsense * * * *", "UTC"));
        assertThrows(
                ApiProblem.class,
                () -> new ScheduleTiming.Specification("FIXED_INTERVAL", 29, null, "UTC"));
        var spring =
                ScheduleTiming.next(
                        cron("0 30 2 * * *", "America/New_York"),
                        Instant.parse("2026-03-07T08:00:00Z").toEpochMilli(),
                        2);
        assertEquals(
                Instant.parse("2026-03-09T06:30:00Z"), Instant.ofEpochMilli(spring.getFirst()));
        var autumn =
                ScheduleTiming.next(
                        cron("0 30 1 * * *", "America/New_York"),
                        Instant.parse("2026-11-01T04:00:00Z").toEpochMilli(),
                        3);
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), Instant.ofEpochMilli(autumn.get(0)));
        assertEquals(Instant.parse("2026-11-01T06:30:00Z"), Instant.ofEpochMilli(autumn.get(1)));
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), Instant.ofEpochMilli(autumn.get(2)));
    }

    @Test
    void adminHttpRequiresSessionAndCsrf() throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var s = ApplicationSchedulesTest.service(f);
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    f.base.db.getDataSource()));
            String origin = "https://console.example",
                    key = "admin-key-0123456789-0123456789-0123456789";
            var security =
                    new org.streamagent.domain.admin.AdminSecurity(
                            f.base.db,
                            tx,
                            new org.streamagent.domain.admin.AdminAudit(
                                    f.base.db, ApiPlatformTest.JSON),
                            true,
                            key,
                            true,
                            origin);
            var logins = org.mockito.Mockito.mock(org.streamagent.domain.security.UserLogins.class);
            org.mockito.Mockito.when(logins.enabled()).thenReturn(true);
            org.mockito.Mockito.when(logins.settings())
                    .thenReturn(
                            new org.streamagent.domain.security.UserLoginSettings(
                                    true, true, origin, 30000, 60000, 4, 12, 120));
            org.mockito.Mockito.when(logins.cookie(org.mockito.ArgumentMatchers.isNull()))
                    .thenThrow(
                            new org.streamagent.domain.security.UserLogins.Rejected(
                                    401, "login_session_required"));
            var account =
                    new org.streamagent.domain.security.UserLogins.LoginSession(
                            "fixture-session",
                            "fixture-csrf",
                            "personal",
                            "admin",
                            Long.MAX_VALUE,
                            false,
                            "Admin",
                            true);
            org.mockito.Mockito.when(logins.cookie("fixture-cookie")).thenReturn(account);
            var authority =
                    org.mockito.Mockito.mock(
                            org.streamagent.domain.security.PlatformAuthorities.class);
            org.mockito.Mockito.when(authority.administrator("personal", "admin")).thenReturn(true);
            var unified =
                    new org.streamagent.domain.security.UnifiedBrowserSecurity(
                            logins,
                            authority,
                            new org.streamagent.gateway.security.LocalLoginOrigins(""),
                            true);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    security, "unified", unified);
            var http =
                    org.springframework.test.web.reactive.server.WebTestClient.bindToController(
                                    new org.streamagent.gateway.api
                                            .ApplicationSchedulesAdminController(
                                            s,
                                            security,
                                            new org.streamagent.gateway.api.ApiTransport(false),
                                            database))
                            .controllerAdvice(new org.streamagent.gateway.api.ApiProblems())
                            .configureClient()
                            .baseUrl(origin)
                            .build();
            String path = "/api/admin/console/integrations/clients/alpha/schedules";
            http.get().uri(path).exchange().expectStatus().isUnauthorized();
            var body =
                    Map.of(
                            "revision",
                            0,
                            "jobKey",
                            "reviews:apache/shenyu",
                            "businessTenant",
                            "",
                            "businessSubject",
                            "",
                            "enabled",
                            false,
                            "scheduleType",
                            "FIXED_INTERVAL",
                            "intervalSeconds",
                            30,
                            "timezone",
                            "UTC");
            http.put()
                    .uri(path + "/job")
                    .cookie("stream_user_login", "fixture-cookie")
                    .header("Origin", origin)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            org.mockito.Mockito.when(authority.administrator("personal", "admin"))
                    .thenReturn(false);
            http.get()
                    .uri(path)
                    .cookie("stream_user_login", "fixture-cookie")
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            org.mockito.Mockito.when(authority.administrator("personal", "admin")).thenReturn(true);
            http.post()
                    .uri(path + "/preview")
                    .cookie("stream_user_login", "fixture-cookie")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.next_runs.length()")
                    .isEqualTo(5);
            http.put()
                    .uri(path + "/job")
                    .cookie("stream_user_login", "fixture-cookie")
                    .header("Origin", origin)
                    .header(org.streamagent.domain.admin.AdminSecurity.CSRF_HEADER, account.csrf())
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
        } finally {
            database.close();
        }
    }

    @Test
    void persistencePermissionClaimAndRestart() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var s = ApplicationSchedulesTest.service(f);
            var db = f.base.db;
            db.update(
                    "INSERT INTO"
                        + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source)"
                        + " VALUES('scope','apache/shenyu','alpha','','','generate.text','1','hash','DISABLED',TRUE,'test')");
            db.update(
                    "INSERT INTO agent_review_consumer"
                            + " VALUES('apache/shenyu','JAVA','scope',1,'test',0)");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "job",
                                    config(0, true, "CRON", "0 * * * * *"),
                                    "admin"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "wrong",
                                    new ApplicationSchedules.Editable(
                                            0,
                                            "reviews:apache/shenyu",
                                            "foreign",
                                            "alice",
                                            false,
                                            "CRON",
                                            30,
                                            "0 * * * * *",
                                            "UTC"),
                                    "admin"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "wrong",
                                    new ApplicationSchedules.Editable(
                                            0,
                                            "shell:command",
                                            "",
                                            "",
                                            false,
                                            "CRON",
                                            30,
                                            "0 * * * * *",
                                            "UTC"),
                                    "admin"));
            assertEquals(
                    false,
                    s.configure("alpha", "job", config(0, false, "CRON", "0 * * * * *"), "admin")
                            .get("enabled"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "duplicate",
                                    config(0, false, "CRON", "0 * * * * *"),
                                    "admin"));
            assertEquals(
                    5,
                    ((List<?>) s.preview(config(1, false, "CRON", "0 * * * * *")).get("next_runs"))
                            .size());
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "job",
                                    config(0, false, "CRON", "0 * * * * *"),
                                    "admin"));
            db.update("UPDATE agent_review_consumer SET owner='PYTHON'");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.configure(
                                    "alpha",
                                    "job",
                                    config(1, true, "CRON", "0 * * * * *"),
                                    "admin"));
            db.update("UPDATE agent_review_consumer SET owner='JAVA'");
            s.configure("alpha", "job", config(1, true, "CRON", "0 * * * * *"), "admin");
            db.update(
                    "UPDATE agent_application_schedule SET next_run_at=1 WHERE schedule_id='job'");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var executor = Executors.newFixedThreadPool(2);
            try {
                var a = executor.submit(() -> s.claim(caller, List.of("reviews:apache/shenyu")));
                var b = executor.submit(() -> s.claim(caller, List.of("reviews:apache/shenyu")));
                var x = a.get();
                var y = b.get();
                assertNotEquals(x.containsKey("run_id"), y.containsKey("run_id"));
                var run = x.containsKey("run_id") ? x : y;
                assertThrows(
                        ApiProblem.class,
                        () ->
                                s.configure(
                                        "alpha",
                                        "job",
                                        config(2, true, "FIXED_INTERVAL", null),
                                        "admin"));
                s.updateRun(
                        caller,
                        (String) run.get("run_id"),
                        (String) run.get("lease_token"),
                        false,
                        true,
                        "OK");
                long next = ((Number) s.view("alpha", "job").get("next_run_at")).longValue();
                assertTrue(next > System.currentTimeMillis());
                var restarted = ApplicationSchedulesTest.service(f);
                assertEquals(
                        next,
                        ((Number) restarted.view("alpha", "job").get("next_run_at")).longValue());
                assertEquals(
                        true,
                        restarted.claim(caller, List.of("reviews:apache/shenyu")).get("empty"));
                db.update(
                        "UPDATE agent_application_schedule SET next_run_at=1 WHERE"
                                + " schedule_id='job'");
                var lost = restarted.claim(caller, List.of("reviews:apache/shenyu"));
                db.update(
                        "UPDATE agent_application_schedule_run SET lease_until=1 WHERE run_id=?",
                        lost.get("run_id"));
                assertEquals(
                        true,
                        restarted.claim(caller, List.of("reviews:apache/shenyu")).get("empty"));
                assertEquals(
                        "UNKNOWN",
                        db.queryForObject(
                                "SELECT status FROM agent_application_schedule_run WHERE run_id=?",
                                String.class,
                                lost.get("run_id")));
                assertEquals(lost.get("run_id"), restarted.view("alpha", "job").get("active_run"));
                restarted.reconcile(
                        "alpha",
                        "job",
                        (String) lost.get("run_id"),
                        "verified no execution",
                        "admin");
                assertTrue(
                        ((Number) restarted.view("alpha", "job").get("next_run_at")).longValue()
                                > System.currentTimeMillis());
                assertEquals(
                        true,
                        restarted.claim(caller, List.of("reviews:apache/shenyu")).get("empty"));
            } finally {
                executor.shutdownNow();
            }
        }
    }
}
