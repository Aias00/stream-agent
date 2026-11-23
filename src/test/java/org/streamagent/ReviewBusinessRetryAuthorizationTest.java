package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.transport.LoginOriginPolicy;

import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

/** Real H2 WorkItem/Task/recovery transactions and WebFlux routes; no external execution. */
class ReviewBusinessRetryAuthorizationTest {
    @org.springframework.boot.test.context.TestConfiguration
    @org.springframework.web.reactive.config.EnableWebFlux
    static class HttpConfiguration {}

    static class Fixture extends GenericAdmissionTest.Fixture {
        final Path key;
        final ReviewNativeExecution nativeExecution;
        final ReviewRecovery recovery;
        final DatabaseTasks database = new DatabaseTasks();
        final ReviewBusinessController machine;
        final ReviewConsoleController browserController;
        final WebTestClient http;
        final org.springframework.context.annotation.AnnotationConfigApplicationContext context =
                new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        final AdminSecurity admin = mock(AdminSecurity.class);
        final UserLogins logins = mock(UserLogins.class);
        final String event, originalTask, originalInput;
        final String scope = ReviewStore.scope(caller);

        Fixture() throws Exception {
            event = event(8545);
            originalTask = dispatchReview(event);
            originalInput =
                    (String)
                            base.db
                                    .queryForMap(
                                            "SELECT input_id FROM agent_review_event WHERE"
                                                    + " event_id=?",
                                            event)
                                    .get("input_id");
            var claimed = base.store.claim(run(originalTask), "offline-fixture", 60000);
            assertNotNull(claimed);
            base.store.fail(claimed, "EXECUTION_ENGINE_PROTOCOL", "offline fixture");
            business.advance(caller, event);
            assertEquals("RECOVERY_BLOCKED", state());
            key =
                    Files.createTempFile(
                            Path.of(System.getProperty("java.io.tmpdir")),
                            "retry-fixture-",
                            ".key");
            Files.writeString(key, credential.apiKey());
            recovery = new ReviewRecovery(reviews, work, tasks);
            nativeExecution =
                    new ReviewNativeExecution(
                            reviews, business, null, guard, key.toString(), key.toString());
            ReflectionTestUtils.setField(nativeExecution, "recovery", recovery);
            ReflectionTestUtils.setField(nativeExecution, "role", "worker");
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("native", nativeExecution);
            ReflectionTestUtils.setField(
                    reviews, "nativeExecution", beans.getBeanProvider(ReviewNativeExecution.class));
            machine =
                    new ReviewBusinessController(
                            reviews,
                            business,
                            null,
                            null,
                            access,
                            new ApiTransport(false),
                            database,
                            null,
                            null,
                            recovery,
                            null,
                            null,
                            null,
                            null);
            ReflectionTestUtils.setField(machine, "execution", nativeExecution);
            browserController = new ReviewConsoleController(admin, null, database);
            when(logins.enabled()).thenReturn(true);
            when(logins.settings())
                    .thenReturn(
                            new UserLoginSettings(
                                    true,
                                    true,
                                    "https://console.fixture",
                                    900000,
                                    28800000,
                                    4,
                                    12,
                                    120));
            when(logins.cookie("fixture-cookie"))
                    .thenReturn(
                            new UserLogins.LoginSession(
                                    "session",
                                    "csrf",
                                    "account",
                                    "user",
                                    Long.MAX_VALUE,
                                    false,
                                    "Ordinary user",
                                    true));
            when(logins.cookie(null))
                    .thenThrow(new UserLogins.Rejected(401, "login_session_required"));
            when(logins.cookie("revoked"))
                    .thenThrow(new UserLogins.Rejected(401, "login_session_required"));
            var security =
                    new UnifiedBrowserSecurity(
                            logins,
                            mock(PlatformAuthorities.class),
                            new LoginOriginPolicy(""),
                            true);
            ReflectionTestUtils.setField(browserController, "browser", security);
            ReflectionTestUtils.setField(
                    browserController, "access", new BrowserReviewAccess(base.db));
            ReflectionTestUtils.setField(browserController, "execution", nativeExecution);
            base.db.update(
                    "INSERT INTO"
                        + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                        + " VALUES(?,?,?,1)",
                    caller.clientId(),
                    ApiAccess.hash(caller.businessTenant()),
                    caller.businessTenant());
            base.db.update(
                    "INSERT INTO"
                        + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                        + " VALUES(?,?,?,?,1)",
                    caller.clientId(),
                    ApiAccess.hash(caller.businessTenant()),
                    ApiAccess.hash(caller.businessSubject()),
                    caller.businessSubject());
            base.db.update(
                    "INSERT INTO agent_browser_repository_grant VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    "account",
                    "user",
                    scope,
                    GenericAdmissionTest.REPO,
                    caller.clientId(),
                    caller.businessTenant(),
                    caller.businessSubject(),
                    true,
                    1,
                    "fixture",
                    1);
            org.springframework.boot.test.util.TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.work-items-enabled=true",
                            "agent.api.review-business-enabled=true",
                            "agent.local-execution.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(HttpConfiguration.class);
            context.registerBean(UnifiedBrowserSecurity.class, () -> security);
            context.registerBean(BrowserReviewAccess.class, () -> new BrowserReviewAccess(base.db));
            context.registerBean(ReviewRecovery.class, () -> recovery);
            context.registerBean(ReviewNativeExecution.class, () -> nativeExecution);
            context.registerBean(ReviewConsoleController.class, () -> browserController);
            context.registerBean(ReviewBusinessController.class, () -> machine);
            context.registerBean(ApiProblems.class);
            context.refresh();
            http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .responseTimeout(java.time.Duration.ofSeconds(10))
                            .build();
            var scopes = new HashSet<>(ApiAccess.SCOPES);
            scopes.removeIf(s -> s.startsWith("reviews:"));
            restrict(scopes);
        }

