package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.*;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

class ReviewPreparationResumeTest {
    static final String HEAD = "b".repeat(40), BASE = "c".repeat(40), NEW_HEAD = "d".repeat(40);
    static final String REPO = GenericAdmissionTest.REPO;
    static final String PR_PATH = "/repos/" + REPO + "/pulls/7626";
    static final String ACTION = "NATIVE_PREPARATION_RESUME", KEY = "fixture-resume";
    static final String REASON = "Restore the verified hold";
    static final String PATH_UNSAFE = "REVIEW_SOURCE_PATH_UNSAFE";

    @EnableWebFlux
    @org.springframework.boot.test.context.TestConfiguration
    static class HttpConfiguration {}

    static final class Fixture extends GenericAdmissionTest.Fixture {
        final Path keyFile;
        final DatabaseTasks database = new DatabaseTasks();
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final ReviewGitHub github = mock(ReviewGitHub.class);
        final ObjectNode live = ApiPlatformTest.JSON.createObjectNode();
        final Set<String> scopes = new HashSet<>(ApiAccess.SCOPES);
        final WebTestClient http;
        final String held;
        final String historical;
        Consumer<String> onFetch = ignored -> {};
        int pullGets;

        Fixture() throws Exception {
            this(false);
        }

        Fixture(boolean priorAtNewHead) throws Exception {
            if (priorAtNewHead) {
                var previous =
                        ApiPlatformTest.JSON
                                .createObjectNode()
                                .put("repository", REPO)
                                .put("number", 7626)
                                .put("kind", "PR")
                                .put("title", "Earlier head")
                                .put("head_sha", NEW_HEAD)
                                .put("base_sha", BASE)
                                .put("state", "open");
                historical = (String) reviews.admit(caller, previous, null, null).get("event_id");
            } else historical = null;
            held = event(7626);
            when(evidence.prepare(any(), eq(held), any()))
                    .thenThrow(new ApiProblem(409, PATH_UNSAFE));
            assertEquals("PREPARATION_HELD", business.advance(caller, held).get("state"));
            reset(evidence);
            when(evidence.prepare(any(), anyString(), any())).thenReturn(List.of());

            live.put("number", 7626)
                    .put("title", "Fresh pull request")
                    .put("body", "Fresh evidence")
                    .put("state", "open")
                    .put("draft", false)
                    .put("merged", false)
                    .put("changed_files", 0);
            live.putObject("head").put("sha", HEAD);
            live.putObject("base").put("sha", BASE).putObject("repo").put("full_name", REPO);
            when(github.get(anyString()))
                    .thenAnswer(
                            call -> {
                                assertFalse(
                                        TransactionSynchronizationManager
                                                .isActualTransactionActive(),
                                        "source collection must run outside the review"
                                                + " transaction");
                                String path = call.getArgument(0);
                                if (PR_PATH.equals(path)) pullGets++;
                                onFetch.accept(path);
                                if (PR_PATH.equals(path)) return live.deepCopy();
                                if (path.contains("/check-runs?"))
                                    return ApiPlatformTest.JSON
                                            .createObjectNode()
                                            .put("total_count", 0)
                                            .set(
                                                    "check_runs",
                                                    ApiPlatformTest.JSON.createArrayNode());
                                if (path.contains("/status?"))
                                    return ApiPlatformTest.JSON
                                            .createObjectNode()
                                            .put("total_count", 0)
                                            .set(
                                                    "statuses",
                                                    ApiPlatformTest.JSON.createArrayNode());
                                return ApiPlatformTest.JSON.createArrayNode();
                            });
            var collector = new ReviewCollector(github, ApiPlatformTest.JSON);
            ReflectionTestUtils.setField(business, "collector", collector);
            keyFile = Files.createTempFile("prep-resume-fixture-", ".key");
            Files.writeString(keyFile, credential.apiKey());
            var execution =
                    new ReviewNativeExecution(
                            reviews, business, null, guard, keyFile.toString(), keyFile.toString());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("native", execution);
            ReflectionTestUtils.setField(
                    reviews, "nativeExecution", beans.getBeanProvider(ReviewNativeExecution.class));

            var controls = new ReviewControls(reviews, work, collector);
            var machine =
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
                            null,
                            null,
                            controls,
                            null,
                            null);
            org.springframework.boot.test.util.TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.work-items-enabled=true",
                            "agent.api.review-business-enabled=true",
                            "agent.local-execution.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(HttpConfiguration.class);
            context.registerBean(ReviewNativeExecution.class, () -> execution);
            context.registerBean(ReviewBusinessController.class, () -> machine);
            context.registerBean(ApiProblems.class);
            context.refresh();
            http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .responseTimeout(Duration.ofSeconds(10))
                            .build();
            scopes.removeIf(s -> s.startsWith("reviews:"));
            saveScopes();
        }

