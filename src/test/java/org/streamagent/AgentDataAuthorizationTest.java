package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.*;
import org.streamagent.domain.security.AgentAcl;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.worker.tools.ToolRegistry;

import java.util.*;

class AgentDataAuthorizationTest {
    static final class ClosingMeters
            extends io.micrometer.core.instrument.simple.SimpleMeterRegistry
            implements AutoCloseable {}

    static void resources(TaskDeliveryToolsTest.Fixture f, AgentAcl.Permission... grants) {
        var old = f.acl.get("generate", "alpha", "");
        f.acl.save(
                "generate",
                new AgentAcl.Policy("generate", "alpha", "", old.revision(), List.of(grants)),
                "test");
    }

    @Test
    void automaticMemoryAndKnowledgeInjectionRequiresResourceAclAndDoesNotNeedAToolBinding()
            throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            var memory = new MemoryService(f.base.db, f.base.store, mock(DeploymentSettings.class));
            ReflectionTestUtils.setField(memory, "agentAcl", f.acl);
            var knowledge =
                    new KnowledgeService(f.base.db, f.base.store, TaskDeliveryToolsTest.JSON);
            ReflectionTestUtils.setField(knowledge, "agentAcl", f.acl);
            var telemetry = mock(ExecutionTelemetry.class, RETURNS_DEEP_STUBS);
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            f.base.store,
                            f.base.db,
                            telemetry,
                            true,
                            true,
                            16000,
                            TaskDeliveryToolsTest.JSON);
            ReflectionTestUtils.setField(context, "agentAcl", f.acl);
            String task =
                    (String) f.tasks.submit(f.caller, "no-data-access", f.request()).get("id");
            var denied = f.base.store.claim(f.run(task), "test", 60000);
            assertNotNull(denied);
            memory.put(denied.sessionId(), "preference", "memory PRIVATE_MEMORY_SECRET", 1.0, 0L);
            knowledge.ingest(
                    denied.sessionId(),
                    "Private fact",
                    "manual://private",
                    "knowledge PRIVATE_KNOWLEDGE_SECRET");
            assertFalse(
                    context.prepare(denied, "knowledge memory", "")
                            .toString()
                            .contains("PRIVATE_MEMORY_SECRET"));
            assertFalse(
                    context.prepare(denied, "knowledge memory", "")
                            .toString()
                            .contains("PRIVATE_KNOWLEDGE_SECRET"));
            resources(
                    f,
                    new AgentAcl.Permission("memory:session:self", Set.of("read")),
                    new AgentAcl.Permission("knowledge:session:self", Set.of("read")));
            // Adding authority cannot enlarge the already accepted Run.
            assertTrue(memory.retrieveForRun(denied, "knowledge memory", 4, 2000).isEmpty());
            assertTrue(knowledge.retrieveForRun(denied, "knowledge memory", 4, 2000).isEmpty());
            String next =
                    (String) f.tasks.submit(f.caller, "with-data-access", f.request()).get("id");
            var allowed = f.base.store.claim(f.run(next), "test", 60000);
            assertNotNull(allowed);
            memory.put(allowed.sessionId(), "preference", "memory PRIVATE_MEMORY_SECRET", 1.0, 0L);
            knowledge.ingest(
                    allowed.sessionId(),
                    "Private fact",
                    "manual://private",
                    "knowledge PRIVATE_KNOWLEDGE_SECRET");
            String content = context.prepare(allowed, "knowledge memory", "").toString();
            assertTrue(content.contains("PRIVATE_MEMORY_SECRET"));
            assertTrue(content.contains("PRIVATE_KNOWLEDGE_SECRET"));
            resources(f);
            assertTrue(memory.retrieveForRun(allowed, "knowledge memory", 4, 2000).isEmpty());
            assertTrue(knowledge.retrieveForRun(allowed, "knowledge memory", 4, 2000).isEmpty());
        }
    }

    @Test
    void aQueuedWorkflowCannotGainNewResourcePermissionsAtLaterDispatchOrAfterCoordinatorRestart()
            throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            ReflectionTestUtils.setField(f.flows, "agentAcl", f.acl);
            ReflectionTestUtils.setField(f.tasks, "agentAcl", f.acl);
            f.grant();
            String workflow = f.submit(ApiWorkflowsTest.chain());
            resources(
                    f,
                    new AgentAcl.Permission("resource:one", Set.of("write")),
                    new AgentAcl.Permission("resource:two", Set.of("write")));
            f.flows.scan();
            String first = f.run(f.child(workflow, "a"));
            assertDoesNotThrow(() -> f.acl.requireResource(first, "resource:one", "write"));
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.requireResource(first, "resource:two", "write"));
            f.complete(workflow, "a", "{\"answer\":\"first\"}");
            f.coordinator().scan();
            String second = f.run(f.child(workflow, "b"));
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.requireResource(second, "resource:two", "write"));
            resources(f);
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.requireResource(second, "resource:one", "write"));
        }
    }

    @Test
    void missingParentCeilingsFailClosedWithoutCreatingChildren() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            ReflectionTestUtils.setField(f.tasks, "agentAcl", f.acl);
            String workflow = f.submit(ApiWorkflowsTest.chain());
            f.flows.scan();
            assertEquals("FAILED", f.status(workflow));
            assertNull(f.child(workflow, "a"));
        }
    }

    @Test
    void trustedToolMetadataResolvesActualValidatedTargetsRatherThanModelSuppliedPermissions()
            throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            resources(f, new AgentAcl.Permission("ticket:42", Set.of("read")));
            String run = f.run(f.completed("target"));
            var access = new ToolRegistry.ResourceAccess("ticket:", "ticket_id", "read");
            var allowed =
                    TaskDeliveryToolsTest.JSON.readTree(
                            "{\"ticket_id\":\"42\",\"resource\":\"ticket:other\",\"action\":\"write\"}");
            assertEquals("ticket:42", access.resolve(allowed));
            assertDoesNotThrow(
                    () -> f.acl.requireResource(run, access.resolve(allowed), access.action()));
            var other = TaskDeliveryToolsTest.JSON.readTree("{\"ticket_id\":\"43\"}");
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> f.acl.requireResource(run, access.resolve(other), access.action()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> access.resolve(TaskDeliveryToolsTest.JSON.createObjectNode()));
        }
    }

    @Test
    void toolExecutionChecksConcreteResourcesBeforeEffectsAndBeforeCachedResults()
            throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture();
                var meters = new ClosingMeters()) {
            var settings =
                    new org.streamagent.domain.tools.ToolSettings(
                            true, false, List.of("ticket_read"), 4, 3, 20000, 8000, 24000, "");
            ReflectionTestUtils.setField(f.agents, "tools", settings);
            var a = f.agents.get("generate");
            f.agents.update(
                    new org.streamagent.domain.admin.AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            a.systemPrompt(),
                            a.enabled(),
                            a.contextMaxCharacters(),
                            a.historyTurns(),
                            a.ragTopK(),
                            a.maxInputTokens(),
                            a.maxOutputTokens(),
                            a.maxRunTokens(),
                            null,
                            a.maxToolCalls(),
                            a.maxToolRetries(),
                            a.updatedAt(),
                            a.processors(),
                            List.of(
                                    org.streamagent.domain.tools.AgentToolBinding.model(
                                            "ticket_read"))),
                    "test");
            resources(f, new AgentAcl.Permission("ticket:42", Set.of("read")));
            var registry =
                    new ToolRegistry(
                            settings, f.base.store, null, null, TaskDeliveryToolsTest.JSON);
            var effects = new java.util.concurrent.atomic.AtomicInteger();
            var input =
                    TaskDeliveryToolsTest.JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"ticket_id\":{\"type\":\"string\"}},\"required\":[\"ticket_id\"],\"additionalProperties\":false}");
            var output =
                    TaskDeliveryToolsTest.JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"],\"additionalProperties\":false}");
            registry.registerAuthorizedReadOnly(
                    "ticket_read",
                    "1",
                    "Read the selected ticket",
                    input,
                    output,
                    List.of(new ToolRegistry.ResourceAccess("ticket:", "ticket_id", "read")),
                    (invocation, args) -> {
                        effects.incrementAndGet();
                        return Map.of("value", args.path("ticket_id").asText());
                    });
            String task =
                    (String) f.tasks.submit(f.caller, "resource-engine", f.request()).get("id");
            var run = f.base.store.claim(f.run(task), "test", 60000);
            assertNotNull(run);
            var telemetry = new ExecutionTelemetry(io.micrometer.tracing.Tracer.NOOP, meters);
            var engine =
                    new org.streamagent.worker.tools.ToolEngine(
                            new org.streamagent.infrastructure.persistence.ToolLedger(
                                    f.base.db, f.base.store),
                            f.base.store,
                            settings,
                            telemetry,
                            new org.streamagent.worker.tools.ToolConcurrency(
                                    f.base.db,
                                    f.base.store,
                                    new org.streamagent.worker.tools.ToolConcurrencySettings(),
                                    telemetry));
            ReflectionTestUtils.setField(engine, "agentAcl", f.acl);
            var first =
                    new org.streamagent.domain.model.Models.ToolCall(
                            "first",
                            "function",
                            new org.streamagent.domain.model.Models.FunctionCall(
                                    "ticket_read", "{\"ticket_id\":\"42\"}"));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            assertTrue(
                    engine.execute(run, first, 1, registry.snapshot(), deadline, "")
                            .contains("\"ok\":true"));
            assertEquals(1, effects.get());
            var forbidden =
                    new org.streamagent.domain.model.Models.ToolCall(
                            "second",
                            "function",
                            new org.streamagent.domain.model.Models.FunctionCall(
                                    "ticket_read", "{\"ticket_id\":\"43\"}"));
            assertTrue(
                    engine.execute(run, forbidden, 2, registry.snapshot(), deadline, "")
                            .contains("agent_permission_denied"));
            assertEquals(1, effects.get());
            resources(f);
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> engine.execute(run, first, 1, registry.snapshot(), deadline, ""));
            assertEquals(1, effects.get());
        }
    }

    @Test
    void filteredSearchCacheAndLaterModelTurnsRecheckTheResourcesActuallyRead() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture();
                var meters = new ClosingMeters()) {
            var settings =
                    new org.streamagent.domain.tools.ToolSettings(
                            true,
                            true,
                            List.of("memory_search", "memory_put"),
                            4,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            ReflectionTestUtils.setField(f.agents, "tools", settings);
            var a = f.agents.get("generate");
            f.agents.update(
                    new org.streamagent.domain.admin.AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            a.systemPrompt(),
                            a.enabled(),
                            a.contextMaxCharacters(),
                            a.historyTurns(),
                            a.ragTopK(),
                            a.maxInputTokens(),
                            a.maxOutputTokens(),
                            a.maxRunTokens(),
                            null,
                            a.maxToolCalls(),
                            a.maxToolRetries(),
                            a.updatedAt(),
                            a.processors(),
                            List.of(
                                    org.streamagent.domain.tools.AgentToolBinding.model(
                                            "memory_search"),
                                    org.streamagent.domain.tools.AgentToolBinding.model(
                                            "memory_put"))),
                    "test");
            resources(f, new AgentAcl.Permission("memory:session:self", Set.of("read")));
            String task = (String) f.tasks.submit(f.caller, "memory-cache", f.request()).get("id");
            var run = f.base.store.claim(f.run(task), "test", 60000);
            assertNotNull(run);
            var memory = new MemoryService(f.base.db, f.base.store, mock(DeploymentSettings.class));
            ReflectionTestUtils.setField(memory, "agentAcl", f.acl);
            memory.put(run.sessionId(), "fact", "PRIVATE_CACHED_MEMORY", 1.0, 0L);
            var registry =
                    new ToolRegistry(
                            settings, f.base.store, null, memory, TaskDeliveryToolsTest.JSON);
            var telemetry = new ExecutionTelemetry(io.micrometer.tracing.Tracer.NOOP, meters);
            var engine =
                    new org.streamagent.worker.tools.ToolEngine(
                            new org.streamagent.infrastructure.persistence.ToolLedger(
                                    f.base.db, f.base.store),
                            f.base.store,
                            settings,
                            telemetry,
                            new org.streamagent.worker.tools.ToolConcurrency(
                                    f.base.db,
                                    f.base.store,
                                    new org.streamagent.worker.tools.ToolConcurrencySettings(),
                                    telemetry));
            ReflectionTestUtils.setField(engine, "agentAcl", f.acl);
            var call =
                    new org.streamagent.domain.model.Models.ToolCall(
                            "memory",
                            "function",
                            new org.streamagent.domain.model.Models.FunctionCall(
                                    "memory_search", "{\"query\":\"fact\"}"));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            assertTrue(
                    engine.execute(run, call, 1, registry.snapshot(), deadline, "")
                            .contains("PRIVATE_CACHED_MEMORY"));
            assertDoesNotThrow(() -> f.acl.requireAllReads(run.id()));
            var write =
                    new org.streamagent.domain.model.Models.ToolCall(
                            "write",
                            "function",
                            new org.streamagent.domain.model.Models.FunctionCall(
                                    "memory_put",
                                    "{\"key\":\"unauthorized\",\"text\":\"must not"
                                            + " persist\",\"ttl_seconds\":0}"));
            assertTrue(
                    engine.execute(run, write, 2, registry.snapshot(), deadline, "")
                            .contains("agent_permission_denied"));
            assertTrue(
                    memory.list(run.sessionId()).stream()
                            .noneMatch(m -> m.key().equals("unauthorized")));
            resources(f);
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> engine.execute(run, call, 1, registry.snapshot(), deadline, ""));
            assertThrows(AgentAcl.Denied.class, () -> f.acl.requireAllReads(run.id()));
            resources(f, new AgentAcl.Permission("memory:session:self", Set.of("read")));
            f.base.db.update("DELETE FROM agent_acl_readset WHERE run_id=?", run.id());
            assertThrows(
                    AgentAcl.Denied.class,
                    () -> engine.execute(run, call, 1, registry.snapshot(), deadline, ""),
                    "legacy cached evidence without provenance must not be released");
        }
    }

    @Test
    void aStaleWorkerCannotClearOrReplaceTheCurrentEpochsReadProvenance() throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            resources(f, new AgentAcl.Permission("knowledge:session:self", Set.of("read")));
            String task = (String) f.tasks.submit(f.caller, "readset-fence", f.request()).get("id");
            var run = f.base.store.claim(f.run(task), "test", 60000);
            assertNotNull(run);
            f.acl.beginReadSet(run, "context");
            f.acl.recordReads(run, "context", List.of("knowledge:session:self"));
            String before =
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_acl_readset WHERE run_id=?",
                            String.class,
                            run.id());
            f.base.db.update(
                    "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                    run.id());
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () -> f.acl.beginReadSet(run, "context"));
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_acl_readset WHERE run_id=?",
                            String.class,
                            run.id()));
        }
    }
}