        void restrict(Set<String> scopes) {
            base.db.update(
                    "UPDATE agent_api_key SET scopes_json=? WHERE key_id=?",
                    access.encode(scopes),
                    caller.keyId());
            base.db.update(
                    "UPDATE agent_api_client SET scopes_json=? WHERE client_id=?",
                    access.encode(scopes),
                    caller.clientId());
        }

        ApiAccess.Principal authenticated() {
            return access.authenticate(credential.apiKey(), "work:read");
        }

        String state() {
            return base.db.queryForObject(
                    "SELECT state FROM agent_review_event WHERE event_id=?", String.class, event);
        }

        Map<String, Object> retry() {
            return nativeExecution.retry(
                    authenticated(), event, "single-retry", "User authorized technical retry");
        }

        WebTestClient.ResponseSpec post(String path, String raw, String idem) {
            var request =
                    http.post()
                            .uri("https://console.fixture" + path)
                            .header("Idempotency-Key", idem);
            if (raw != null) request.header("X-API-Key", raw);
            return request.bodyValue(Map.of("reason", "User authorized technical retry"))
                    .exchange();
        }

        String machinePath() {
            return "/api/v1/reviews/" + event + "/native-retry";
        }

        String browserPath() {
            return "/api/business/reviews/events/" + event + "/retry?scope=" + scope;
        }

        @Override
        public void close() {
            context.close();
            database.close();
            try {
                Files.deleteIfExists(key);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            } finally {
                super.close();
            }
        }
    }

