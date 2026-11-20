package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

class ApplicationSchedulesTest {
    static final class Http implements AutoCloseable {
        final ApplicationTenantsTest.Fixture fixture;
        final ApplicationSchedules schedules;
        final DatabaseTasks database = new DatabaseTasks();
        final WebTestClient client;

        Http(ApplicationTenantsTest.Fixture f) {
            fixture = f;
            schedules = service(f);
            f.enable();
            f.base.db.update(
                    "UPDATE agent_api_client SET requests_per_minute=120 WHERE client_id='alpha'");
            schedules.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            0, "process", "family:A", "alice", true, 30, 0),
                    "admin");
            client =
                    WebTestClient.bindToController(
                                    new ApplicationSchedulesController(
                                            schedules, f.access, new ApiTransport(false), database))
                            .controllerAdvice(new ApiProblems())
                            .configureClient()
                            .baseUrl("https://example.test")
                            .responseTimeout(Duration.ofSeconds(5))
                            .build();
        }

        WebTestClient.ResponseSpec post(
                String path, String key, String tenant, String subject, Map<String, Object> body) {
            return client.post()
                    .uri("/api/v1/schedules/" + path)
                    .header("X-API-Key", key)
                    .headers(
                            headers -> {
                                if (!tenant.isEmpty() || !subject.isEmpty()) {
                                    headers.add("X-Agent-Tenant", tenant);
                                    headers.add("X-Agent-Subject", subject);
                                }
                            })
                    .bodyValue(body)
                    .exchange();
        }

        WebTestClient.ResponseSpec post(String path, Map<String, Object> body) {
            return post(path, fixture.credential.apiKey(), "family:A", "alice", body);
        }

        com.fasterxml.jackson.databind.JsonNode claim() throws Exception {
            var response =
                    post(
                                    "claim",
                                    Map.of(
                                            "jobs", List.of("process"),
                                            "claim_token", UUID.randomUUID().toString()))
                            .expectStatus()
                            .isOk()
                            .expectBody()
                            .returnResult();
            var run = ApiPlatformTest.JSON.readTree(response.getResponseBody());
            assertFalse(run.path("run_id").asText().isEmpty());
            return run;
        }

        Map<String, Object> receipt(String lease) {
            return Map.of("lease_token", lease, "success", true, "code", "OK");
        }

        void finish(com.fasterxml.jackson.databind.JsonNode run) {
            String path = "runs/" + run.path("run_id").asText();
            var body = receipt(run.path("lease_token").asText());
            post(path + "/heartbeat", body)
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("RUNNING")
                    .jsonPath("$.lease_remaining_ms")
                    .isEqualTo(90000);
            post(path + "/complete", body)
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("COMPLETED");
        }

        void denied(
                com.fasterxml.jackson.databind.JsonNode run,
                String key,
                String tenant,
                String subject,
                String lease,
                int status,
                String code) {
            for (String operation : List.of("heartbeat", "complete"))
                post(
                                "runs/" + run.path("run_id").asText() + "/" + operation,
                                key,
                                tenant,
                                subject,
                                receipt(lease))
                        .expectStatus()
                        .isEqualTo(status)
                        .expectBody()
                        .jsonPath("$.code")
                        .isEqualTo(code);
        }

        public void close() {
            database.close();
        }
    }

    static List<Map<String, Object>> rates(ApiPlatformTest.Fixture f) {
        return Stream.of(
                        "agent_api_client",
                        "agent_api_business_tenant",
                        "agent_api_business_subject")
                .flatMap(
                        table ->
                                f
                                        .base
                                        .db
                                        .queryForList(
                                                "SELECT rate_window,rate_count FROM "
                                                        + table
                                                        + " WHERE client_id='alpha'")
                                        .stream())
                .toList();
    }

    static Stream<Arguments> budgets() {
        return ApiPlatformTest.databases()
                .flatMap(
                        backend ->
                                Stream.of("application", "tenant", "subject")
                                        .map(budget -> Arguments.of(backend, budget)));
    }

    @ParameterizedTest
    @MethodSource("budgets")
    void leaseMaintenanceDoesNotConsumeExhaustedRequestBudgets(String backend, String budget)
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(backend);
                var http = new Http(f)) {
            var run = http.claim();
            assertEquals(3, rates(f).size());
            assertTrue(
                    rates(f).stream()
                            .allMatch(row -> ((Number) row.get("rate_count")).intValue() == 1));
            long window = DatabaseClock.now(f.base.db) / 60000;
            String code;
            switch (budget) {
                case "application" -> {
                    f.base.db.update(
                            "UPDATE agent_api_client SET"
                                    + " rate_window=?,rate_count=requests_per_minute WHERE"
                                    + " client_id='alpha'",
                            window);
                    code = "RATE_LIMITED";
                }
                case "tenant" -> {
                    f.base.db.update(
                            "UPDATE agent_api_business_tenant SET rate_window=?,rate_count=?"
                                    + " WHERE client_id='alpha'",
                            window,
                            f.tenants.get("alpha").tenant().requestsPerMinute());
                    code = "BUSINESS_TENANT_RATE_LIMITED";
                }
                case "subject" -> {
                    f.base.db.update(
                            "UPDATE agent_api_business_subject SET rate_window=?,rate_count=?"
                                    + " WHERE client_id='alpha'",
                            window,
                            f.tenants.get("alpha").subject().requestsPerMinute());
                    code = "BUSINESS_SUBJECT_RATE_LIMITED";
                }
                default -> throw new AssertionError(budget);
            }
            var before = rates(f);
            http.post(
                            "claim",
                            Map.of(
                                    "jobs", List.of("process"),
                                    "claim_token", UUID.randomUUID().toString()))
                    .expectStatus()
                    .isEqualTo(429)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo(code);
            assertEquals(before, rates(f));
            http.finish(run);
            assertEquals(before, rates(f));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void leaseMaintenanceDoesNotWaitForTheBusinessRateRow(String backend) throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(backend);
                var http = new Http(f)) {
            var run = http.claim();
            var before = rates(f);
            try (var connection = f.base.db.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                try {
                    try (var statement = connection.createStatement();
                            var rows =
                                    statement.executeQuery(
                                            "SELECT client_id FROM agent_api_client WHERE"
                                                    + " client_id='alpha' FOR UPDATE")) {
                        assertTrue(rows.next());
                    }
                    http.finish(run);
                } finally {
                    connection.rollback();
                }
            }
            assertEquals(before, rates(f));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void leaseMaintenanceRetainsCredentialScopeAndOwnershipChecks(String backend) throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(backend);
                var http = new Http(f)) {
            var run = http.claim();
            String key = f.credential.apiKey(), lease = run.path("lease_token").asText();
            http.denied(run, key, "family:A", "alice", "wrong", 409, "SCHEDULE_LEASE_LOST");
            f.caller("family:B", "alice");
            f.caller("family:A", "bob");
            http.denied(run, key, "family:B", "alice", lease, 404, "SCHEDULE_RUN_NOT_FOUND");
            http.denied(run, key, "family:A", "bob", lease, 404, "SCHEDULE_RUN_NOT_FOUND");
            http.denied(
                    run, key, "unregistered", "alice", lease, 403, "BUSINESS_SCOPE_NOT_REGISTERED");
            f.client("beta");
            http.denied(run, f.key("beta").apiKey(), "", "", lease, 404, "SCHEDULE_RUN_NOT_FOUND");
            var narrow =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), System.currentTimeMillis() + 3600000),
                            "admin");
            http.denied(run, narrow.apiKey(), "family:A", "alice", lease, 403, "SCOPE_DENIED");
            var revoked = f.key("alpha");
            f.access.revoke("alpha", revoked.credential().id(), "admin");
            http.denied(run, revoked.apiKey(), "family:A", "alice", lease, 401, "INVALID_API_KEY");
            f.base.db.update(
                    "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?",
                    f.credential.credential().id());
            http.denied(run, key, "family:A", "alice", lease, 401, "INVALID_API_KEY");
            f.base.db.update(
                    "UPDATE agent_api_key SET expires_at=? WHERE key_id=?",
                    System.currentTimeMillis() + 3600000,
                    f.credential.credential().id());
            f.base.db.update("UPDATE agent_api_client SET enabled=FALSE WHERE client_id='alpha'");
            http.denied(run, key, "family:A", "alice", lease, 401, "CLIENT_DISABLED");
            f.base.db.update(
                    "UPDATE agent_api_client SET enabled=TRUE,scopes_json=? WHERE"
                            + " client_id='alpha'",
                    "[\"tasks:create\"]");
            http.denied(run, key, "family:A", "alice", lease, 403, "SCOPE_DENIED");
            f.base.db.update(
                    "UPDATE agent_api_client SET scopes_json=? WHERE client_id='alpha'",
                    ApiPlatformTest.JSON.writeValueAsString(ApiAccess.SCOPES));
            f.policy(
                    false,
                    false,
                    f.tenants.get("alpha").tenant(),
                    f.tenants.get("alpha").subject(),
                    1024,
                    1024);
            http.finish(run);
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void leaseMaintenanceRetainsTransportChecks(String backend) throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(backend);
                var http = new Http(f)) {
            var run = http.claim();
            String path = "/api/v1/schedules/runs/" + run.path("run_id").asText();
            var body = http.receipt(run.path("lease_token").asText());
            for (String operation : List.of("heartbeat", "complete")) {
                http.client
                        .post()
                        .uri(path + "/" + operation)
                        .bodyValue(body)
                        .exchange()
                        .expectStatus()
                        .isUnauthorized();
                http.client
                        .post()
                        .uri(path + "/" + operation)
                        .header("X-API-Key", f.credential.apiKey(), f.credential.apiKey())
                        .bodyValue(body)
                        .exchange()
                        .expectStatus()
                        .isUnauthorized();
                http.client
                        .post()
                        .uri(path + "/" + operation)
                        .header("X-API-Key", f.credential.apiKey())
                        .header("Authorization", "Bearer ignored")
                        .bodyValue(body)
                        .exchange()
                        .expectStatus()
                        .isUnauthorized();
                http.client
                        .post()
                        .uri(path + "/" + operation)
                        .header("X-API-Key", f.credential.apiKey())
                        .header("X-Agent-Tenant", "family:A")
                        .bodyValue(body)
                        .exchange()
                        .expectStatus()
                        .isBadRequest();
                http.client
                        .post()
                        .uri("http://example.test" + path + "/" + operation)
                        .header("X-API-Key", f.credential.apiKey())
                        .bodyValue(body)
                        .exchange()
                        .expectStatus()
                        .isForbidden();
            }
            http.finish(run);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
    void claimCannotExpireAConcurrentRenewalFromAnOlderSnapshot() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var http = new Http(f)) {
            var run = http.claim();
            String id = run.path("run_id").asText();
            var caller = f.caller("family:A", "alice");
            long oldLease = DatabaseClock.now(f.base.db) + 2000;
            f.base.db.update(
                    "UPDATE agent_application_schedule_run SET lease_until=? WHERE run_id=?",
                    oldLease,
                    id);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            tx.executeWithoutResult(
                    status -> {
                        assertEquals(
                                oldLease,
                                f.base.db.queryForObject(
                                        "SELECT lease_until FROM agent_application_schedule_run"
                                                + " WHERE run_id=?",
                                        Long.class,
                                        id));
                        http.post(
                                        "runs/" + id + "/heartbeat",
                                        http.receipt(run.path("lease_token").asText()))
                                .expectStatus()
                                .isOk();
                        // The claim snapshot predates renewal; its old lease now appears expired.
                        long wait = oldLease - System.currentTimeMillis() + 50;
                        if (wait > 0) {
                            try {
                                TimeUnit.MILLISECONDS.sleep(wait);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                        }
                        assertEquals(
                                true,
                                http.schedules.claim(caller, List.of("process")).get("empty"));
                        var current =
                                f.base.db.queryForMap(
                                        "SELECT status,lease_until FROM"
                                            + " agent_application_schedule_run WHERE run_id=? FOR"
                                            + " UPDATE",
                                        id);
                        assertEquals("RUNNING", current.get("status"));
                        assertTrue(((Number) current.get("lease_until")).longValue() > oldLease);
                    });
            http.finish(run);
        }
    }

    static ApplicationSchedules service(ApiPlatformTest.Fixture f) {
        var service =
                new ApplicationSchedules(
                        f.base.db,
                        new TransactionTemplate(
                                new DataSourceTransactionManager(f.base.db.getDataSource())),
                        f.access,
                        new AdminAudit(f.base.db, ApiPlatformTest.JSON));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "wheelEnabled", false);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        var jobs =
                new ApplicationScheduleJobs(
                        List.of(
                                new org.streamagent.domain.review.ReviewScheduleJobs(
                                        f.base.db,
                                        f.access,
                                        ApiPlatformTest.JSON,
                                        beans.getBeanProvider(
                                                org.streamagent.domain.review.ReviewNativeExecution
                                                        .class))));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "jobs", jobs);
        return service;
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void centralClockPreventsOverlapAndPersistsIdempotentReceipt(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "daily",
                    new ApplicationSchedules.Configuration(
                            0, "merge:apache/shenyu", "", "", true, 86400, 0),
                    "admin");
            String token = UUID.randomUUID().toString();
            var run = s.claim(caller, List.of("merge:apache/shenyu"), token);
            assertEquals(
                    run.get("run_id"),
                    s.claim(caller, List.of("merge:apache/shenyu"), token).get("run_id"));
            assertNotNull(run.get("run_id"));
            assertEquals(true, s.claim(caller, List.of("merge:apache/shenyu")).get("empty"));
            s.updateRun(
                    caller,
                    (String) run.get("run_id"),
                    (String) run.get("lease_token"),
                    true,
                    null,
                    null);
            var result =
                    s.updateRun(
                            caller,
                            (String) run.get("run_id"),
                            (String) run.get("lease_token"),
                            false,
                            true,
                            "OK");
            s.updateRun(
                    caller,
                    (String) run.get("run_id"),
                    (String) run.get("lease_token"),
                    false,
                    true,
                    "OK");
            assertEquals("COMPLETED", result.get("status"));
            assertTrue(
                    ((Number) result.get("next_run_at")).longValue()
                            > System.currentTimeMillis() + 86300000);
            assertEquals(true, s.claim(caller, List.of("merge:apache/shenyu")).get("empty"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void expiredLeaseNeverReexecutesAndOperatorMustReconcile(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                    "admin");
            var run = s.claim(caller, List.of("process"));
            String id = (String) run.get("run_id");
            assertThrows(
                    ApiProblem.class, () -> s.reconcile("alpha", "job", id, "checked", "admin"));
            f.base.db.update(
                    "UPDATE agent_application_schedule_run SET lease_until=1 WHERE run_id=?", id);
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            assertEquals(
                    "UNKNOWN",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_application_schedule_run WHERE run_id=?",
                            String.class,
                            id));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    caller, id, (String) run.get("lease_token"), true, null, null));
            assertThrows(ApiProblem.class, () -> s.reconcile("alpha", "job", id, "", "admin"));
            s.reconcile(
                    "alpha", "job", id, "Verified external receipt and executor stopped", "admin");
            assertNull(s.view("alpha", "job").get("active_run"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void scopePauseAndRevisionAreEnforced(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            0, "process", "tenant", "other", true, 30, 0),
                    "admin");
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            s.save(
                    "alpha",
                    "mine",
                    new ApplicationSchedules.Configuration(0, "process", "", "", false, 30, 0),
                    "admin");
            assertEquals(true, s.claim(caller, List.of("process")).get("empty"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.save(
                                    "alpha",
                                    "mine",
                                    new ApplicationSchedules.Configuration(
                                            0, "process", "", "", true, 30, 0),
                                    "admin"));
            s.save(
                    "alpha",
                    "mine",
                    new ApplicationSchedules.Configuration(1, "process", "", "", true, 30, 0),
                    "admin");
            var run = s.claim(caller, List.of("process"));
            assertNotNull(run.get("run_id"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    caller,
                                    (String) run.get("run_id"),
                                    "wrong",
                                    false,
                                    true,
                                    "OK"));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void taskKeyCannotClaimAndDifferentUserCannotComplete(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var narrow =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), System.currentTimeMillis() + 3600000),
                            "admin");
            var caller = f.access.authenticate(narrow.apiKey(), "tasks:create");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                    "admin");
            assertThrows(ApiProblem.class, () -> s.claim(caller, List.of("process")));
            var full = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var run = s.claim(full, List.of("process"));
            var wrong =
                    new ApiAccess.Principal(
                            full.clientId(),
                            full.keyId(),
                            full.scopes(),
                            "other-tenant",
                            "someone-else");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.updateRun(
                                    wrong,
                                    (String) run.get("run_id"),
                                    (String) run.get("lease_token"),
                                    false,
                                    true,
                                    "OK"));
        }
    }
}
