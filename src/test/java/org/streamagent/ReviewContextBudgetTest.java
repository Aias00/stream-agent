package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.*;
import org.streamagent.domain.execution.RecoveryDecisions;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.resources.ResourceSnapshots;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.resources.GitResourceProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Synthetic immutable review inputs and existing local Git/H2 fixtures; no live credentials/model.
 */
class ReviewContextBudgetTest {
    @TempDir Path temporary;
    static final int LIMIT = 64000;

    static ContextService context(
            ApiPlatformTest.Fixture f,
            ContextResources resources,
            SimpleMeterRegistry meters,
            int limit) {
        var result =
                new ContextService(
                        new KnowledgeService(f.base.db, f.base.store, ApiPlatformTest.JSON),
                        new MemoryService(
                                f.base.db,
                                f.base.store,
                                new org.streamagent.bootstrap.deployment.DeploymentSettings("all")),
                        f.base.store,
                        f.base.db,
                        new ExecutionTelemetry(Tracer.NOOP, meters),
                        false,
                        false,
                        limit,
                        ApiPlatformTest.JSON);
        ReflectionTestUtils.setField(
                result, "security", ReflectionTestUtils.getField(f.base.store, "security"));
        ReflectionTestUtils.setField(result, "contextResources", resources);
        ReflectionTestUtils.setField(result, "modelMode", "compatible");
        return result;
    }

