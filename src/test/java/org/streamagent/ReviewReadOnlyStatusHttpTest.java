package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.*;

/**
 * Actual WebFlux mappings/envelopes with real H2 reads and application/repository authorization.
 */
class ReviewReadOnlyStatusHttpTest {
    @org.springframework.context.annotation.Configuration
    @org.springframework.web.reactive.config.EnableWebFlux
    static class WebConfig {}

    static class Http implements AutoCloseable {
        final ReviewReadOnlyStatusTest.Fixture f = new ReviewReadOnlyStatusTest.Fixture();
        final DatabaseTasks database = new DatabaseTasks();
        final ReviewPublisher publisher = mock(ReviewPublisher.class);
        final ReviewScheduleBridge schedules = mock(ReviewScheduleBridge.class);
        final UnifiedBrowserSecurity browser = mock(UnifiedBrowserSecurity.class);
        final WebTestClient client;
        final org.springframework.context.annotation.AnnotationConfigApplicationContext context =
                new org.springframework.context.annotation.AnnotationConfigApplicationContext();

        Http() throws Exception {
            var session =
                    new UserLogins.LoginSession(
                            "session",
                            "csrf",
                            "account",
                            "user",
                            Long.MAX_VALUE,
                            false,
                            "fixture",
                            true);
            when(browser.authenticate(any(), eq(false)))
                    .thenAnswer(
                            invocation -> {
                                org.springframework.http.server.reactive.ServerHttpRequest r =
                                        invocation.getArgument(0);
                                if (!"fixture-session"
                                        .equals(r.getHeaders().getFirst("X-Fixture-Session")))
                                    throw new AdminSecurity.Rejected(
                                            HttpStatus.UNAUTHORIZED, "login_session_required");
                                return session;
                            });
            f.base.db.update(
                    "INSERT INTO agent_browser_repository_grant"
                            + " VALUES('account','user',?,?,?,?,?,TRUE,1,'fixture',1)",
                    f.scope,
                    ReviewReadOnlyStatusTest.REPO,
                    f.caller.clientId(),
                    f.caller.businessTenant(),
                    f.caller.businessSubject());
            // Empty legacy business identifiers are registered through the same API fixture path.
            var console =
                    new ReviewConsoleController(mock(AdminSecurity.class), f.console, database);
            ReflectionTestUtils.setField(console, "browser", browser);
            ReflectionTestUtils.setField(console, "access", new BrowserReviewAccess(f.base.db));
            var business =
                    new ReviewBusinessController(
                            f.reviews,
                            f.business,
                            publisher,
                            schedules,
                            f.access,
                            new ApiTransport(false),
                            database,
                            mock(ReviewFollowups.class),
                            mock(ReviewLifecycle.class),
                            mock(ReviewRecovery.class),
                            mock(ReviewHistory.class),
                            mock(ReviewControls.class),
                            mock(ReviewAdmission.class),
                            mock(ReviewRetention.class));
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new org.springframework.core.env.MapPropertySource(
                                    "fixture",
                                    Map.of(
                                            "agent.api.enabled",
                                            "true",
                                            "agent.api.work-items-enabled",
                                            "true",
                                            "agent.api.review-business-enabled",
                                            "true",
                                            "agent.deployment.role",
                                            "all")));
            context.register(WebConfig.class);
            context.registerBean(UnifiedBrowserSecurity.class, () -> browser);
            context.registerBean(
                    BrowserReviewAccess.class, () -> new BrowserReviewAccess(f.base.db));
            context.registerBean(ReviewConsoleController.class, () -> console);
            context.registerBean(ReviewBusinessController.class, () -> business);
            context.registerBean(ApiProblems.class, ApiProblems::new);
            context.refresh();
            client =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .baseUrl("https://fixture.test")
                            .responseTimeout(Duration.ofSeconds(15))
                            .build();
        }

        String list(String prefix) {
            return prefix.equals("/api/v1/reviews")
                    ? prefix + "?repository=" + ReviewReadOnlyStatusTest.REPO
                    : prefix
                            + "/events?scope="
                            + f.scope
                            + "&repository="
                            + ReviewReadOnlyStatusTest.REPO;
        }

        WebTestClient.ResponseSpec get(String path) {
            return client.get()
                    .uri(path)
                    .header("X-API-Key", f.credential.apiKey())
                    .header("X-Agent-Tenant", f.caller.businessTenant())
                    .header("X-Agent-Subject", f.caller.businessSubject())
                    .header("X-Fixture-Session", "fixture-session")
                    .exchange();
        }

        JsonNode json(WebTestClient.ResponseSpec response) throws Exception {
            return ApiPlatformTest.JSON.readTree(
                    response.expectStatus()
                            .isOk()
                            .expectHeader()
                            .valueEquals("Cache-Control", "no-store")
                            .expectBody()
                            .returnResult()
                            .getResponseBody());
        }

