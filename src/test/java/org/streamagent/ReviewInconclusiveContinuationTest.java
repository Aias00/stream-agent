package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.engine.WorkerEngineTools;
import org.streamagent.worker.tools.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ReviewInconclusiveContinuationTest {
    private static final String REPO = GenericAdmissionTest.REPO;
    private static final long NUMBER = 7626;
    private static final String HEAD = "b".repeat(40), BASE = "c".repeat(40), NEW = "d".repeat(40);
    private static final String REASON = "Verified fresh evidence";
    private static final String ACTION = "NATIVE_INCONCLUSIVE_CONTINUE";
    private static final String CAPABILITY = "fixture.continuation";
    private static final Set<String> TOOLS = Set.of("resource_read", "resource_diff");
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    @TempDir Path temp;

    static final class Fixture extends GenericAdmissionTest.Fixture {
        final ResourceSnapshotsTest.Cache cache;
        final String head, baseSha;
        final ContextResources contexts;
        final ReviewFollowups followups;
        final ReviewGitHub github = mock(ReviewGitHub.class);
        final ReviewCollector source = spy(new ReviewCollector(github, JSON));
        final ReviewNativeExecution nativeReview;
        final DatabaseTasks database = new DatabaseTasks();
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final WebTestClient http;
        final Set<String> scopes = new HashSet<>(ApiAccess.SCOPES);
        final WorkerEngineTools bridge;
        ObjectNode fresh;
        ObjectNode live;
        Runnable afterLiveRead = () -> {};

        Fixture(Path directory, boolean pinned) throws Exception {
            var settings =
                    new ToolSettings(
                            true, false, List.copyOf(TOOLS), 16, 16, 1000000, 16000, 64000, "");
            ReflectionTestUtils.setField(access, "toolSettings", settings);
            ReflectionTestUtils.setField(agents, "tools", settings);
            agents.create(
                    ApiAgentTaskAccessTest.agent("continuation-fixture", List.copyOf(TOOLS), 0),
                    "fixture");
            var registry =
                    new ToolRegistry(
                            settings,
                            super.base.store,
                            mock(org.streamagent.domain.context.KnowledgeService.class),
                            mock(org.streamagent.domain.context.MemoryService.class),
                            JSON);
            if (pinned) {
                var helper = new ResourceSnapshotsTest();
                helper.temporary = directory;
                cache = helper.cache();
                baseSha = cache.before();
                head = cache.after();
                var snapshots = helper.service(this, helper.env(cache));
                contexts =
                        (ContextResources) ReflectionTestUtils.getField(tasks, "contextResources");
                new ResourceTools(registry, snapshots, JSON);
                doAnswer(
                                invocation -> {
                                    var owner = (ApiAccess.Principal) invocation.getArgument(0);
                                    String id = invocation.getArgument(1);
                                    var snapshot = (JsonNode) invocation.getArgument(2);
                                    var left =
                                            helper.ref(
                                                    snapshots.create(
                                                            owner,
                                                            id + ":left",
                                                            new org.streamagent.domain.resources
                                                                    .ResourceSnapshots.Request(
                                                                    "code",
                                                                    snapshot.path("base_sha")
                                                                            .asText(),
                                                                    List.of())));
                                    var right =
                                            helper.ref(
                                                    snapshots.create(
                                                            owner,
                                                            id + ":right",
                                                            new org.streamagent.domain.resources
                                                                    .ResourceSnapshots.Request(
                                                                    "code",
                                                                    snapshot.path("head_sha")
                                                                            .asText(),
                                                                    List.of())));
                                    var refs = List.of(left, right);
                                    var comparison =
                                            new LinkedHashMap<>(
                                                    snapshots.comparison(owner, left, right));
                                    comparison.remove("text");
                                    writeEvidence(id, refs, comparison);
                                    return refs;
                                })
                        .when(evidence)
                        .prepare(any(), anyString(), any());
            } else {
                cache = null;
                baseSha = BASE;
                head = HEAD;
                contexts = ContextResourcesTest.resources(this);
                new ResourceTools(
                        registry,
                        mock(org.streamagent.domain.resources.ResourceSnapshots.class),
                        JSON);
                doAnswer(
                                invocation -> {
                                    var owner = (ApiAccess.Principal) invocation.getArgument(0);
                                    String id = invocation.getArgument(1);
                                    var ref =
                                            ContextResourcesTest.ref(
                                                    contexts.upload(
                                                            owner,
                                                            id,
                                                            new ContextResources.Upload(
                                                                    "review",
                                                                    "text/plain",
                                                                    "Pinned inline fixture")));
                                    var refs = List.of(ref);
                                    writeEvidence(id, refs, Map.of());
                                    return refs;
                                })
                        .when(evidence)
                        .prepare(any(), anyString(), any());
            }

            var security = ReflectionTestUtils.getField(super.base.store, "security");
            ReflectionTestUtils.setField(registry, "apiAccess", access);
            ReflectionTestUtils.setField(registry, "security", security);
            var telemetry =
                    new ExecutionTelemetry(
                            io.micrometer.tracing.Tracer.NOOP,
                            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
            var engine =
                    new ToolEngine(
                            new ToolLedger(super.base.db, super.base.store),
                            super.base.store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    super.base.db,
                                    super.base.store,
                                    new ToolConcurrencySettings(),
                                    telemetry));
            ReflectionTestUtils.setField(engine, "registry", registry);
            ReflectionTestUtils.setField(engine, "security", security);
            bridge = new WorkerEngineTools(registry, engine, super.base.store);

            var inputSchema =
                    access.definition("fixture.review", "1", true).capability().inputSchema();
            var resultSchema =
                    JSON.readTree(
                            """
                            {"type":"object","additionalProperties":false,
                             "required":["decision","summary","evidence","next_steps","review_verdict",
                                         "review_reason","reviewed_head","blocking_findings"],
                             "properties":{
                               "decision":{"type":"string","enum":["RECOMMENDATION"]},
                               "summary":{"type":"string"},"review_reason":{"type":"string"},
                               "reviewed_head":{"type":"string"},"evidence":{"type":"array"},
                               "next_steps":{"type":"array"},"blocking_findings":{"type":"array"},
                               "review_verdict":{"type":"string","enum":["INCONCLUSIVE","PASS","NEEDS_CHANGES"]}}}
                            """);
            var contracts =
                    registry.snapshot().values().stream()
                            .map(
                                    d ->
                                            new AgentTaskPolicy.ToolContract(
                                                    d.name(),
                                                    d.version(),
                                                    d.parameters(),
                                                    d.resultValidator().definition()))
                            .toList();
            access.registerAgentTask(
                    new ApiAccess.Capability(
                            CAPABILITY,
                            "1",
                            "continuation-fixture",
                            inputSchema,
                            resultSchema,
                            120),
                    new AgentTaskPolicy(contracts),
                    "fixture");
            var client = access.client("alpha");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            Set.of(CAPABILITY + "@1", "fixture.review@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            reviews.configure(
                    caller,
                    REPO,
                    new ReviewStore.Repository(
                            CAPABILITY, "1", "a".repeat(64), "advice_only", true));

            var problems = new ReviewProblems(reviews);
            var timers =
                    new WorkWakeups(
                            work,
                            super.base.db,
                            super.base.store,
                            access,
                            (org.streamagent.domain.security.TenantGovernance)
                                    ReflectionTestUtils.getField(tasks, "governance"));
            followups = new ReviewFollowups(reviews, work, timers, source, 3600, problems);
            ReflectionTestUtils.setField(business, "collector", source);
            ReflectionTestUtils.setField(business, "resources", contexts);
            ReflectionTestUtils.setField(business, "followups", followups);
            live =
                    JSON.createObjectNode()
                            .put("number", NUMBER)
                            .put("state", "open")
                            .put("draft", false)
                            .put("merged", false);
            live.putObject("head").put("sha", head);
            live.putObject("base").put("sha", baseSha).putObject("repo").put("full_name", REPO);
            when(github.get("/repos/" + REPO + "/pulls/" + NUMBER))
                    .thenAnswer(
                            invocation -> {
                                var result = live.deepCopy();
                                afterLiveRead.run();
                                return result;
                            });
            doAnswer(invocation -> fresh.deepCopy()).when(source).snapshot(REPO, NUMBER, "PR");
            doAnswer(invocation -> List.of(fresh.deepCopy())).when(source).collect(REPO);

            Path keyFile = Files.createTempFile(directory, "work-fixture-", ".key");
            Files.writeString(keyFile, credential.apiKey());
            nativeReview =
                    new ReviewNativeExecution(
                            reviews, business, null, guard, keyFile.toString(), keyFile.toString());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("native", nativeReview);
            ReflectionTestUtils.setField(
                    reviews, "nativeExecution", beans.getBeanProvider(ReviewNativeExecution.class));
            var machine =
                    new ReviewBusinessController(
                            reviews,
                            business,
                            null,
                            null,
                            access,
                            new ApiTransport(false),
                            database,
                            followups,
                            null,
                            null,
                            null,
                            new ReviewControls(reviews, work, source),
                            null,
                            null);
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.work-items-enabled=true",
                            "agent.api.review-business-enabled=true",
                            "agent.local-execution.enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.register(ReviewPreparationResumeTest.HttpConfiguration.class);
            context.registerBean(ReviewNativeExecution.class, () -> nativeReview);
            context.registerBean(ReviewBusinessController.class, () -> machine);
            context.registerBean(ApiProblems.class);
            context.refresh();
            http = WebTestClient.bindToApplicationContext(context).build();
        }

        void writeEvidence(
                String id, List<ContextResources.Ref> refs, Map<String, Object> comparison) {
            super.base.db.update(
                    "INSERT INTO agent_review_evidence VALUES(?,?,?,?)",
                    id,
                    access.encode(refs),
                    access.encode(comparison),
                    reviews.now());
        }

        ObjectNode snapshot(String atHead, boolean complete, boolean pending) {
            var s =
                    JSON.createObjectNode()
                            .put("repository", REPO)
                            .put("number", NUMBER)
                            .put("kind", "PR")
                            .put("title", "Offline fixture")
                            .put("body", "Original")
                            .put("head_sha", atHead)
                            .put("base_sha", baseSha)
                            .put("state", "open")
                            .put("draft", false)
                            .put("merged", false)
                            .put("complete_diff", complete);
            s.putArray("files")
                    .addObject()
                    .put("filename", "sample.txt")
                    .put("additions", 1)
                    .put("deletions", 1)
                    .put("patch", "@@ -1 +1 @@\n-first version\n+second version");
            var ci =
                    s.putObject("ci")
                            .put("complete", true)
                            .put("pending", pending)
                            .put("passed", !pending);
            ci.putArray("failed_checks");
            ci.putArray("details");
            return s;
        }

        String admit(ObjectNode evidence) {
            fresh = evidence.deepCopy();
            return (String) reviews.admit(caller, evidence, null, null).get("event_id");
        }

        DurableStore.Run claim(String event) {
            return Objects.requireNonNull(
                    super.base.store.claim(
                            run(dispatchReview(event)), "continuation-fixture", 60000));
        }

        void finish(String event, DurableStore.Run run, String verdict, String head) {
            var result =
                    JSON.createObjectNode()
                            .put("decision", "RECOMMENDATION")
                            .put("summary", "Fixture review")
                            .put("review_verdict", verdict)
                            .put("review_reason", "Structured fixture outcome")
                            .put("reviewed_head", head);
            for (String field : List.of("evidence", "next_steps", "blocking_findings"))
                result.putArray(field);
            super.base.store.complete(run, result.toString());
            assertEquals("DONE", business.advance(caller, event).get("state"));
        }

        String done(boolean complete, boolean pending, String verdict) {
            String event = admit(snapshot(head, complete, pending));
            finish(event, claim(event), verdict, head);
            return event;
        }

        JsonNode tools(DurableStore.Run run, String event, Runnable betweenReads) throws Exception {
            var expected =
                    JSON.readTree(
                            super.base.db.queryForObject(
                                    "SELECT comparison_json FROM agent_review_evidence WHERE"
                                            + " event_id=?",
                                    String.class,
                                    event));
            var execution =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                            () -> {});
            try (var calls = bridge.open(run, TOOLS, execution)) {
                var next = new AtomicReference<EngineEvent.ToolRequested>();
                calls.events().subscribe(e -> next.set((EngineEvent.ToolRequested) e));
                var left =
                        call(
                                calls,
                                next,
                                "left",
                                "resource_read",
                                Map.of(
                                        "resource_id",
                                        expected.path("base_resource_id").asText(),
                                        "path",
                                        "sample.txt",
                                        "start_line",
                                        1));
                assertTrue(left.path("ok").asBoolean(), left.toString());
                betweenReads.run();
                var right =
                        call(
                                calls,
                                next,
                                "right",
                                "resource_read",
                                Map.of(
                                        "resource_id",
                                        expected.path("resource_id").asText(),
                                        "path",
                                        "sample.txt",
                                        "start_line",
                                        1));
                var diff =
                        call(
                                calls,
                                next,
                                "diff",
                                "resource_diff",
                                Map.of(
                                        "base_resource_id",
                                        expected.path("base_resource_id").asText(),
                                        "resource_id",
                                        expected.path("resource_id").asText(),
                                        "path",
                                        "",
                                        "offset",
                                        0));
                assertEquals(right.path("ok"), diff.path("ok"));
                return diff;
            }
        }

        private JsonNode call(
                EngineToolCalls calls,
                AtomicReference<EngineEvent.ToolRequested> next,
                String id,
                String name,
                Map<String, Object> args)
                throws Exception {
            var future = calls.request(id, name, JSON.writeValueAsString(args));
            calls.execute(next.get());
            return JSON.readTree(future.join());
        }

        Map<String, Object> row(String id) {
            return super.base.db.queryForMap(
                    "SELECT * FROM agent_review_event WHERE event_id=?", id);
        }

        JsonNode continuation(String id) {
            return JSON.valueToTree(reviews.view(caller, id).get("read_only_status"));
        }

        JsonNode request(String id, String key, String targetHead, boolean ready, String base) {
            return JSON.valueToTree(
                    nativeReview.continueInconclusive(
                            authenticate(), id, key, REASON, targetHead, ready, base));
        }

        ApiAccess.Principal authenticate() {
            return access.authenticate(credential.apiKey(), "work:read");
        }

        JsonNode request(String id, String key, boolean ready) {
            return request(id, key, head, ready, ready ? baseSha : null);
        }

        String child(JsonNode response) {
            return response.path("continuation").path("target_event_id").asText();
        }

        void setScopes() {
            scopes.removeIf(scope -> scope.startsWith("reviews:"));
            super.base.db.update(
                    "UPDATE agent_api_key SET scopes_json=? WHERE key_id=?",
                    access.encode(scopes),
                    caller.keyId());
            super.base.db.update(
                    "UPDATE agent_api_client SET scopes_json=? WHERE client_id=?",
                    access.encode(scopes),
                    caller.clientId());
        }

        WebTestClient.ResponseSpec post(
                String id, String key, String raw, Object proof, String base) {
            var body = new LinkedHashMap<String, Object>();
            body.put("reason", REASON);
            body.put("expected_head", head);
            body.put("source_ready", proof);
            if (base != null) body.put("expected_base", base);
            return http.post()
                    .uri("https://console.fixture/api/v1/reviews/" + id + "/native-continue")
                    .header("Idempotency-Key", key)
                    .header("X-API-Key", raw)
                    .bodyValue(body)
                    .exchange();
        }

        void age(String event) {
            super.base.db.update(
                    "UPDATE agent_review_event SET updated_at=? WHERE event_id=?",
                    reviews.now() - TimeUnit.HOURS.toMillis(1),
                    event);
        }

        @Override
        public void close() {
            context.close();
            database.close();
            super.close();
        }
    }

    @Test
    void realToolEnginePersistsUnreadableHeadThenASeparateTaskReadsFullDiff() throws Exception {
        try (var f = new Fixture(temp, true)) {
            String parent = f.admit(f.snapshot(f.head, true, false));
            var run = f.claim(parent);
            Path objects = f.cache.path().resolve("objects");
            Path commit = objects.resolve(f.head.substring(0, 2)).resolve(f.head.substring(2));
            assertTrue(Files.isRegularFile(commit));
            Path hidden = temp.resolve("unreadable-head");
            var failed =
                    f.tools(
                            run,
                            parent,
                            () -> {
                                try {
                                    Files.move(commit, hidden);
                                } catch (java.io.IOException e) {
                                    throw new java.io.UncheckedIOException(e);
                                }
                            });
            assertFalse(failed.path("ok").asBoolean());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND"
                                    + " status='FAILED' AND error_code='tool_execution_failed'",
                            Integer.class,
                            run.id()));
            f.finish(parent, run, "INCONCLUSIVE", "");
            assertEquals(
                    "CODE_RESOURCE_BLOCKED",
                    f.continuation(parent).path("continuation").path("cause").asText());
            var before = f.row(parent);
            expect(
                    "REVIEW_CONTINUATION_SOURCE_PROOF_REQUIRED",
                    () -> f.request(parent, "unready", false));
            assertEquals(1, f.count("agent_api_task"));
            Files.move(hidden, commit);
            var response = f.request(parent, "repair", true);
            String child = f.child(response);
            assertNotEquals(parent, child);
            var next =
                    f.base.store.claim(
                            f.run(response.path("event").path("task_id").asText()),
                            "source-recovered",
                            60000);
            var full = f.tools(next, child, () -> {});
            assertTrue(full.path("ok").asBoolean(), full.toString());
            assertTrue(full.path("value").path("text").asText().contains("+second version"));
            assertFalse(full.path("value").path("has_more").asBoolean());
            f.finish(child, next, "PASS", f.head);
            assertEquals(
                    "PASS",
                    JSON.readTree((String) f.row(child).get("result_json"))
                            .path("review_verdict")
                            .asText());
            assertEquals(before, f.row(parent));
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_review_execution"));
        }
    }

    @Test
    void exactNativeKeyAcceptsWithNoReviewScopesAndReplayDoesNotTouchSource() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            var original = f.row(parent);
            f.setScopes();
            String child =
                    JSON.readTree(
                                    f.post(parent, "accepted", f.credential.apiKey(), true, BASE)
                                            .expectStatus()
                                            .isOk()
                                            .expectBody()
                                            .returnResult()
                                            .getResponseBody())
                            .path("continuation")
                            .path("target_event_id")
                            .asText();
            assertEquals(original, f.row(parent));
            assertEquals(original.get("policy_hash"), f.row(child).get("policy_hash"));
            var lineage =
                    JSON.readTree((String) f.row(child).get("snapshot_json"))
                            .path("review_continuation");
            assertEquals(parent, lineage.path("parent_event_id").asText());
            assertEquals(parent, lineage.path("root_event_id").asText());
            assertEquals(1, lineage.path("same_head_attempt").asInt());
            assertEquals(1, f.count("agent_review_command"));
            clearInvocations(f.github, f.source, f.evidence);
            f.post(parent, "accepted", f.credential.apiKey(), true, BASE)
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.continuation.target_event_id")
                    .isEqualTo(child);
            verifyNoInteractions(f.github, f.source, f.evidence);
            f.post(parent, "accepted", f.credential.apiKey(), false, null)
                    .expectStatus()
                    .isEqualTo(409)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("IDEMPOTENCY_CONFLICT");
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void identityWrongScopeAndRevocationAreDeniedBeforeAnySourceAccess() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            f.setScopes();
            var other =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(f.scopes, f.reviews.now() + 3600000),
                            "fixture");
            f.post(parent, "wrong", other.apiKey(), true, BASE).expectStatus().isForbidden();
            f.scopes.remove("context:write");
            f.setScopes();
            f.post(parent, "scope", f.credential.apiKey(), true, BASE).expectStatus().isForbidden();
            f.scopes.add("context:write");
            f.setScopes();
            f.base.db.update(
                    "UPDATE agent_api_key SET revoked=TRUE WHERE key_id=?", f.caller.keyId());
            f.post(parent, "revoked", f.credential.apiKey(), true, BASE)
                    .expectStatus()
                    .isUnauthorized();
            verifyNoInteractions(f.github);
            assertEquals(0, f.count("agent_review_command"));
        }
    }

    @Test
    void grantIsRecheckedAfterSourceReadAndBeforeJournal() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            f.afterLiveRead =
                    () ->
                            f.base.db.update(
                                    "UPDATE agent_api_client SET grants_json=? WHERE client_id=?",
                                    f.access.encode(Set.of("fixture.review@1")),
                                    f.caller.clientId());
            f.post(parent, "grant", f.credential.apiKey(), true, BASE).expectStatus().isForbidden();
            assertEquals(0, f.count("agent_review_command"));
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void unchangedScanDeduplicatesAnIncompleteReviewAndTheAcceptedChild() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            for (int n = 0; n < 3; n++) {
                var scanned = f.business.collect(f.caller, REPO).getFirst();
                assertEquals(parent, scanned.get("event_id"));
                assertEquals(
                        "ACTION_REQUIRED",
                        f.continuation(parent).path("continuation").path("status").asText());
            }
            assertEquals(1, f.count("agent_api_task"));
            String child = f.child(f.request(parent, "only-attempt", true));
            for (int n = 0; n < 3; n++)
                assertEquals(child, f.business.collect(f.caller, REPO).getFirst().get("event_id"));
            assertEquals(2, f.count("agent_review_event"));
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void listCanFindCurrentContinuationBeforeTheLimitWithoutShowingOldOrHealthyTasks()
            throws Exception {
        try (var f = new Fixture(temp, false)) {
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR "
                            + "'org.streamagent.UnifiedReviewJsonFunctions.extract'");
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR "
                            + "'org.streamagent.UnifiedReviewJsonFunctions.unquote'");
            String waiting = f.done(false, false, "INCONCLUSIVE");
            String healthy = f.admit(f.snapshot(HEAD, true, false).put("number", NUMBER + 1));
            f.finish(healthy, f.claim(healthy), "PASS", HEAD);
            String path =
                    "https://console.fixture/api/v1/reviews?repository="
                            + REPO
                            + "&continuation=OPEN&limit=1";
            f.http.get()
                    .uri(path)
                    .header("X-API-Key", f.credential.apiKey())
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$[0].event_id")
                    .isEqualTo(waiting)
                    .jsonPath("$[0].read_only_status.continuation.status")
                    .isEqualTo("ACTION_REQUIRED");
            f.request(waiting, "accept-and-hide-old", true);
            f.http.get()
                    .uri(path)
                    .header("X-API-Key", f.credential.apiKey())
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .json("[]");
        }
    }

    @Test
    void cooldownUnchangedEvidenceAndSameHeadExhaustionRemainActionable() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String root = f.done(false, false, "INCONCLUSIVE");
            var first = f.request(root, "first", true);
            String child = f.child(first);
            var run =
                    f.base.store.claim(
                            f.run(first.path("event").path("task_id").asText()), "first", 60000);
            f.finish(child, run, "INCONCLUSIVE", HEAD);
            expect("REVIEW_CONTINUATION_COOLDOWN", () -> f.request(child, "cooldown", true));
            assertEquals(
                    "COOLDOWN", f.continuation(child).path("continuation").path("status").asText());
            f.age(child);
            expect(
                    "REVIEW_CONTINUATION_EVIDENCE_UNCHANGED",
                    () -> f.request(child, "unchanged", true));
            f.fresh.put("body", "New relevant evidence");
            var second = f.request(child, "second", true);
            String latest = f.child(second);
            var later =
                    f.base.store.claim(
                            f.run(second.path("event").path("task_id").asText()), "second", 60000);
            f.finish(latest, later, "INCONCLUSIVE", HEAD);
            f.age(latest);
            expect("REVIEW_CONTINUATION_EXHAUSTED", () -> f.request(latest, "exhausted", true));
            var todo = f.continuation(latest).path("continuation");
            assertEquals("EXHAUSTED", todo.path("status").asText());
            assertEquals("REVIEW_MANUALLY", todo.path("action").asText());
            assertEquals(3, f.count("agent_api_task"));
        }
    }

    @Test
    void codeFailureTakesPriorityOverPendingCiAndPreventsReuse() throws Exception {
        try (var f = new Fixture(temp, false)) {
            var pending = f.snapshot(HEAD, true, true);
            String parent = f.admit(pending);
            var run = f.claim(parent);
            f.base.db.update(
                    "INSERT INTO agent_tool_call(call_id,run_id,session_id,execution_epoch,"
                        + "ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,error_code,created_at)"
                        + " VALUES(?,?,?,?,1,'fixture','resource_read',"
                        + "'a','b',0,'FAILED','{}','tool_execution_failed',1)",
                    UUID.randomUUID().toString(),
                    run.id(),
                    run.sessionId(),
                    run.epoch());
            f.finish(parent, run, "INCONCLUSIVE", HEAD);
            assertEquals(0, f.count("agent_review_followup"));
            f.fresh.set("ci", f.snapshot(HEAD, true, false).path("ci"));
            assertFalse(f.followups.observe(f.caller, f.fresh));
            expect(
                    "REVIEW_CONTINUATION_SOURCE_PROOF_REQUIRED",
                    () -> f.request(parent, "no-proof", false));
            assertEquals(
                    "CODE_RESOURCE_BLOCKED",
                    f.continuation(parent).path("continuation").path("cause").asText());
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void healthyCiReuseAndPassDedupPreserveTheOriginalTask() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(true, false, "PASS");
            f.fresh
                    .putObject("ci")
                    .put("complete", true)
                    .put("pending", false)
                    .put("passed", false);
            assertTrue(f.followups.observe(f.caller, f.fresh));
            assertEquals(parent, f.business.collect(f.caller, REPO).getFirst().get("event_id"));
            assertTrue(f.continuation(parent).path("continuation").isEmpty());
            expect("REVIEW_NOT_COMPLETED_INCONCLUSIVE", () -> f.request(parent, "pass", true));
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void ciOnlyRefreshKeepsTheOriginalVerdictAndRequiresNewValidatedAnalysis() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(true, true, "INCONCLUSIVE");
            var original = f.row(parent);
            assertEquals(
                    "CI_EVIDENCE_PENDING",
                    f.continuation(parent).path("continuation").path("cause").asText());
            assertEquals(1, f.count("agent_work_wakeup"));
            expect(
                    "REVIEW_CONTINUATION_EVIDENCE_UNCHANGED",
                    () -> f.request(parent, "unchanged-ci", false));
            f.fresh.set("ci", f.snapshot(HEAD, true, false).path("ci"));
            assertTrue(f.followups.observe(f.caller, f.fresh));
            assertEquals(original, f.row(parent));
            assertEquals(1, f.count("agent_api_task"));
            var response = f.request(parent, "ci-improved", false);
            var child = f.child(response);
            assertNotEquals(parent, child);
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(original, f.row(parent));
            assertNull(f.row(child).get("result_json"));
        }
    }

    @Test
    void pinnedPassWithUndeliveredDiffCannotBeReusedForCi() throws Exception {
        try (var f = new Fixture(temp, true)) {
            String parent = f.done(true, true, "PASS");
            assertEquals(0, f.count("agent_work_wakeup"));
            f.fresh.set("ci", f.snapshot(f.head, true, false).path("ci"));
            assertFalse(f.followups.observe(f.caller, f.fresh));
            assertEquals(parent, f.business.collect(f.caller, REPO).getFirst().get("event_id"));
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void concurrentRetriesWithTheSameCommandCanAcceptOnlyOneTask() throws Exception {
        try (var f = new Fixture(temp, false);
                var pool = Executors.newFixedThreadPool(2)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            var barrier = new CyclicBarrier(2);
            var liveReads = new AtomicInteger();
            f.afterLiveRead =
                    () -> {
                        if (liveReads.incrementAndGet() > 2) return;
                        try {
                            barrier.await(8, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    };
            var first = pool.submit(() -> f.request(parent, "concurrent", true));
            var second = pool.submit(() -> f.request(parent, "concurrent", true));
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertEquals(f.child(a), f.child(b));
            assertEquals(a.path("continuation"), b.path("continuation"));
            assertEquals(1, f.count("agent_review_command"));
            assertEquals(2, f.count("agent_review_execution"));
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void originalContextAssociationAndProofTypeAreCheckedBeforeDispatch() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            f.post(parent, "bad-proof", f.credential.apiKey(), "true", BASE)
                    .expectStatus()
                    .isBadRequest()
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("REVIEW_INVALID_SOURCE_PROOF");
            f.base.db.update(
                    "DELETE FROM agent_api_task_context WHERE task_id=?",
                    f.row(parent).get("task_id"));
            expect(
                    "REVIEW_CONTINUATION_CONTEXT_UNPROVEN",
                    () -> f.request(parent, "context", true));
            verifyNoInteractions(f.github);
            assertEquals(0, f.count("agent_review_command"));
        }
    }

    @Test
    void draftHeadMismatchAndPublishedHeadAreBlockedBeforeAdmission() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            f.live.put("draft", true);
            expect("REVIEW_SOURCE_DRAFT", () -> f.request(parent, "draft", true));
            f.live.put("draft", false);
            expect(
                    "REVIEW_EXPECTED_HEAD_MISMATCH",
                    () -> f.request(parent, "moved", NEW, true, BASE));
            f.base.db.update(
                    "INSERT INTO agent_review_delivery(delivery_id,scope_key,repository,"
                        + "item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                        + " VALUES(?,?,?,?,?,?,'COMMENT','fixture',1,'PUBLISHED',1)",
                    UUID.randomUUID().toString(),
                    ReviewStore.scope(f.caller),
                    REPO,
                    NUMBER,
                    parent,
                    HEAD);
            expect("REVIEW_HEAD_ALREADY_PUBLISHED", () -> f.request(parent, "published", true));
            assertEquals(0, f.count("agent_review_command"));
        }
    }

    @Test
    void draftAfterCommitRetainsTheReceiptAndLeavesTheChildHeldWithoutATask() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            f.afterLiveRead = () -> f.live.put("draft", true);
            var accepted = f.request(parent, "draft-race", true);
            String child = f.child(accepted);
            assertEquals("PREPARATION_HELD", f.row(child).get("state"));
            assertEquals(
                    "REVIEW_SOURCE_DRAFT",
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            String.class,
                            child));
            assertEquals(1, f.count("agent_review_command"));
            assertEquals(1, f.count("agent_api_task"));
            clearInvocations(f.github);
            assertEquals(child, f.child(f.request(parent, "draft-race", true)));
            verifyNoInteractions(f.github);
        }
    }

    @Test
    void changedHeadCollectsFreshAndAnAlreadyAdmittedHeadGivesSkipProof() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            var original = f.row(parent);
            f.live.withObject("/head").put("sha", NEW);
            f.fresh = f.snapshot(NEW, true, false).put("body", "Fresh head evidence");
            var changed = f.request(parent, "changed", NEW, true, BASE);
            String child = f.child(changed);
            assertEquals("CHANGED_HEAD", changed.path("continuation").path("mode").asText());
            assertEquals(NEW, f.row(child).get("head_sha"));
            assertEquals(
                    "Fresh head evidence",
                    JSON.readTree((String) f.row(child).get("snapshot_json"))
                            .path("body")
                            .asText());
            assertEquals(original, f.row(parent));
            clearInvocations(f.source);
            var skipped = f.request(parent, "skip", NEW, true, BASE);
            assertEquals(
                    "HEAD_ALREADY_ADMITTED", skipped.path("continuation").path("mode").asText());
            assertEquals(child, f.child(skipped));
            verify(f.source, never()).snapshot(anyString(), anyLong(), anyString());
            assertEquals(2, f.count("agent_api_task"));
        }
    }

    @Test
    void unknownWriteStopsAdmissionAndALateErrorLeavesAReadOnlyReceipt() throws Exception {
        try (var f = new Fixture(temp, false)) {
            String parent = f.done(false, false, "INCONCLUSIVE");
            String delivery = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO agent_review_delivery(delivery_id,scope_key,repository,"
                        + "item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                        + " VALUES(?,?,?,?,?,?,'COMMENT','fixture',1,'UNKNOWN',1)",
                    delivery,
                    ReviewStore.scope(f.caller),
                    REPO,
                    NUMBER,
                    parent,
                    HEAD);
            expect(
                    "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                    () -> f.request(parent, "unknown", true));
            f.base.db.update("DELETE FROM agent_review_delivery WHERE delivery_id=?", delivery);
            doAnswer(
                            invocation -> {
                                assertEquals(1, f.count("agent_review_command"));
                                throw new ApiProblem(409, "FIXTURE_ADVANCE_INTERRUPTED");
                            })
                    .when(f.evidence)
                    .prepare(any(), anyString(), any());
            expect("FIXTURE_ADVANCE_INTERRUPTED", () -> f.request(parent, "ambiguous", true));
            var hash = ApiAccess.hash("review-control:" + ACTION + ":ambiguous");
            String child =
                    JSON.readTree(
                                    f.base.db.queryForObject(
                                            "SELECT receipt_json FROM agent_review_command WHERE"
                                                    + " scope_key=? AND key_hash=?",
                                            String.class,
                                            ReviewStore.scope(f.caller),
                                            hash))
                            .path("target_event_id")
                            .asText();
            assertNotEquals(parent, child);
            clearInvocations(f.github, f.evidence);
            assertEquals(child, f.child(f.request(parent, "ambiguous", true)));
            verifyNoInteractions(f.github, f.evidence);
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    private static void expect(String code, org.junit.jupiter.api.function.Executable operation) {
        assertEquals(code, assertThrows(ApiProblem.class, operation).code);
    }
}