    static ContextResources.Attachment attachment(ContextResources.Ref ref, String body) {
        return new ContextResources.Attachment(
                ref,
                "Review evidence apache/shenyu#8453",
                "text/plain",
                body,
                TextTerms.characters(body),
                body.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    void exact8453MetadataReproducesNestedSerializationOverflowWithoutRaising64000()
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new GenericAdmissionTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            var context = context(f, resources, meters, LIMIT);
            var original = f.access.definition("fixture.review", "1", true);
            var agent =
                    PublishedProtocolInstructionsTest.prompt(
                            original.agent(), "s".repeat(3772), LIMIT);
            var definition =
                    new ApiAccess.Definition(
                            original.capability(),
                            agent,
                            original.schemaHash(),
                            null,
                            null,
                            original.agentTaskPolicy(),
                            "i".repeat(1629));
            String task = f.dispatchReview(f.event(8453));
            // Synthetic frozen metadata, never a mutation of the real failed Task/Run.
            f.base.db.update(
                    "UPDATE agent_api_task SET definition_json=? WHERE task_id=?",
                    ApiPlatformTest.JSON.writeValueAsString(definition),
                    task);
            String seed =
                    ApiPlatformTest.JSON
                            .createObjectNode()
                            .put("body", "quoted \\\" line\n".repeat(2200))
                            .toString();
            assertTrue(seed.length() < 59340);
            String body = seed + " ".repeat(59340 - seed.length());
            assertEquals(59340, body.length());
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "synthetic-8453", ContextResourcesTest.text(body)));
            f.tx.execute(
                    s -> {
                        resources.bindTask(f.caller, task, List.of(ref));
                        return null;
                    });
            var run = f.base.store.claim(f.run(task), "budget-fixture", 60000);
            assertNotNull(run);
            List<ContextResources.Attachment> attachments = resources.forRun(run);
            String wrapper = ContextBudget.referenceMaterial(ApiPlatformTest.JSON, attachments);
            assertTrue(TextTerms.characters(wrapper) > 59340);
            int measured =
                    context.taskInputCharacters(
                            definition,
                            f.access.identity(
                                    f.caller.clientId(),
                                    System.currentTimeMillis() + 60000,
                                    definition),
                            run.text(),
                            attachments);
            assertTrue(
                    measured > LIMIT,
                    "59340 body +3772 prompt +1629 protocol + escaping/envelope/identity/query must"
                            + " exceed 64000");
            try (var ignored = f.agents.openForSession(run.sessionId())) {
                assertEquals(3772, AgentConfiguration.current().systemPrompt().length());
                assertEquals(1629, ExecutionSelection.current().protocolInstructions().length());
                assertThrows(
                        ContextBudget.Exceeded.class, () -> context.prepare(run, run.text(), ""));
            }
            assertEquals(0, f.count("agent_run_context"));
            assertEquals(0, f.count("agent_model_usage"));
            var decoded = ApiPlatformTest.JSON.readTree(wrapper.substring(wrapper.indexOf('{')));
            assertEquals(body, decoded.path("context_resources").get(0).path("text").asText());
        } finally {
            meters.close();
        }
    }

    class F extends GenericAdmissionTest.Fixture {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ContextResources resources = ContextResourcesTest.resources(this);
        final ContextService context = context(this, resources, meters, LIMIT);
        final ResourceSnapshots snapshots;
        final ReviewEvidence realEvidence;
        final ResourceSnapshotsTest git = new ResourceSnapshotsTest();
        final ResourceSnapshotsTest.Cache cache;
        final ApiAccess.Definition definition;

        F(int limit) throws Exception {
            git.temporary = temporary;
            cache = git.cache();
            var names =
                    List.of(
                            "lookup_public",
                            "resource_list",
                            "resource_read",
                            "resource_search",
                            "resource_diff");
            var tools = new ToolSettings(true, false, names, 32, 32, 3000000, 16000, LIMIT, "");
            ReflectionTestUtils.setField(access, "toolSettings", tools);
            ReflectionTestUtils.setField(agents, "tools", tools);
            agents.create(
                    new AgentConfiguration.Configuration(
                            "budget-review",
                            0,
                            "Budget review",
                            "s".repeat(3772),
                            true,
                            limit,
                            0,
                            1,
                            64000,
                            2048,
                            64000,
                            names,
                            32,
                            0,
                            0),
                    "fixture");
            var policy =
                    ApiPlatformTest.JSON.readValue(
                            Path.of("examples/repo-triage/tool-policy-v10.json").toFile(),
                            AgentTaskPolicy.class);
            var old = access.definition("fixture.review", "1", true).capability();
            definition =
                    access.registerAgentTask(
                            new ApiAccess.Capability(
                                    "fixture.budget",
                                    "1",
                                    "budget-review",
                                    old.inputSchema(),
                                    old.resultSchema(),
                                    120),
                            policy,
                            "fixture");
            var client = access.client(caller.clientId());
            var grants = new HashSet<>(client.grants());
            grants.add("fixture.budget@1");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            grants,
                            client.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            reviews.configure(
                    caller,
                    GenericAdmissionTest.REPO,
                    new ReviewStore.Repository(
                            "fixture.budget", "1", "a".repeat(64), "advice_only", true, "code"));
            snapshots =
                    new ResourceSnapshots(
                            resources,
                            access,
                            base.db,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            git.env(cache),
                            List.of(new GitResourceProvider()),
                            List.of(new ReviewDiscussionVirtualDiffProvider(base.db, access)));
            var beans = new StaticListableBeanFactory();
            beans.addBean("snapshots", snapshots);
            ReflectionTestUtils.setField(
                    resources,
                    "versionedResources",
                    beans.getBeanProvider(ResourceSnapshots.class));
            realEvidence = new ReviewEvidence(reviews, resources, snapshots);
            ReflectionTestUtils.setField(realEvidence, "contextService", context);
            when(evidence.prepare(any(), anyString(), any()))
                    .thenAnswer(
                            i ->
                                    realEvidence.prepare(
                                            i.getArgument(0), i.getArgument(1), i.getArgument(2)));
            base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.extract'");
            base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.unquote'");
        }

        ObjectNode snapshot(long number, String discussion) {
            var value =
                    ApiPlatformTest.JSON
                            .createObjectNode()
                            .put("repository", GenericAdmissionTest.REPO)
                            .put("number", number)
                            .put("kind", "PR")
                            .put("title", "synthetic budget evidence")
                            .put("state", "open")
                            .put("head_sha", cache.after())
                            .put("base_sha", cache.before())
                            .put("complete_diff", true)
                            .put("body", discussion);
            value.putArray("files")
                    .addObject()
                    .put("filename", "sample.txt")
                    .put("additions", 2)
                    .put("deletions", 2)
                    .put(
                            "patch",
                            "@@ -1,2 +1,2 @@\n"
                                    + "-first version\n"
                                    + "-needle before\n"
                                    + "+second version\n"
                                    + "+needle after");
            return value;
        }

        String admit(ObjectNode snapshot) {
            return (String) reviews.admit(caller, snapshot, null, null).get("event_id");
        }

        JsonNode frozen(String event) throws Exception {
            return ApiPlatformTest.JSON.readTree(
                    (String) PrReviewPipelineRecoveryTest.row(this, event).get("snapshot_json"));
        }

        public void close() {
            meters.close();
            super.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"escaped", "unicode"})
    void nestedLargeEvidenceFitsAsCompleteImmutableToolPagesAndMissingCoverageCannotApprove(
            String variant) throws Exception {
        try (var f = new F(LIMIT)) {
            String discussion =
                    variant.equals("escaped")
                            ? "quoted \\\"\t\n".repeat(3000)
                            : "汉🙂\\\"\n".repeat(5000);
            String event = f.admit(f.snapshot(8453, discussion));
            JsonNode frozen = f.frozen(event);
            assertTrue(
                    frozen.toString().length() < 60000,
                    "regress raw threshold below former 60k cutoff");
            String before = frozen.toString();
            var result = f.business.advance(f.caller, event);
            assertEquals("RUNNING", result.get("state"));
            String task = (String) result.get("task_id");
            assertEquals(
                    3,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context WHERE task_id=?",
                            Integer.class,
                            task));
            var comparison =
                    ApiPlatformTest.JSON.readTree(
                            f.base.db.queryForObject(
                                    "SELECT comparison_json FROM agent_review_evidence WHERE"
                                            + " event_id=?",
                                    String.class,
                                    event));
            assertTrue(comparison.has("discussion_sha256"));
            var run = f.base.store.claim(f.run(task), "budget-fixture", 60000);
            assertNotNull(run);
            List<ContextResources.Attachment> attachments = f.resources.forRun(run);
            var manifest = ApiPlatformTest.JSON.readTree(attachments.getLast().text());
            assertFalse(manifest.has("body"));
            assertFalse(manifest.has("files"));
            assertTrue(manifest.path("discussion_reading").asText().contains("not inline"));
            assertEquals(ApiAccess.hash(before), manifest.path("snapshot_sha256").asText());
            try (var ignored = f.agents.openForSession(run.sessionId())) {
                var messages = f.context.prepare(run, run.text(), "");
                int measured =
                        f.context.taskInputCharacters(
                                f.definition,
                                f.access.identity(
                                        f.caller.clientId(),
                                        System.currentTimeMillis() + 60000,
                                        f.definition),
                                run.text(),
                                attachments);
                assertEquals(measured, ContextBudget.requireContents(messages, LIMIT));
                assertTrue(measured < LIMIT);
                String audit = f.base.store.json(f.context.audit(run.sessionId(), run.id()));
                assertFalse(audit.contains("quoted"));
                assertFalse(audit.contains("汉🙂"));
            }
            assertFalse(
                    f.realEvidence
                            .publicationSnapshot(f.caller, event, frozen, Map.of())
                            .path("complete_diff")
                            .asBoolean());
            List<Map<String, Object>> coverage = new ArrayList<>();
            for (String path : List.of("", "review-discussion")) {
                int offset = 0;
                var all = new StringBuilder();
                Map<String, Object> last;
                do {
                    last =
                            f.snapshots.diff(
                                    run,
                                    comparison.path("base_resource_id").asText(),
                                    comparison.path("resource_id").asText(),
                                    path,
                                    offset,
                                    () -> {});
                    assertTrue(ApiPlatformTest.JSON.writeValueAsBytes(last).length <= 15000);
                    all.append(last.get("text"));
                    int next = ((Number) last.get("next_offset")).intValue();
                    assertTrue(next > offset);
                    offset = next;
                } while (Boolean.TRUE.equals(last.get("has_more")));
                assertEquals(ApiAccess.hash(all.toString()), last.get("sha256"));
                if (path.equals("review-discussion"))
                    assertEquals(ReviewDiscussion.text(frozen), all.toString());
                var observed = new LinkedHashMap<>(last);
                observed.put("complete", true);
                coverage.add(observed);
            }
            assertTrue(comparison.path("matches_github_patches").asBoolean());
            assertFalse(
                    f.realEvidence
                            .publicationSnapshot(
                                    f.caller,
                                    event,
                                    frozen,
                                    Map.of("resource_diff_coverage", coverage.subList(0, 1)))
                            .path("complete_diff")
                            .asBoolean());
            assertTrue(
                    f.realEvidence
                            .publicationSnapshot(
                                    f.caller,
                                    event,
                                    frozen,
                                    Map.of("resource_diff_coverage", coverage))
                            .path("complete_diff")
                            .asBoolean());
            coverage.getLast().put("sha256", "0".repeat(64));
            assertFalse(
                    f.realEvidence
                            .publicationSnapshot(
                                    f.caller,
                                    event,
                                    frozen,
                                    Map.of("resource_diff_coverage", coverage))
                            .path("complete_diff")
                            .asBoolean());
            assertEquals(before, f.frozen(event).toString());
            assertEquals(0, f.count("agent_model_usage"));
        }
    }

    @Test
    void supersessionAndLargeEvidenceUseMainVirtualDiffSecurityAndExactExecutionBudgetTogether()
            throws Exception {
        try (var f = new F(LIMIT)) {
            String discussion = "汉🙂\\\"\n".repeat(5000);
            var obsolete = f.snapshot(9011, discussion);
            obsolete.put("head_sha", f.cache.before());
            String old = f.admit(obsolete);
            String original = f.frozen(old).toString();
            String current = f.admit(f.snapshot(9011, discussion));
            assertEquals("SUPERSEDED", f.business.advance(f.caller, old).get("state"));
            assertEquals(original, f.frozen(old).toString());
            assertEquals(0, f.count("agent_review_evidence"));
            assertEquals(0, f.count("agent_api_task"));
            verify(f.evidence, never()).prepare(any(), eq(old), any());

            var advanced = f.business.advance(f.caller, current);
            assertEquals("RUNNING", advanced.get("state"));
            String task = (String) advanced.get("task_id");
            var run = f.base.store.claim(f.run(task), "mixed-budget-fixture", 60000);
            assertNotNull(run);
            var refs = f.resources.forRun(run);
            assertEquals(3, refs.size());
            var manifest = ApiPlatformTest.JSON.readTree(refs.getLast().text());
            assertFalse(manifest.has("body"));
            var comparison = manifest.path("pinned_comparison");
            String base = comparison.path("base_resource_id").asText();
            String head = comparison.path("resource_id").asText();
            // Uses Phase 4's injected provider and the deployed Unicode byte clipping.
            var page = f.snapshots.diff(run, base, head, "review-discussion", 0, () -> {});
            assertTrue(ApiPlatformTest.JSON.writeValueAsBytes(page).length <= 15000);
            assertTrue(Boolean.TRUE.equals(page.get("has_more")));
            assertEquals(comparison.path("discussion_sha256").asText(), page.get("sha256"));
            assertThrows(
                    SecurityException.class,
                    () ->
                            f.snapshots.diff(
                                    run,
                                    base,
                                    head,
                                    "review-discussion",
                                    0,
                                    () -> {
                                        throw new SecurityException("revoked fixture scope");
                                    }));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.snapshots.diff(
                                    run,
                                    base,
                                    "00000000-0000-0000-0000-000000000000",
                                    "review-discussion",
                                    0,
                                    () -> {}));
            try (var ignored = f.agents.openForSession(run.sessionId())) {
                var messages = f.context.prepare(run, run.text(), "");
                assertEquals(
                        f.context.taskInputCharacters(
                                f.definition,
                                f.access.identity(
                                        f.caller.clientId(),
                                        System.currentTimeMillis() + 60000,
                                        f.definition),
                                run.text(),
                                refs),
                        ContextBudget.requireContents(messages, LIMIT));
            }
            assertEquals(original, f.frozen(old).toString());
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_model_usage"));
        }
    }

    @Test
    void irreducibleRequiredEvidenceIsHeldBeforeTaskAndIdempotentWithNoPartialCommittedUploads()
            throws Exception {
        try (var f = new F(8000)) {
            var snapshot = f.snapshot(8453, "x".repeat(45000));
            snapshot.put("required_metadata", "\\\"".repeat(5000));
            String event = f.admit(snapshot), original = f.frozen(event).toString();
            for (int i = 0; i < 3; i++)
                assertEquals("PREPARATION_HELD", f.business.advance(f.caller, event).get("state"));
            assertEquals(
                    "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            String.class,
                            event));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT attempts FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            Integer.class,
                            event));
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_run"));
            assertEquals(0, f.count("agent_review_evidence"));
            assertEquals(0, f.count("agent_api_context_resource"));
            assertEquals(original, f.frozen(event).toString());
        }
    }

    @Test
    void smallEvidenceStaysCompleteInlineAndFitUsesEffectiveFrozenAgentAndGlobalMinimum()
            throws Exception {
        try (var f = new F(LIMIT)) {
            String event = f.admit(f.snapshot(1, "all original untrusted discussion 汉🙂\\\"\n"));
            var result = f.business.advance(f.caller, event);
            var run =
                    f.base.store.claim(
                            f.run((String) result.get("task_id")), "small-fixture", 60000);
            var attachments = f.resources.forRun(run);
            assertEquals(1, attachments.size());
            assertEquals(
                    f.frozen(event), ApiPlatformTest.JSON.readTree(attachments.getFirst().text()));
            try (var ignored = f.agents.openForSession(run.sessionId())) {
                var messages = f.context.prepare(run, run.text(), "");
                assertEquals(
                        f.context.taskInputCharacters(
                                f.definition,
                                f.access.identity(
                                        f.caller.clientId(),
                                        System.currentTimeMillis() + 60000,
                                        f.definition),
                                run.text(),
                                attachments),
                        ContextBudget.requireContents(messages, LIMIT));
            }
            assertEquals(
                    4000, context(f, f.resources, f.meters, 4000).taskInputLimit(f.definition));
            assertEquals(LIMIT, f.definition.agent().contextMaxCharacters());
        }
    }

    @Test
    void exactUnicodeAndEscapingBoundaryMatchesExecutionAndRejectsOneMoreCharacter()
            throws Exception {
        try (var f = new F(LIMIT)) {
            String event = f.admit(f.snapshot(1, "汉🙂\\\"\n"));
            String task = (String) f.business.advance(f.caller, event).get("task_id");
            var run = f.base.store.claim(f.run(task), "exact-boundary", 60000);
            var attachments = f.resources.forRun(run);
            var identity =
                    f.access.identity(
                            f.caller.clientId(), System.currentTimeMillis() + 60000, f.definition);
            int overhead = f.context.taskInputCharacters(f.definition, identity, "", attachments);
            String query = "🙂" + "x".repeat(LIMIT - overhead - 1);
            assertEquals(
                    LIMIT,
                    f.context.taskInputCharacters(f.definition, identity, query, attachments));
            try (var ignored = f.agents.openForSession(run.sessionId())) {
                assertEquals(
                        LIMIT,
                        ContextBudget.requireContents(f.context.prepare(run, query, ""), LIMIT));
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () -> f.context.prepare(run, query + "x", ""));
            }
            assertEquals(0, f.count("agent_model_usage"));
        }
    }

    @Test
    void
            oldImmutableOversizedAttachmentIsHeldWithoutReplacementOrTaskAndMissingSourceNeverAuthorizesTools()
                    throws Exception {
        try (var f = new F(LIMIT)) {
            String event = f.admit(f.snapshot(8453, "frozen"));
            String body = "\\\"\n".repeat(15000);
            var ref =
                    ContextResourcesTest.ref(
                            f.resources.upload(
                                    f.caller, "legacy-evidence", ContextResourcesTest.text(body)));
            String refs = ApiPlatformTest.JSON.writeValueAsString(List.of(ref));
            f.base.db.update(
                    "INSERT INTO agent_review_evidence VALUES(?,?,?,?)",
                    event,
                    refs,
                    "{}",
                    f.base.store.now());
            var old =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_evidence WHERE event_id=?", event);
            assertEquals("PREPARATION_HELD", f.business.advance(f.caller, event).get("state"));
            assertEquals(
                    old,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_evidence WHERE event_id=?", event));
            assertEquals(body, f.resources.content(f.caller, ref.resource_id()).get("text"));
            assertEquals(0, f.count("agent_api_task"));
            f.base.db.update(
                    "UPDATE agent_review_repository SET resource_source='' WHERE repository=?",
                    GenericAdmissionTest.REPO);
            String missing = f.admit(f.snapshot(8454, "\\\"\n".repeat(15000)));
            assertEquals("PREPARATION_HELD", f.business.advance(f.caller, missing).get("state"));
            assertEquals(
                    "REVIEW_PINNED_RESOURCE_REQUIRED",
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            String.class,
                            missing));
            assertEquals(1, f.count("agent_api_context_resource"));
            assertEquals(0, f.count("agent_api_task"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void classifiedOverflowCannotAutoRetryOrExplicitlyReplayFrozenInputAndOldFailureRemains(
            boolean legacy) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(8453), task = f.dispatchReview(event), run = f.run(task);
            var owner = f.base.store.claim(run, "context-fixture", 60000);
            if (legacy) {
                f.base.store.fail(owner, "EXECUTION_FAILED", "synthetic historical failure");
                f.base.db.update(
                        "UPDATE agent_run_recovery_decision SET cause_class=? WHERE run_id=? AND"
                                + " stage='TERMINAL'",
                        ContextBudget.Exceeded.class.getName(),
                        run);
            } else f.base.store.fail(owner, new ContextBudget.Exceeded());
            var oldDecisions =
                    f.base.db.queryForList(
                            "SELECT * FROM agent_run_recovery_decision WHERE run_id=? AND"
                                    + " stage='TERMINAL'",
                            run);
            var oldTask =
                    f.base.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task);
            var oldRun = f.base.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run);
            assertEquals(
                    legacy ? "EXECUTION_FAILED" : "CONTEXT_BUDGET_EXCEEDED",
                    oldTask.get("error_code"));
            assertEquals(
                    "CONTEXT_BUDGET_EXCEEDED",
                    RecoveryDecisions.classify(new ContextBudget.Exceeded()).code());
            for (int i = 0; i < 3; i++) f.business.advance(f.caller, event);
            var decision = GenericRecoveryTest.boundary(f.base, run, "BUSINESS_RECOVERY");
            assertEquals(false, decision.get("retry_eligible"));
            assertEquals(legacy ? "ATTENTION" : "TERMINAL", decision.get("action"));
            assertEquals(
                    legacy ? "EXECUTION_FAILED" : "CONTEXT_BUDGET_EXCEEDED",
                    decision.get("original_code"));
            var recovery = new ReviewRecovery(f.reviews, f.work, f.tasks);
            assertEquals(
                    "REVIEW_CONTEXT_REQUIRES_NEW_EVIDENCE",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            recovery.retry(
                                                    f.caller,
                                                    event,
                                                    "same-input",
                                                    "no changed evidence"))
                            .code);
            assertEquals(
                    oldDecisions,
                    f.base.db.queryForList(
                            "SELECT * FROM agent_run_recovery_decision WHERE run_id=? AND"
                                    + " stage='TERMINAL'",
                            run));
            assertEquals(
                    oldTask,
                    f.base.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task));
            assertEquals(
                    oldRun, f.base.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run));
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_review_execution"));
        }
    }
}