        public void close() {
            context.close();
            database.close();
            f.close();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"/api/admin/console/reviews", "/api/business/reviews", "/api/v1/reviews"})
    void defaultsFiltersAndDetailsPreserveEnvelopesWithoutMutatingLedgers(String prefix)
            throws Exception {
        try (var h = new Http()) {
            String id = h.f.event(1);
            h.f.prep(id, "RETRY", ReviewReadOnlyStatusTest.SECRET);
            h.f.state(id, "PENDING", "PREPARATION_RETRY_WAIT");
            h.f.event(2);
            var events =
                    h.f.base.db.queryForList("SELECT * FROM agent_review_event ORDER BY event_id");
            var ledger = h.f.base.db.queryForList("SELECT * FROM agent_review_preparation_failure");
            var tasks = h.f.count("agent_api_task");
            var audits = h.f.count("agent_review_audit");
            var all = h.json(h.get(h.list(prefix)));
            assertEquals(prefix.endsWith("v1/reviews"), all.isArray());
            assertEquals(2, all.isArray() ? all.size() : all.path("items").size());
            var filtered =
                    h.json(h.get(h.list(prefix) + "&preparation=RETRY&state=PENDING&limit=1"));
            var items = filtered.isArray() ? filtered : filtered.path("items");
            assertEquals(1, items.size());
            assertEquals(id, items.get(0).path("event_id").asText());
            assertTrue(
                    items.get(0)
                            .path("read_only_status")
                            .path("preparation")
                            .path("active")
                            .asBoolean());
            String path =
                    prefix
                            + (all.isArray() ? "/" : "/events/")
                            + id
                            + (all.isArray() ? "" : "?scope=" + h.f.scope);
            var detail = h.json(h.get(path));
            assertEquals(id, detail.path("event_id").asText());
            assertEquals(
                    "PREPARATION_UNAVAILABLE",
                    detail.path("read_only_status").path("preparation").path("code").asText());
            assertFalse(detail.toString().contains(ReviewReadOnlyStatusTest.SECRET));
            if (all.isArray()) {
                assertTrue(detail.path("preparation_failure").isArray());
                assertTrue(detail.path("preparation_failure").get(0).path("reason").isTextual());
            }
            assertEquals(
                    events,
                    h.f.base.db.queryForList("SELECT * FROM agent_review_event ORDER BY event_id"));
            assertEquals(
                    ledger,
                    h.f.base.db.queryForList("SELECT * FROM agent_review_preparation_failure"));
            assertEquals(tasks, h.f.count("agent_api_task"));
            assertEquals(audits, h.f.count("agent_review_audit"));
            verifyNoInteractions(h.publisher, h.schedules, h.f.collector, h.f.evidence);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"/api/admin/console/reviews", "/api/business/reviews", "/api/v1/reviews"})
    void malformedAndIllegalFiltersFailClosedOnEveryRoute(String prefix) throws Exception {
        try (var h = new Http()) {
            for (String key : List.of("state", "supersession", "preparation", "reconciliation"))
                for (String bad :
                        List.of(
                                "",
                                "pending",
                                " PENDING",
                                "PENDING ",
                                "PENDING\n",
                                "PENDING' OR 1=1--",
                                "invalid")) {
                    h.client
                            .get()
                            .uri(
                                    builder ->
                                            builder.path(
                                                            prefix
                                                                    + (prefix.endsWith("v1/reviews")
                                                                            ? ""
                                                                            : "/events"))
                                                    .queryParam("scope", h.f.scope)
                                                    .queryParam(
                                                            "repository",
                                                            ReviewReadOnlyStatusTest.REPO)
                                                    .queryParam(key, bad)
                                                    .build())
                            .header("X-API-Key", h.f.credential.apiKey())
                            .header("X-Agent-Tenant", h.f.caller.businessTenant())
                            .header("X-Agent-Subject", h.f.caller.businessSubject())
                            .header("X-Fixture-Session", "fixture-session")
                            .exchange()
                            .expectStatus()
                            .isBadRequest()
                            .expectBody()
                            .jsonPath("$.code")
                            .isEqualTo("INVALID_REVIEW_STATUS_FILTER");
                }
            h.get(h.list(prefix) + "&limit=0").expectStatus().isBadRequest();
            h.get(h.list(prefix) + "&before=0").expectStatus().isBadRequest();
        }
    }

    @Test
    void applicationKeyAndBrowserRepositoryGrantsRemainRequired() throws Exception {
        try (var h = new Http()) {
            String id = h.f.event(1);
            h.client
                    .get()
                    .uri(h.list("/api/v1/reviews"))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            h.client
                    .get()
                    .uri(h.list("/api/business/reviews"))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            h.f.base.db.update("UPDATE agent_browser_repository_grant SET enabled=FALSE");
            h.get(h.list("/api/business/reviews") + "&preparation=RETRY")
                    .expectStatus()
                    .isForbidden();
            h.get("/api/admin/console/reviews/events/" + id + "?scope=" + h.f.scope)
                    .expectStatus()
                    .isForbidden();
            h.f.client("beta");
            String foreign = h.f.key("beta").apiKey();
            h.client
                    .get()
                    .uri("/api/v1/reviews/" + id)
                    .header("X-API-Key", foreign)
                    .exchange()
                    .expectStatus()
                    .isNotFound();
            var narrow =
                    h.f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:read"), System.currentTimeMillis() + 100000),
                            "fixture");
            h.client
                    .get()
                    .uri(h.list("/api/v1/reviews"))
                    .header("X-API-Key", narrow.apiKey())
                    .exchange()
                    .expectStatus()
                    .isForbidden();
        }
    }

    @Test
    void reconciliationFiltersUseAnyEligibleDeliveryThroughHttp() throws Exception {
        try (var h = new Http()) {
            String old = h.f.event(1), task = h.f.dispatchReview(old);
            h.f.operation(old, task, "COMMENT", "PENDING");
            h.f.operation(old, task, "APPROVE", "RECONCILED");
            h.f.event(2);
            for (String prefix :
                    List.of(
                            "/api/admin/console/reviews",
                            "/api/business/reviews",
                            "/api/v1/reviews")) {
                var result = h.json(h.get(h.list(prefix) + "&reconciliation=PENDING&limit=1"));
                var rows = result.isArray() ? result : result.path("items");
                assertEquals(1, rows.size());
                assertEquals(old, rows.get(0).path("event_id").asText());
                assertEquals(
                        2,
                        rows.get(0)
                                .path("read_only_status")
                                .path("reconciliation")
                                .path("operations")
                                .size());
            }
        }
    }
}