    @Test
    void existingWorkCredentialRetriesAndDispatchesOnceWithoutAnyReviewScopes() throws Exception {
        try (var f = new Fixture()) {
            f.post(f.machinePath(), f.credential.apiKey(), "single-retry")
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.event.state")
                    .isEqualTo("RUNNING");
            var event =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_event WHERE event_id=?", f.event);
            String task = (String) event.get("task_id");
            assertNotEquals(f.originalTask, task);
            assertNotEquals(f.run(f.originalTask), f.run(task));
            assertEquals("FAILED", f.base.store.run(f.run(f.originalTask)).status());
            assertEquals("RUNNING", f.state());
            f.post(f.machinePath(), f.credential.apiKey(), "single-retry").expectStatus().isOk();
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_review_execution"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input WHERE parent_input_id=?",
                            Integer.class,
                            f.originalInput));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(DISTINCT request_json) FROM agent_review_execution",
                            Integer.class));
            assertFalse(
                    f.authenticated().scopes().stream().anyMatch(s -> s.startsWith("reviews:")));
            verifyNoInteractions(f.collector, f.admin);
        }
    }

    @Test
    void ordinaryBrowserUsesSessionCsrfAndRepositoryGrantWithoutAdministrator() throws Exception {
        try (var f = new Fixture()) {
            f.http.post()
                    .uri("https://console.fixture" + f.browserPath())
                    .cookie("stream_user_login", "fixture-cookie")
                    .header("Origin", "https://console.fixture")
                    .header("X-CSRF-Token", "csrf")
                    .header("Idempotency-Key", "browser-retry")
                    .bodyValue(Map.of("reason", "User authorized technical retry"))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.event.state")
                    .isEqualTo("RUNNING");
            assertEquals(2, f.count("agent_api_task"));
            verifyNoInteractions(f.admin);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "anonymous",
                "revoked",
                "csrf",
                "origin",
                "grant",
                "cross-repo",
                "missing-idempotency"
            })
    void browserFailsClosed(String failure) throws Exception {
        try (var f = new Fixture()) {
            if (failure.equals("grant"))
                f.base.db.update("DELETE FROM agent_browser_repository_grant");
            if (failure.equals("cross-repo"))
                f.base.db.update(
                        "UPDATE agent_browser_repository_grant SET repository='fixture/other'");
            var request = f.http.post().uri("https://console.fixture" + f.browserPath());
            if (!failure.equals("anonymous"))
                request.cookie(
                        "stream_user_login",
                        failure.equals("revoked") ? "revoked" : "fixture-cookie");
            request.header(
                    "Origin",
                    failure.equals("origin") ? "https://evil.fixture" : "https://console.fixture");
            if (!failure.equals("csrf")) request.header("X-CSRF-Token", "csrf");
            if (!failure.equals("missing-idempotency"))
                request.header("Idempotency-Key", "browser-retry");
            request.bodyValue(Map.of("reason", "fixture"))
                    .exchange()
                    .expectStatus()
                    .is4xxClientError();
            assertEquals(1, f.count("agent_api_task"));
            assertEquals("RECOVERY_BLOCKED", f.state());
            verifyNoInteractions(f.admin);
        }
    }

    @Test
    void ordinaryApplicationApiStillNeedsControlAndNativeControlDoesNotLeak() throws Exception {
        try (var f = new Fixture()) {
            f.post("/api/v1/reviews/" + f.event + "/retry", f.credential.apiKey(), "single-retry")
                    .expectStatus()
                    .isForbidden();
            assertThrows(
                    ApiProblem.class,
                    () -> f.recovery.retry(f.authenticated(), f.event, "direct", "fixture"));
            f.retry();
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            ReflectionTestUtils.invokeMethod(
                                                    f.reviews,
                                                    "authorized",
                                                    f.authenticated(),
                                                    "reviews:control",
                                                    (Supplier<Object>) () -> null))
                            .code);
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void timerAndAdvanceNeverGetManualControl() throws Exception {
        try (var f = new Fixture()) {
            assertEquals(
                    "REVIEW_EXPLICIT_RETRY_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.nativeExecution.advance(f.scope, f.event, "fixture"))
                            .code);
            assertEquals(
                    "REVIEW_NATIVE_SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            ReflectionTestUtils.invokeMethod(
                                                    f.nativeExecution,
                                                    "within",
                                                    f.scope,
                                                    GenericAdmissionTest.REPO,
                                                    "native-platform-timer",
                                                    true,
                                                    (java.util.function.Function<
                                                                    ApiAccess.Principal, Object>)
                                                            p ->
                                                                    f.recovery.retry(
                                                                            p, f.event, "timer",
                                                                            "fixture")))
                            .code);
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void idempotencyConflictAndDifferentKeyCannotCreateSecondSuccessor() throws Exception {
        try (var f = new Fixture()) {
            f.retry();
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.nativeExecution.retry(
                                                    f.authenticated(),
                                                    f.event,
                                                    "single-retry",
                                                    "changed reason"))
                            .code);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.nativeExecution.retry(
                                    f.authenticated(), f.event, "different", "fixture"));
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void sameKeyFinishesSuccessorAfterCapacityWaitWithoutCreatingAnotherInput() throws Exception {
        try (var f = new Fixture()) {
            f.base.db.update(
                    "UPDATE agent_review_pressure SET cooldown_until=?",
                    f.base.store.now() + 60000);
            var first = f.retry();
            assertEquals("DISPATCHING", f.state());
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input WHERE parent_input_id=?",
                            Integer.class,
                            f.originalInput));
            f.base.db.update("UPDATE agent_review_pressure SET cooldown_until=0");
            var second = f.retry();
            assertEquals(first.get("retry"), second.get("retry"));
            assertEquals("RUNNING", f.state());
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input WHERE parent_input_id=?",
                            Integer.class,
                            f.originalInput));
        }
    }

    @Test
    void dispatchFailureRollsBackRetryAndSameKeyCanRecover() throws Exception {
        try (var f = new Fixture()) {
            when(f.evidence.prepare(any(), anyString(), any()))
                    .thenThrow(new ApiProblem(503, "FIXTURE_TRANSIENT"));
            assertThrows(ApiProblem.class, f::retry);
            assertEquals("RECOVERY_BLOCKED", f.state());
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input WHERE parent_input_id=?",
                            Integer.class,
                            f.originalInput));
            doReturn(List.of()).when(f.evidence).prepare(any(), anyString(), any());
            f.retry();
            assertEquals("RUNNING", f.state());
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void businessScopeHeadersCannotSelectAnotherScopeForTheConfiguredKey() throws Exception {
        try (var f = new Fixture()) {
            f.http.post()
                    .uri("https://console.fixture" + f.machinePath())
                    .header("X-API-Key", f.credential.apiKey())
                    .header("X-Agent-Tenant", "other-tenant")
                    .header("X-Agent-Subject", "other-subject")
                    .header("Idempotency-Key", "scope-retry")
                    .bodyValue(Map.of("reason", "fixture"))
                    .exchange()
                    .expectStatus()
                    .is4xxClientError();
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void concurrentIdenticalRetriesShareOneSuccessorAndReplayDoesNotAdvanceFailedSuccessor()
            throws Exception {
        try (var f = new Fixture()) {
            var start = new java.util.concurrent.CountDownLatch(1);
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var calls = new ArrayList<java.util.concurrent.Future<Map<String, Object>>>();
                for (int i = 0; i < 2; i++)
                    calls.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        return f.retry();
                                    }));
                start.countDown();
                var first = calls.getFirst().get(15, java.util.concurrent.TimeUnit.SECONDS);
                var second = calls.getLast().get(15, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(first.get("retry"), second.get("retry"));
            }
            assertEquals(2, f.count("agent_api_task"));
            String task =
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_review_event WHERE event_id=?",
                            String.class,
                            f.event);
            var claimed = f.base.store.claim(f.run(task), "offline-successor", 60000);
            assertNotNull(claimed);
            f.base.store.fail(claimed, "EXECUTION_ENGINE_PROTOCOL", "offline failure");
            f.retry();
            assertEquals(2, f.count("agent_api_task"));
            assertEquals("RUNNING", f.state());
            verifyNoInteractions(f.collector, f.admin);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "anonymous",
                "another-key",
                "other-client",
                "other-scope",
                "disabled-native",
                "missing-key",
                "revoked-key",
                "expired-key",
                "scope",
                "context-scope",
                "task-scope",
                "grant",
                "consumer",
                "unconfigured-repo",
                "disabled-repo",
                "config-client",
                "config-subject",
                "import",
                "newer",
                "expired-work",
                "running",
                "attention",
                "SUBMITTING",
                "UNKNOWN",
                "unknown-write",
                "paused"
            })
    void machineAndOriginalSafetyGatesRejectWithoutSuccessor(String failure) throws Exception {
        try (var f = new Fixture()) {
            String raw = f.credential.apiKey();
            switch (failure) {
                case "anonymous" -> raw = null;
                case "another-key" ->
                        raw =
                                f.access
                                        .issue(
                                                "alpha",
                                                new ApiAccess.KeyRequest(
                                                        f.authenticated().scopes(),
                                                        System.currentTimeMillis() + 3600000),
                                                "fixture")
                                        .apiKey();
                case "other-client" -> {
                    f.client("bravo");
                    raw = f.key("bravo").apiKey();
                }
                case "other-scope" -> {
                    f.base.db.update(
                            "UPDATE agent_review_event SET scope_key=? WHERE event_id=?",
                            "d".repeat(64),
                            f.event);
                }
                case "disabled-native" ->
                        ReflectionTestUtils.setField(f.machine, "execution", null);
                case "missing-key" -> Files.delete(f.key);
                case "revoked-key" ->
                        f.base.db.update(
                                "UPDATE agent_api_key SET revoked=TRUE WHERE key_id=?",
                                f.caller.keyId());
                case "expired-key" ->
                        f.base.db.update(
                                "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?",
                                f.caller.keyId());
                case "scope" -> {
                    var scopes = new HashSet<>(f.authenticated().scopes());
                    scopes.remove("work:execute");
                    f.restrict(scopes);
                }
                case "context-scope", "task-scope" -> {
                    var scopes = new HashSet<>(f.authenticated().scopes());
                    scopes.remove(
                            failure.equals("context-scope") ? "context:write" : "tasks:create");
                    f.restrict(scopes);
                }
                case "unconfigured-repo" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET repository='fixture/unconfigured'"
                                        + " WHERE event_id=?",
                                f.event);
                case "grant" ->
                        f.base.db.update(
                                "UPDATE agent_api_client SET grants_json='[]' WHERE"
                                        + " client_id='alpha'");
                case "consumer" -> f.damage("PYTHON");
                case "disabled-repo" -> f.damage("disabled");
                case "config-client" ->
                        f.base.db.update("UPDATE agent_review_repository SET client_id='bravo'");
                case "config-subject" ->
                        f.base.db.update(
                                "UPDATE agent_review_repository SET business_subject='other'");
                case "import" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET import_id='fixture-import' WHERE"
                                        + " event_id=?",
                                f.event);
                case "newer" -> {
                    f.base.db.update(
                            "UPDATE agent_review_event SET created_at=1 WHERE event_id=?", f.event);
                    var scopes = f.authenticated().scopes();
                    f.restrict(ApiAccess.SCOPES);
                    f.reviews.admit(
                            f.caller,
                            ApiPlatformTest.JSON.valueToTree(
                                    Map.of(
                                            "repository",
                                            GenericAdmissionTest.REPO,
                                            "number",
                                            8545,
                                            "kind",
                                            "PR",
                                            "title",
                                            "newer fixture",
                                            "head_sha",
                                            "c".repeat(40),
                                            "base_sha",
                                            "d".repeat(40),
                                            "state",
                                            "open")),
                            null,
                            null);
                    f.restrict(scopes);
                }
                case "expired-work" -> f.base.db.update("UPDATE agent_work_item SET deadline=1");
                case "running" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET state='RUNNING' WHERE event_id=?",
                                f.event);
                case "attention" ->
                        f.base.db.update(
                                "INSERT INTO"
                                    + " agent_work_attention(attention_id,work_id,report_id,question,state,created_at)"
                                    + " SELECT"
                                    + " 'fixture-attention',work_id,report_id,'fixture','OPEN',1"
                                    + " FROM agent_work_report WHERE work_id=(SELECT work_id FROM"
                                    + " agent_review_event WHERE event_id=?) LIMIT 1",
                                f.event);
                case "SUBMITTING", "UNKNOWN" ->
                        f.base.db.update(
                                "INSERT INTO"
                                    + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                                    + " VALUES('fixture-delivery',?,?,?,?,?,'COMMENT','fixture',7,?,1)",
                                f.scope,
                                GenericAdmissionTest.REPO,
                                8545,
                                f.event,
                                "b".repeat(40),
                                failure);
                case "unknown-write" ->
                        f.base.db.update(
                                "INSERT INTO"
                                    + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                                    + " SELECT"
                                    + " 'fixture-call',run_id,session_id,0,1,'fixture','fixture','fixture','fixture',1,'UNKNOWN','{}',1"
                                    + " FROM agent_run WHERE run_id=?",
                                f.run(f.originalTask));
                case "paused" ->
                        f.base.db.update(
                                "INSERT INTO agent_review_runtime_policy"
                                        + " VALUES(?,?,1,TRUE,'fixture','fixture',1)",
                                f.event,
                                f.scope);
            }
            var response = f.post(f.machinePath(), raw, "single-retry");
            assertTrue(response.returnResult(String.class).getStatus().isError(), failure);
            assertEquals(1, f.count("agent_api_task"), failure);
            assertEquals(1, f.count("agent_review_execution"), failure);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_input WHERE parent_input_id=?",
                            Integer.class,
                            f.originalInput),
                    failure);
        }
    }
}
