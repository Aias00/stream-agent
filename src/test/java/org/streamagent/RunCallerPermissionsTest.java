package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.ToolConcurrency;
import org.streamagent.worker.tools.ToolConcurrencySettings;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class RunCallerPermissionsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Set<String> WIDE =
            Set.of(
                    "runs:read",
                    "runs:execute",
                    "knowledge:read",
                    "memory:read",
                    "memory:write",
                    "tools:write",
                    "tool:math_calculate",
                    "tool:memory_put");
    static final Set<String> NARROW = Set.of("runs:read", "runs:execute");

    static SessionSecurity.Identity identity(Set<String> scopes) {
        return new SessionSecurity.Identity(
                "tenant", "alice", scopes, Map.of(), System.currentTimeMillis() + 120000);
    }

    @Test
    void currentCallerCeilingSuppressesRagMemoryAndWriteToolsDespiteWiderStoredIdentity()
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var security =
                    new SessionSecurity(
                            f.db,
                            JSON,
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            var governance = new TenantGovernance(f.db, tx, true, 100, 1000000, 10000000);
            ReflectionTestUtils.setField(f.store, "security", security);
            ReflectionTestUtils.setField(f.store, "governance", governance);
            var credentials = f.store.create("caller-ceiling", identity(WIDE));
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var accepted =
                    f.store.accept(
                            binding,
                            DurableStoreTest.command(1, "private reference"),
                            identity(NARROW));
            var run = f.store.claim(accepted.runId(), "ceiling-worker", 10000);
            assertEquals(WIDE, security.identity(run.sessionId()).permissions());
            assertEquals(
                    NARROW,
                    Set.copyOf(
                            Arrays.asList(
                                    JSON.readValue(
                                            f.db.queryForObject(
                                                    "SELECT caller_permissions_json FROM agent_run"
                                                            + " WHERE run_id=?",
                                                    String.class,
                                                    run.id()),
                                            String[].class))));
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            knowledge.ingest(
                    run.sessionId(), "Private reference", "", "private reference SECRET_KNOWLEDGE");
            memory.put(run.sessionId(), "private", "SECRET_MEMORY", 1.0, 0L);
            var retrieved = new AtomicInteger();
            Retriever retriever =
                    (session, query, topK, characters) -> {
                        retrieved.incrementAndGet();
                        return knowledge.retrieve(session, query, topK, characters);
                    };
            var context =
                    new ContextService(
                            retriever, memory, f.store, f.db, telemetry, true, true, 16000, JSON);
            ReflectionTestUtils.setField(context, "security", security);
            var tools =
                    new ToolSettings(
                            true,
                            true,
                            List.of("math_calculate", "memory_put"),
                            8,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            var registry = new ToolRegistry(tools, f.store, knowledge, memory, JSON);
            ReflectionTestUtils.setField(registry, "security", security);
            var available = registry.snapshot(run.sessionId());
            assertEquals(2, available.size());
            var engine =
                    new ToolEngine(
                            new ToolLedger(f.db, f.store),
                            f.store,
                            tools,
                            telemetry,
                            new ToolConcurrency(
                                    f.db, f.store, new ToolConcurrencySettings(), telemetry));
            ReflectionTestUtils.setField(engine, "security", security);
            var budget = new ModelBudget(f.db, f.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "security", security);
            try (var ignored = budget.open(run)) {
                assertEquals(NARROW, security.identity(run.sessionId()).permissions());
                assertTrue(registry.snapshot(run.sessionId()).isEmpty());
                String prepared = f.store.json(context.prepare(run, run.text(), ""));
                assertFalse(prepared.contains("SECRET_KNOWLEDGE"));
                assertFalse(prepared.contains("SECRET_MEMORY"));
                assertEquals(0, retrieved.get());
                var call =
                        new Models.ToolCall(
                                "write_call",
                                "function",
                                new Models.FunctionCall(
                                        "memory_put",
                                        "{\"key\":\"unauthorized\",\"text\":\"must not"
                                                + " write\",\"ttl_seconds\":0}"));
                String result =
                        engine.execute(
                                run,
                                call,
                                1,
                                available,
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                                "");
                assertTrue(result.contains("tool_permission_denied"));
                assertFalse(
                        memory.list(run.sessionId()).stream()
                                .anyMatch(item -> item.key().equals("unauthorized")));
            }
            assertEquals(WIDE, security.identity(run.sessionId()).permissions());
        } finally {
            meters.close();
        }
    }

    @Test
    void queuedRunStaysNarrowAfterSessionWideningAndFailedOpenDoesNotLeakScope() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new SessionSecurity(
                            f.db,
                            JSON,
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            ReflectionTestUtils.setField(f.store, "security", security);
            var credentials = f.store.create("queued-ceiling", identity(NARROW));
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var accepted =
                    f.store.accept(
                            binding, DurableStoreTest.command(1, "queued"), identity(NARROW));
            f.store.refreshIdentity(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id(),
                    identity(WIDE));
            var run = f.store.claim(accepted.runId(), "ceiling-worker", 10000);
            assertEquals(WIDE, security.identity(run.sessionId()).permissions());
            var budget = new ModelBudget(f.db, f.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "security", security);
            var broken = mock(AgentConfiguration.class);
            when(broken.openForSession(run.sessionId()))
                    .thenThrow(new IllegalStateException("fixture config unavailable"));
            ReflectionTestUtils.setField(budget, "configuration", broken);
            assertThrows(IllegalStateException.class, () -> budget.open(run));
            assertEquals(WIDE, security.identity(run.sessionId()).permissions());
            ReflectionTestUtils.setField(budget, "configuration", null);
            try (var ignored = budget.open(run)) {
                assertEquals(NARROW, security.identity(run.sessionId()).permissions());
                assertThrows(IllegalStateException.class, () -> budget.open(run));
                assertEquals(NARROW, security.identity(run.sessionId()).permissions());
            }
            assertEquals(WIDE, security.identity(run.sessionId()).permissions());
            try (var ignored = security.openRunPermissions(run)) {
                assertEquals(NARROW, security.identity(run.sessionId()).permissions());
            }
        }
    }
}
