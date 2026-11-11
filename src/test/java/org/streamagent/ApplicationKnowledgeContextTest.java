package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.context.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Real application retrieval with the context boundary deliberately constructed independently. */
class ApplicationKnowledgeContextTest {
    private static final String EVIDENCE = "SENSITIVE_RETRIEVAL_BODY";

    private static final class Fixture extends ApiPlatformTest.Fixture {
        final ApplicationKnowledge knowledge;
        final ApiAccess.Principal caller;

        Fixture() throws Exception {
            super("h2");
            client("alpha");
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            knowledge =
                    new ApplicationKnowledge(
                            base.db,
                            access,
                            base.store,
                            governance,
                            ApiPlatformTest.JSON,
                            new AdminAudit(base.db, ApiPlatformTest.JSON));
            var beans = new StaticListableBeanFactory();
            beans.addBean("knowledge", knowledge);
            ReflectionTestUtils.setField(
                    access,
                    "applicationKnowledge",
                    beans.getBeanProvider(ApplicationKnowledge.class));
            knowledge.saveLibrary(
                    "alpha",
                    new ApplicationKnowledge.Library(
                            "manuals", 0, "Reference", true, "APPLICATION", Set.of("generate")),
                    "test");
            knowledge.ingest(
                    "alpha",
                    "manuals",
                    1,
                    new ApplicationKnowledge.DocumentInput(
                            "Reference",
                            "fixture",
                            "nutrition " + EVIDENCE + " " + "e".repeat(600),
                            "",
                            ""),
                    "test");
            var profile =
                    knowledge.publishProfile(
                            new ApplicationKnowledge.Profile(
                                    "nutrition",
                                    1,
                                    "alpha",
                                    List.of("manuals"),
                                    "bm25",
                                    4,
                                    1000,
                                    0,
                                    0,
                                    0,
                                    2),
                            "test");
            var original = access.definition("generate.text", "1", true).capability();
            var input = (ObjectNode) original.inputSchema().deepCopy();
            ((ObjectNode) input.path("properties").path("text")).put("maxLength", 3900);
            access.register(
                    new ApiAccess.Capability(
                            "generate.text",
                            "rag",
                            "generate",
                            input,
                            original.resultSchema(),
                            120,
                            null,
                            null,
                            profile.ref()),
                    "test");
            var client = access.client("alpha");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            Set.of("generate.text@1", "generate.text@rag"),
                            client.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            caller = access.authenticate(key("alpha").apiKey(), "tasks:create");
        }

        DurableStore.Run run(String text) {
            var request =
                    new ApiTasks.Request(
                            "generate.text",
                            "rag",
                            ApiPlatformTest.JSON.valueToTree(Map.of("text", text)),
                            ApiPlatformTest.JSON.createObjectNode());
            String task =
                    (String) tasks.submit(caller, UUID.randomUUID().toString(), request).get("id");
            String id =
                    base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = base.store.claim(id, "context-test", 60000);
            assertNotNull(run);
            return run;
        }

        ContextService context(
                Retriever nativeRetriever,
                SimpleMeterRegistry meters,
                boolean ragEnabled,
                boolean install) {
            var context =
                    new ContextService(
                            nativeRetriever,
                            null,
                            base.store,
                            base.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            ragEnabled,
                            false,
                            4000,
                            ApiPlatformTest.JSON);
            if (install) ReflectionTestUtils.setField(context, "applicationKnowledge", knowledge);
            return context;
        }
    }

    @Test
    void boundTaskCannotSilentlyFallBackWhenContextRetrievalComponentIsMissing() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            var nativeRetriever = mock(Retriever.class);
            var context = f.context(nativeRetriever, meters, true, false);
            var run = f.run("nutrition");
            var failure =
                    assertThrows(ApiProblem.class, () -> context.prepare(run, run.text(), ""));
            assertEquals(503, failure.status);
            assertEquals("APPLICATION_KNOWLEDGE_UNAVAILABLE", failure.code);
            verifyNoInteractions(nativeRetriever);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            run.id()));
        } finally {
            meters.close();
        }
    }

    @Test
    void boundTaskFailsExplicitlyWhenDeploymentRagSwitchIsOff() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            var nativeRetriever = mock(Retriever.class);
            var context = f.context(nativeRetriever, meters, false, true);
            var run = f.run("nutrition");
            var failure =
                    assertThrows(ApiProblem.class, () -> context.prepare(run, run.text(), ""));
            assertEquals(503, failure.status);
            assertEquals("APPLICATION_RAG_DISABLED", failure.code);
            verifyNoInteractions(nativeRetriever);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            run.id()));
        } finally {
            meters.close();
        }
    }

    @Test
    void finalContextBudgetDropsEvidenceAndItsSourceMappingTogether() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            var nativeRetriever = mock(Retriever.class);
            var context = f.context(nativeRetriever, meters, true, true);
            var run = f.run("nutrition " + "x".repeat(3700));
            assertTrue(TextTerms.characters(run.text()) < 4000);
            var retrieved = f.knowledge.retrieveForRun(run, run.text(), true, 4, 1000);
            assertEquals(1, retrieved.hits().size());
            assertTrue(retrieved.hits().getFirst().text().contains(EVIDENCE));
            assertEquals(1, ((Map<?, ?>) retrieved.provenance().get("chunk_libraries")).size());
            var messages = context.prepare(run, run.text(), "");
            assertTrue(ContextBudget.requireContents(messages, 4000) <= 4000);
            assertFalse(
                    messages.stream().anyMatch(message -> message.content().contains(EVIDENCE)));
            verifyNoInteractions(nativeRetriever);
            String raw =
                    f.base.db.queryForObject(
                            "SELECT provenance FROM agent_run_context WHERE run_id=?",
                            String.class,
                            run.id());
            var provenance = ApiPlatformTest.JSON.readTree(raw);
            assertTrue(provenance.path("knowledge").isArray());
            assertEquals(0, provenance.path("knowledge").size());
            var policy = provenance.path("retrieval_policy");
            assertEquals("nutrition", policy.path("profile").path("id").asText());
            assertTrue(policy.path("chunk_libraries").isObject());
            assertEquals(0, policy.path("chunk_libraries").size());
            assertFalse(raw.contains(EVIDENCE));
            assertFalse(raw.contains("x".repeat(100)));
            assertFalse(raw.contains(retrieved.hits().getFirst().chunk_id()));
            assertEquals(
                    ContextBudget.requireContents(messages, 4000),
                    f.base.db.queryForObject(
                            "SELECT context_characters FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            run.id()));
        } finally {
            meters.close();
        }
    }
}