        void saveScopes() {
            base.db.update(
                    "UPDATE agent_api_key SET scopes_json=? WHERE key_id=?",
                    access.encode(scopes),
                    caller.keyId());
            base.db.update(
                    "UPDATE agent_api_client SET scopes_json=? WHERE client_id=?",
                    access.encode(scopes),
                    caller.clientId());
        }

        String issueAnotherKey() {
            return access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(scopes, System.currentTimeMillis() + 3600000),
                            "fixture")
                    .apiKey();
        }

        WebTestClient.ResponseSpec post(
                String route, String raw, String tenant, String idem, String expected) {
            var request =
                    http.post().uri("https://console.fixture/api/v1/reviews/" + held + "/" + route);
            if (raw != null) request.header("X-API-Key", raw);
            if (tenant != null) {
                request.header("X-Agent-Tenant", tenant);
                request.header("X-Agent-Subject", "wrong-subject");
            }
            if (idem != null) request.header("Idempotency-Key", idem);
            if ("duplicate".equals(idem)) request.header("Idempotency-Key", "second");
            return request.bodyValue(Map.of("reason", REASON, "expected_head", expected))
                    .exchange();
        }

        WebTestClient.ResponseSpec resume(String expected) {
            return post("native-resume", credential.apiKey(), null, KEY, expected);
        }

        Map<String, Object> eventRow(String id) {
            var row = base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", id);
            var lower = new LinkedHashMap<String, Object>();
            row.forEach((k, v) -> lower.put(k.toLowerCase(Locale.ROOT), v));
            return lower;
        }

        JsonNode snapshot(String id) throws Exception {
            return ApiPlatformTest.JSON.readTree((String) eventRow(id).get("snapshot_json"));
        }

        Map<String, Object> journal() {
            return base.db.queryForMap(
                    "SELECT * FROM agent_review_command WHERE scope_key=? AND key_hash=?",
                    ReviewStore.scope(caller),
                    ApiAccess.hash("review-control:" + ACTION + ":" + KEY));
        }

        JsonNode ok(String expected) throws Exception {
            var response = resume(expected).expectStatus().isOk().expectBody().returnResult();
            return ApiPlatformTest.JSON.readTree(response.getResponseBody());
        }

        void unchanged() {
            assertEquals("PREPARATION_HELD", eventRow(held).get("state"));
            assertEquals(
                    "HELD",
                    base.db.queryForObject(
                            "SELECT status FROM agent_review_preparation_failure WHERE event_id=?",
                            String.class,
                            held));
            assertEquals(0, count("agent_api_task"));
            assertEquals(0, count("agent_review_command"));
            verify(github, never()).post(anyString(), any());
        }

        @Override
        public void close() {
            context.close();
            database.close();
            try {
                Files.deleteIfExists(keyFile);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            } finally {
                super.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"anonymous", "key", "client", "tenant", "scope", "revoked", "ordinary"})
    void transportAndConfiguredIdentityDenyBeforeSourceRead(String variant) throws Exception {
        try (var f = new Fixture()) {
            String raw = f.credential.apiKey(), tenant = null, route = "native-resume";
            switch (variant) {
                case "anonymous" -> raw = null;
                case "key" -> raw = f.issueAnotherKey();
                case "client" -> {
                    f.client("bravo");
                    raw = f.key("bravo").apiKey();
                }
                case "tenant" -> tenant = "other-tenant";
                case "scope" -> {
                    f.scopes.remove("context:write");
                    f.saveScopes();
                }
                case "revoked" ->
                        f.base.db.update(
                                "UPDATE agent_api_key SET revoked=TRUE WHERE key_id=?",
                                f.caller.keyId());
                case "ordinary" -> route = "resume";
                default -> fail(variant);
            }
            var denied = f.post(route, raw, tenant, KEY, HEAD).expectStatus();
            if ("key".equals(variant))
                denied.isForbidden()
                        .expectBody()
                        .jsonPath("$.code")
                        .isEqualTo("REVIEW_NATIVE_IDENTITY_DENIED");
            else if ("ordinary".equals(variant) || "scope".equals(variant))
                denied.isForbidden().expectBody().jsonPath("$.code").isEqualTo("SCOPE_DENIED");
            else denied.is4xxClientError();
            verifyNoInteractions(f.github);
            f.unchanged();
        }
    }

    @Test
    void sameHeadJournalsAndDispatchesExactlyOnceWithReadOnlyReplays() throws Exception {
        try (var f = new Fixture()) {
            var original = f.eventRow(f.held);
            var response = f.ok(HEAD);
            var receipt = response.path("resume");
            assertEquals(f.held, receipt.path("original_event_id").asText());
            assertEquals(f.held, receipt.path("target_event_id").asText());
            assertEquals("SAME_HEAD", receipt.path("mode").asText());
            assertEquals(HEAD, receipt.path("expected_head").asText());
            assertEquals("PENDING", receipt.path("state").asText());
            assertEquals("RUNNING", response.path("event").path("state").asText());
            assertEquals(original.get("snapshot_json"), f.eventRow(f.held).get("snapshot_json"));
            var journal = f.journal();
            assertEquals(f.held, journal.get("event_id"));
            assertEquals(
                    ApiAccess.hash(f.access.encode(List.of(f.held, ACTION, REASON, HEAD))),
                    journal.get("request_hash"));
            assertEquals(
                    receipt, ApiPlatformTest.JSON.readTree((String) journal.get("receipt_json")));
            assertEquals(receipt, f.ok(HEAD).path("resume"));
            f.resume(NEW_HEAD)
                    .expectStatus()
                    .isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("IDEMPOTENCY_CONFLICT");
            assertEquals(1, f.pullGets);
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_review_execution"));
            assertEquals(1, f.count("agent_review_command"));
            assertEquals(1, f.count("agent_review_event"));
            verify(f.evidence, times(1)).prepare(any(), eq(f.held), any());
            verify(f.github, never()).post(anyString(), any());
        }
    }

    @Test
    void changedHeadCreatesFreshImmutableChildWithOriginalFrozenPolicyAndExactReceipt()
            throws Exception {
        try (var f = new Fixture()) {
            var original = f.eventRow(f.held);
            var originalFailure =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_preparation_failure WHERE event_id=?",
                            f.held);
            f.base.db.update(
                    "UPDATE agent_review_repository SET policy_hash=?,publication='gated' WHERE"
                            + " scope_key=?",
                    "e".repeat(64),
                    ReviewStore.scope(f.caller));
            ((ObjectNode) f.live.path("head")).put("sha", NEW_HEAD);
            var response = f.ok(NEW_HEAD);
            var receipt = response.path("resume");
            String target = receipt.path("target_event_id").asText();
            assertNotEquals(f.held, target);
            assertEquals(f.held, receipt.path("original_event_id").asText());
            assertEquals("CHANGED_HEAD", receipt.path("mode").asText());
            assertEquals(NEW_HEAD, receipt.path("expected_head").asText());
            assertEquals(target, response.path("event").path("event_id").asText());
            assertEquals("RUNNING", response.path("event").path("state").asText());
            assertEquals("SUPERSEDED", f.eventRow(f.held).get("state"));
            assertEquals("NEWER_EVIDENCE", f.eventRow(f.held).get("diagnostic"));
            assertEquals(original.get("snapshot_json"), f.eventRow(f.held).get("snapshot_json"));
            assertEquals(
                    originalFailure,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_preparation_failure WHERE event_id=?",
                            f.held));
            assertEquals(original.get("policy_hash"), f.eventRow(target).get("policy_hash"));
            assertEquals(
                    f.snapshot(f.held).path("review_configuration"),
                    f.snapshot(target).path("review_configuration"));
            assertEquals("Fresh evidence", f.snapshot(target).path("body").asText());
            assertEquals(NEW_HEAD, f.snapshot(target).path("head_sha").asText());
            String audit =
                    f.base.db.queryForObject(
                            "SELECT detail_json FROM agent_review_audit WHERE"
                                    + " action='SUPERSEDE_UNSTARTED' AND entity_id=?",
                            String.class,
                            f.held);
            assertEquals(target, ApiPlatformTest.JSON.readTree(audit).path("successor").asText());
            assertEquals(receipt, f.ok(NEW_HEAD).path("resume"));
            assertEquals(4, f.pullGets);
            assertEquals(2, f.count("agent_review_event"));
            assertEquals(1, f.count("agent_api_task"));
            verify(f.evidence, only()).prepare(any(), eq(target), any());
            verify(f.github, never()).post(anyString(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "draft",
                "closed",
                "merged",
                "wrong-head",
                "missing-draft",
                "missing-key",
                "duplicate-key",
                "abbreviated"
            })
    void rejectsInvalidRequestOrLiveSourceWithNoJournal(String variant) throws Exception {
        try (var f = new Fixture()) {
            String key = KEY, expected = HEAD;
            switch (variant) {
                case "draft" -> f.live.put("draft", true);
                case "closed" -> f.live.put("state", "closed");
                case "merged" -> f.live.put("merged", true);
                case "wrong-head" -> expected = NEW_HEAD;
                case "missing-draft" -> f.live.remove("draft");
                case "missing-key" -> key = null;
                case "duplicate-key" -> key = "duplicate";
                case "abbreviated" -> expected = HEAD.substring(0, 12);
                default -> fail(variant);
            }
            f.post("native-resume", f.credential.apiKey(), null, key, expected)
                    .expectStatus()
                    .isEqualTo(
                            "missing-draft".equals(variant)
                                    ? 502
                                    : Set.of("missing-key", "duplicate-key", "abbreviated")
                                                    .contains(variant)
                                            ? 400
                                            : 409);
            f.unchanged();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshot", "lease", "pause", "delivery", "work", "non-held"})
    void refusesUnsafeOriginalBeforeReadingGitHub(String variant) throws Exception {
        try (var f = new Fixture()) {
            switch (variant) {
                case "snapshot" ->
                        f.base.db.update(
                                "UPDATE agent_review_preparation_failure SET snapshot_hash=? WHERE"
                                        + " event_id=?",
                                "f".repeat(64),
                                f.held);
                case "lease" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET lease_hash=?,lease_until=? WHERE"
                                        + " event_id=?",
                                "f".repeat(64),
                                System.currentTimeMillis() + 60000,
                                f.held);
                case "pause" ->
                        f.base.db.update(
                                "INSERT INTO agent_review_runtime_policy"
                                        + " VALUES(?,?,1,TRUE,'test','test',1)",
                                f.held,
                                ReviewStore.scope(f.caller));
                case "delivery" ->
                        f.base.db.update(
                                "INSERT INTO"
                                    + " agent_review_delivery(delivery_id,scope_key,repository,"
                                    + "item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                                    + " VALUES('fixture-delivery',?,?,7626,?,?,'COMMENT','fixture',7,'UNKNOWN',1)",
                                ReviewStore.scope(f.caller),
                                REPO,
                                f.held,
                                HEAD);
                case "work" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET work_id='unconfirmed-work' WHERE"
                                        + " event_id=?",
                                f.held);
                case "non-held" ->
                        f.base.db.update(
                                "UPDATE agent_review_event SET state='PENDING' WHERE event_id=?",
                                f.held);
                default -> fail(variant);
            }
            f.resume(HEAD).expectStatus().isEqualTo(409);
            verifyNoInteractions(f.github);
            if ("non-held".equals(variant)) assertEquals(0, f.count("agent_review_command"));
            else f.unchanged();
        }
    }

    @Test
    void changedHeadAlreadyAdmittedIsNeverReused() throws Exception {
        try (var f = new Fixture(true)) {
            ((ObjectNode) f.live.path("head")).put("sha", NEW_HEAD);
            f.resume(NEW_HEAD)
                    .expectStatus()
                    .isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("REVIEW_PREPARATION_HEAD_ALREADY_ADMITTED");
            assertEquals(2, f.count("agent_review_event"));
            f.unchanged();
        }
    }

    @Test
    void priorUnresolvedToolWriteBlocksThePrEvenWhenTheOriginalHoldHasNoTask() throws Exception {
        try (var f = new Fixture(true)) {
            String run = f.genericRun();
            f.base.db.update(
                    "INSERT INTO agent_review_execution"
                            + " SELECT ?,1,'earlier-input','earlier-attempt',task_id,'{}',1"
                            + " FROM agent_api_task WHERE run_id=?",
                    f.historical,
                    run);
            f.base.db.update(
                    "INSERT INTO agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,"
                        + "provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                        + " SELECT"
                        + " 'fixture-call',run_id,session_id,0,1,'fixture','fixture','fixture',"
                        + " 'fixture',1,'UNKNOWN','{}',1 FROM agent_run WHERE run_id=?",
                    run);
            f.resume(HEAD)
                    .expectStatus()
                    .isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("REVIEW_DELIVERY_RECONCILIATION_REQUIRED");
            assertEquals("PREPARATION_HELD", f.eventRow(f.held).get("state"));
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_review_command"));
            verifyNoInteractions(f.github);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "changed-head",
                "changed-base",
                "draft",
                "grant",
                "epoch",
                "pause",
                "newer",
                "rotated-key"
            })
    void rechecksSourceAndBusinessGatesAfterChangedHeadCollection(String variant) throws Exception {
        try (var f = new Fixture()) {
            ((ObjectNode) f.live.path("head")).put("sha", NEW_HEAD);
            String otherKey = "rotated-key".equals(variant) ? f.issueAnotherKey() : null;
            f.onFetch =
                    path -> {
                        if (!PR_PATH.equals(path) || f.pullGets != 4) return;
                        switch (variant) {
                            case "changed-head" ->
                                    ((ObjectNode) f.live.path("head")).put("sha", "e".repeat(40));
                            case "changed-base" ->
                                    ((ObjectNode) f.live.path("base")).put("sha", "f".repeat(40));
                            case "draft" -> f.live.put("draft", true);
                            case "grant" ->
                                    f.base.db.update(
                                            "UPDATE agent_api_client SET grants_json=? WHERE"
                                                    + " client_id=?",
                                            f.access.encode(List.of("generate.text@1")),
                                            f.caller.clientId());
                            case "epoch" ->
                                    f.base.db.update(
                                            "UPDATE agent_review_consumer SET epoch=2 WHERE"
                                                    + " repository=?",
                                            REPO);
                            case "pause" ->
                                    f.base.db.update(
                                            "INSERT INTO agent_review_runtime_policy"
                                                    + " VALUES(?,?,1,TRUE,'test','test',1)",
                                            f.held,
                                            ReviewStore.scope(f.caller));
                            case "newer" -> {
                                try {
                                    var next = (ObjectNode) f.snapshot(f.held);
                                    next.put("head_sha", "f".repeat(40));
                                    f.base.db.update(
                                            "INSERT INTO"
                                                + " agent_review_event(event_id,scope_key,repository,item_number,kind,"
                                                + "head_sha,base_sha,policy_hash,dedup_hash,event_key,source,snapshot_json,"
                                                + "state,diagnostic,lease_until,lease_epoch,created_at,updated_at,protocol_version)"
                                                + " SELECT"
                                                + " 'newer',scope_key,repository,item_number,kind,?,base_sha,"
                                                + " policy_hash,'newer-dedup','newer-key',source,?,'PENDING','QUEUED',"
                                                + " 0,0,created_at+1,updated_at+1,protocol_version"
                                                + " FROM agent_review_event WHERE event_id=?",
                                            next.path("head_sha").asText(),
                                            next.toString(),
                                            f.held);
                                } catch (Exception ex) {
                                    throw new AssertionError(ex);
                                }
                            }
                            case "rotated-key" -> {
                                try {
                                    Files.writeString(f.keyFile, otherKey);
                                } catch (java.io.IOException ex) {
                                    throw new java.io.UncheckedIOException(ex);
                                }
                            }
                            default -> fail(variant);
                        }
                    };
            String expectedCode =
                    switch (variant) {
                        case "changed-head" -> "REVIEW_EXPECTED_HEAD_MISMATCH";
                        case "changed-base" -> "REVIEW_HEAD_CHANGED_DURING_COLLECTION";
                        case "draft" -> "REVIEW_SOURCE_DRAFT";
                        case "grant" -> "CAPABILITY_DENIED";
                        case "epoch" -> "REVIEW_CONSUMER_FENCED";
                        case "pause" -> "REVIEW_OPERATOR_PAUSED";
                        case "newer" -> "REVIEW_SUPERSEDED";
                        case "rotated-key" -> "REVIEW_NATIVE_IDENTITY_DENIED";
                        default -> throw new AssertionError(variant);
                    };
            f.resume(NEW_HEAD)
                    .expectStatus()
                    .is4xxClientError()
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo(expectedCode);
            assertEquals(4, f.pullGets);
            f.unchanged();
        }
    }

    @Test
    void newPreparationHitsTheNormalSourceGateAndReplayNeverResetsTheHold(@TempDir Path temporary)
            throws Exception {
        try (var f = new Fixture()) {
            Path root = temporary.toRealPath();
            Files.createDirectory(root.resolve("cache"));
            Path unsafe =
                    Files.createSymbolicLink(root.resolve("redirected-cache"), Path.of("cache"));
            Class<?> sourceCache = Class.forName("org.streamagent.domain.review.ReviewSourceCache");
            when(f.evidence.prepare(any(), anyString(), any()))
                    .thenAnswer(
                            call -> {
                                ReflectionTestUtils.invokeMethod(sourceCache, "safePath", unsafe);
                                throw new AssertionError("source cache symlink was accepted");
                            });
            ((ObjectNode) f.live.path("head")).put("sha", NEW_HEAD);
            var response = f.ok(NEW_HEAD);
            var receipt = response.path("resume");
            String target = receipt.path("target_event_id").asText();
            assertEquals("PREPARATION_HELD", response.path("event").path("state").asText());
            assertEquals(
                    PATH_UNSAFE,
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            String.class,
                            target));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT attempts FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            Integer.class,
                            target));
            reset(f.evidence);
            assertEquals(receipt, f.ok(NEW_HEAD).path("resume"));
            verifyNoInteractions(f.evidence);
            assertEquals(4, f.pullGets);
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_review_command"));
            assertEquals(2, f.count("agent_review_event"));
        }
    }

    @Test
    void failureAfterCommitLeavesReceiptAndReplayCannotReenterPendingPreparation()
            throws Exception {
        try (var f = new Fixture()) {
            when(f.evidence.prepare(any(), anyString(), any()))
                    .thenThrow(new ApiProblem(503, "FIXTURE_FAILURE"));
            f.resume(HEAD).expectStatus().isEqualTo(503);
            assertEquals("PENDING", f.eventRow(f.held).get("state"));
            assertEquals(1, f.count("agent_review_command"));
            assertEquals(0, f.count("agent_api_task"));
            reset(f.evidence);
            var replay = f.ok(HEAD);
            assertEquals(f.held, replay.path("resume").path("target_event_id").asText());
            assertEquals("PENDING", replay.path("event").path("state").asText());
            verifyNoInteractions(f.evidence);
            assertEquals(1, f.pullGets);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "DONE"})
    void replayDoesNotSettleOrRetryAnAlreadyAcceptedOrCompletedAttempt(String state)
            throws Exception {
        try (var f = new Fixture()) {
            var first = f.ok(HEAD);
            String task = first.path("event").path("task_id").asText();
            if ("FAILED".equals(state)) {
                var run = f.base.store.claim(f.run(task), "fixture-worker", 60000);
                assertNotNull(run);
                f.base.store.fail(run, "EXECUTION_ENGINE_PROTOCOL", "offline fixture failure");
            } else {
                f.base.db.update(
                        "UPDATE agent_review_event SET state='DONE' WHERE event_id=?", f.held);
            }
            var before = f.eventRow(f.held);
            var replay = f.ok(HEAD);
            assertEquals(first.path("resume"), replay.path("resume"));
            assertEquals(task, replay.path("event").path("task_id").asText());
            assertEquals(before, f.eventRow(f.held));
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_review_execution"));
            assertEquals(1, f.pullGets);
            verify(f.evidence, times(1)).prepare(any(), anyString(), any());
        }
    }
}
