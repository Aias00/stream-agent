package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.SandboxPolicyCatalog;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.proto.ServerEvent;

import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

class ApiTaskEventsV2Test {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode object() {
        return JSON.createObjectNode().put("type", "object");
    }

    private record Task(String id, String run) {}

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base;
        final ApiAccess access;
        final ApiTasks tasks;
        final ApiTaskEvents events;
        final ToolLedger ledger;
        final AgentTaskPolicy.ToolContract sandboxContract;

        Fixture(String backend) throws Exception {
            this(backend, false);
        }

        Fixture(String backend, boolean sandbox) throws Exception {
            base = new DurableStoreTest.Fixture(backend);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(base.db.getDataSource()));
            var security =
                    new SessionSecurity(
                            base.db, JSON, true, "", "", "", "", "tenant_id", "scope", false, true);
            var governance = new TenantGovernance(base.db, tx, true, 16, 1000000, 31000000);
            var tools =
                    new ToolSettings(
                            true,
                            sandbox,
                            sandbox
                                    ? List.of("clock_now", "sandbox_execute")
                                    : List.of("clock_now"),
                            8,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            var agents =
                    new AgentConfiguration(
                            base.db, tx, JSON, new ModelSettings(), tools, 16000, 1, 0);
            agents.create(
                    new AgentConfiguration.Configuration(
                            "read",
                            0,
                            "Read",
                            "Return one JSON object.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of("clock_now"),
                            4,
                            0,
                            0),
                    "admin");
            agents.create(
                    new AgentConfiguration.Configuration(
                            "generate",
                            0,
                            "Generate",
                            "Return one JSON object.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            4,
                            0,
                            0),
                    "admin");
            access =
                    new ApiAccess(
                            base.db,
                            JSON,
                            agents,
                            governance,
                            new AdminAudit(base.db, JSON),
                            security,
                            tx);
            ReflectionTestUtils.setField(access, "agentTasksEnabled", true);
            ReflectionTestUtils.setField(access, "toolSettings", tools);
            var sandboxPolicies =
                    new SandboxPolicyCatalog(
                            true,
                            sandbox,
                            "python",
                            "1",
                            "python@sha256:" + "a".repeat(64),
                            "",
                            3000,
                            8192);
            ReflectionTestUtils.setField(access, "sandboxPolicies", sandboxPolicies);
            sandboxContract =
                    sandbox
                            ? sandboxPolicies.contract(sandboxPolicies.policies().getFirst())
                            : null;
            tasks = new ApiTasks(access, base.db, JSON, base.store, governance);
            events = new ApiTaskEvents(access, tasks, base.db, base.store, tx, governance);
            ledger = new ToolLedger(base.db, base.store);
            var beans = new StaticListableBeanFactory();
            beans.addBean("access", access);
            beans.addBean("tasks", tasks);
            beans.addBean("events", events);
            ReflectionTestUtils.setField(
                    security, "apiClients", beans.getBeanProvider(ApiAccess.class));
            ReflectionTestUtils.setField(
                    agents, "apiClients", beans.getBeanProvider(ApiAccess.class));
            ReflectionTestUtils.setField(base.store, "security", security);
            ReflectionTestUtils.setField(base.store, "governance", governance);
            ReflectionTestUtils.setField(base.store, "agents", agents);
            ReflectionTestUtils.setField(
                    base.store, "apiTasks", beans.getBeanProvider(ApiTasks.class));
            ReflectionTestUtils.setField(
                    base.store, "apiEvents", beans.getBeanProvider(ApiTaskEvents.class));
            var result =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
            access.registerAgentTask(
                    new ApiAccess.Capability("service.read", "1", "read", object(), result, 120),
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            "clock_now", "1", object(), object()))),
                    "admin");
            access.register(
                    new ApiAccess.Capability(
                            "generate.text", "1", "generate", object(), result, 120),
                    "admin");
            if (sandbox) {
                agents.create(
                        new AgentConfiguration.Configuration(
                                "executor",
                                0,
                                "Executor",
                                "Return one JSON object.",
                                true,
                                16000,
                                0,
                                1,
                                16000,
                                2048,
                                64000,
                                List.of("sandbox_execute"),
                                4,
                                0,
                                0),
                        "admin");
                access.registerAgentTask(
                        new ApiAccess.Capability(
                                "service.sandbox", "1", "executor", object(), result, 120),
                        new AgentTaskPolicy(List.of(sandboxContract)),
                        "admin");
            }
        }

        ApiAccess.Principal caller(String client) {
            access.save(
                    new ApiAccess.Client(
                            client,
                            client,
                            "test",
                            true,
                            0,
                            sandboxContract == null
                                    ? Set.of("service.read@1", "generate.text@1")
                                    : Set.of(
                                            "service.read@1",
                                            "generate.text@1",
                                            "service.sandbox@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
            return replacement(client);
        }

        ApiAccess.Principal replacement(String client) {
            return access.authenticate(
                    access.issue(
                                    client,
                                    new ApiAccess.KeyRequest(
                                            ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                    "admin")
                            .apiKey(),
                    "tasks:create");
        }

        Task submit(ApiAccess.Principal caller, String key, int protocol) {
            var body =
                    JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    protocol == 2 ? "service.read" : "generate.text",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of()));
            String id =
                    (String)
                            tasks.submit(caller, key, tasks.request(body, protocol), protocol)
                                    .get("id");
            return new Task(
                    id,
                    base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id));
        }

        Task sandbox(ApiAccess.Principal caller, String key) {
            var body =
                    JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "service.sandbox",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of()));
            String id = (String) tasks.submit(caller, key, tasks.request(body, 2), 2).get("id");
            return new Task(
                    id,
                    base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id));
        }

        public void close() {
            events.notifications().close();
            base.close();
        }
    }

    private static Map<?, ?> data(ApiTaskEvents.Event event) {
        return (Map<?, ?>) event.data().get("data");
    }

    private static List<String> types(ApiTaskEvents.Batch batch) {
        return batch.events().stream().map(ApiTaskEvents.Event::type).toList();
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static ServerEvent event(String type, String text) {
        return ServerEvent.newBuilder().setType(type).setText(text).build();
    }

    private static void toolEvent(Fixture f, DurableStore.Run run, String type, String body) {
        assertTrue(
                f.base.store.fenced(
                        run,
                        () ->
                                f.base.store.append(
                                        run.sessionId(),
                                        event(type, body).toBuilder().setGenerationId(run.id()))));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicToolEventsUseFrozenNamesAndLedgerIdentityWithoutLeakingNativePayloads(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller("alpha");
            var task = f.submit(caller, "lifecycle", 2);
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            var first =
                    f.ledger.start(
                            run,
                            1,
                            "private_provider_id",
                            "clock_now",
                            "{\"private_argument\":\"secret\"}",
                            "private_schema_hash",
                            false);
            assertTrue(f.base.store.output(run, event("text.delta", "preview")));
            f.ledger.finish(run, first.id(), "COMPLETED", "private_tool_result", "");
            var second =
                    f.ledger.start(
                            run,
                            2,
                            "private_provider_id_2",
                            "clock_now",
                            "{}",
                            "private_schema_hash",
                            false);
            f.ledger.finish(
                    run,
                    second.id(),
                    "FAILED",
                    "private_failed_result",
                    "private_exception_details");
            toolEvent(
                    f,
                    run,
                    "tool.reused",
                    f.access.encode(
                            Map.of(
                                    "call_id",
                                    first.id(),
                                    "tool",
                                    "forged_name",
                                    "secret",
                                    "private_reused_body")));
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                var batch = f.events.read(sub, 0);
                assertTrue(batch.terminal());
                assertEquals(9, batch.cursor());
                assertEquals(
                        List.of(
                                "task.accepted",
                                "task.running",
                                "tool.started",
                                "task.preview",
                                "tool.completed",
                                "tool.started",
                                "tool.failed",
                                "tool.completed",
                                "task.completed"),
                        types(batch));
                for (int i = 0; i < batch.events().size(); i++) {
                    var projected = batch.events().get(i);
                    var envelope = projected.data();
                    assertEquals(
                            Set.of(
                                    "protocol_version",
                                    "event_id",
                                    "task_id",
                                    "sequence",
                                    "task_revision",
                                    "occurred_at",
                                    "type",
                                    "data"),
                            envelope.keySet());
                    assertEquals("2", envelope.get("protocol_version"));
                    assertEquals(task.id(), envelope.get("task_id"));
                    assertEquals(Long.toString(i + 1), envelope.get("sequence"));
                    assertEquals(task.id() + ":" + (i + 1), envelope.get("event_id"));
                    assertEquals(projected.type(), envelope.get("type"));
                    assertEquals(
                            i == 0 ? 1 : i == 8 ? 3 : 2, number(envelope.get("task_revision")));
                    assertTrue(number(envelope.get("occurred_at")) > 0);
                }
                var started = data(batch.events().get(2));
                assertEquals(first.id(), started.get("call_id"));
                assertEquals("clock_now", started.get("tool"));
                assertEquals("TOOL_EXECUTION_FAILED", data(batch.events().get(6)).get("error"));
                assertEquals(true, data(batch.events().get(7)).get("cached"));
                assertTrue(number(data(batch.events().get(4)).get("duration_ms")) >= 0);
                String encoded = f.access.encode(batch);
                for (String secret :
                        List.of(
                                "private_",
                                "forged_name",
                                run.id(),
                                run.sessionId(),
                                "resume_token")) assertFalse(encoded.contains(secret), secret);
                var view = f.tasks.view(caller, task.id(), 2);
                assertEquals(3, number(view.get("revision")));
                assertEquals("9", view.get("event_sequence"));
            } finally {
                f.events.close(sub);
            }
            var resumed = f.events.open(caller, task.id(), task.id() + ":6", true, 2);
            try {
                assertEquals(
                        List.of("tool.failed", "tool.completed", "task.completed"),
                        types(f.events.read(resumed, 6)));
            } finally {
                f.events.close(resumed);
            }
            var snapshot = f.events.open(caller, task.id(), task.id() + ":9", true, 2);
            try {
                var batch = f.events.read(snapshot, 9);
                assertTrue(batch.terminal());
                assertTrue(batch.events().isEmpty());
                var view = (Map<?, ?>) batch.snapshot().get("task");
                assertEquals("2", view.get("protocol_version"));
                assertEquals("9", view.get("event_sequence"));
                assertEquals(task.id() + ":9", view.get("last_event_id"));
            } finally {
                f.events.close(snapshot);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unregisteredForeignWriteAndMalformedToolEventsNeverConsumePublicSequence(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller("alpha");
            var task = f.submit(caller, "allowed", 2);
            var other = f.submit(caller, "foreign", 2);
            var run = f.base.store.claim(task.run(), "worker", 60000);
            var foreign = f.base.store.claim(other.run(), "worker", 60000);
            assertNotNull(run);
            assertNotNull(foreign);
            var unknown =
                    f.ledger.start(run, 1, "unknown", "private_internal_tool", "{}", "hash", false);
            f.ledger.finish(run, unknown.id(), "FAILED", "private", "private");
            var write = f.ledger.start(run, 2, "write", "clock_now", "{}", "hash", true);
            f.ledger.finish(run, write.id(), "COMPLETED", "private", "");
            var foreignCall =
                    f.ledger.start(foreign, 1, "foreign", "clock_now", "{}", "hash", false);
            for (String body :
                    List.of(
                            "not JSON",
                            "{}",
                            "{\"call_id\":\"private_not_uuid\"}",
                            f.access.encode(Map.of("call_id", foreignCall.id()))))
                toolEvent(f, run, "tool.started", body);
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                var batch = f.events.read(sub, 0);
                assertEquals(List.of("task.accepted", "task.running"), types(batch));
                assertEquals(2, batch.cursor());
                assertEquals(2, number(f.tasks.view(caller, task.id(), 2).get("revision")));
            } finally {
                f.events.close(sub);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void frozenSandboxLedgerProjectsLifecycleAndUncertainOutcomeWithoutPrivateData(String backend)
            throws Exception {
        try (var f = new Fixture(backend, true)) {
            var caller = f.caller("alpha");
            var task = f.sandbox(caller, "sandbox_lifecycle");
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            String hash = f.sandboxContract.contractHash();
            var first =
                    f.ledger.start(
                            run,
                            1,
                            "private_provider",
                            "sandbox_execute",
                            "{\"code\":\"private_source\"}",
                            hash,
                            true);
            f.ledger.finish(run, first.id(), "COMPLETED", "private_stdout", "");
            var cached =
                    f.ledger.start(
                            run,
                            2,
                            "private_provider_cached",
                            "sandbox_execute",
                            "{\"code\":\"private_source\"}",
                            hash,
                            true);
            assertTrue(cached.cached());
            var failed =
                    f.ledger.start(
                            run,
                            3,
                            "private_provider_failed",
                            "sandbox_execute",
                            "{\"code\":\"private_source_failed\"}",
                            hash,
                            true);
            f.ledger.finish(
                    run, failed.id(), "FAILED", "private_failed_stdout", "private_failed_details");
            var unknown =
                    f.ledger.start(
                            run,
                            4,
                            "private_provider_unknown",
                            "sandbox_execute",
                            "{\"code\":\"private_source_unknown\"}",
                            hash,
                            true);
            f.ledger.finish(
                    run,
                    unknown.id(),
                    "UNKNOWN",
                    "private_uncertain_stdout",
                    "private_daemon_details");
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                var batch = f.events.read(sub, 0);
                assertEquals(9, batch.cursor());
                assertEquals(
                        List.of(
                                "task.accepted",
                                "task.running",
                                "tool.started",
                                "tool.completed",
                                "tool.completed",
                                "tool.started",
                                "tool.failed",
                                "tool.started",
                                "tool.failed"),
                        types(batch));
                assertEquals(true, data(batch.events().get(4)).get("cached"));
                var ordinaryFailure = data(batch.events().get(6));
                assertEquals("FAILED", ordinaryFailure.get("status"));
                assertEquals("TOOL_EXECUTION_FAILED", ordinaryFailure.get("error"));
                assertFalse(ordinaryFailure.containsKey("outcome_uncertain"));
                var uncertain = data(batch.events().get(8));
                assertEquals(
                        Set.of(
                                "call_id",
                                "tool",
                                "status",
                                "duration_ms",
                                "error",
                                "outcome_uncertain",
                                "processing"),
                        uncertain.keySet());
                assertEquals(unknown.id(), uncertain.get("call_id"));
                assertEquals("sandbox_execute", uncertain.get("tool"));
                assertEquals("UNKNOWN", uncertain.get("status"));
                assertEquals("TOOL_OUTCOME_UNCERTAIN", uncertain.get("error"));
                assertEquals(true, uncertain.get("outcome_uncertain"));
                assertTrue(number(uncertain.get("duration_ms")) >= 0);
                for (var projected : batch.events())
                    assertEquals(
                            projected.sequence() == 1 ? 1 : 2,
                            number(projected.data().get("task_revision")));
                String encoded = f.access.encode(batch);
                for (String secret :
                        List.of(
                                "private_",
                                hash,
                                "sha256",
                                run.id(),
                                run.sessionId(),
                                "sandboxPolicy",
                                "maxOutputBytes")) assertFalse(encoded.contains(secret), secret);
            } finally {
                f.events.close(sub);
            }
            var resumed = f.events.open(caller, task.id(), task.id() + ":8", false, 2);
            try {
                var batch = f.events.read(resumed, 8);
                assertEquals(List.of("tool.failed"), types(batch));
                assertEquals("UNKNOWN", data(batch.events().getFirst()).get("status"));
                assertEquals(9, batch.cursor());
            } finally {
                f.events.close(resumed);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sandboxProjectionRejectsForgedHashesFlagsForeignCallsAndUnboundTools(String backend)
            throws Exception {
        try (var f = new Fixture(backend, true)) {
            var caller = f.caller("alpha");
            var task = f.sandbox(caller, "sandbox_projection_guard");
            var other = f.sandbox(caller, "sandbox_foreign");
            var readTask = f.submit(caller, "read_unknown", 2);
            var run = f.base.store.claim(task.run(), "worker", 60000);
            var foreign = f.base.store.claim(other.run(), "worker", 60000);
            var read = f.base.store.claim(readTask.run(), "worker", 60000);
            assertNotNull(run);
            assertNotNull(foreign);
            assertNotNull(read);
            String hash = f.sandboxContract.contractHash();
            var wrongHash =
                    f.ledger.start(
                            run,
                            1,
                            "wrong_hash",
                            "sandbox_execute",
                            "{\"code\":\"one\"}",
                            "not_frozen",
                            true);
            f.ledger.finish(run, wrongHash.id(), "UNKNOWN", "private", "private");
            var fakeRead =
                    f.ledger.start(
                            run,
                            2,
                            "fake_read",
                            "sandbox_execute",
                            "{\"code\":\"two\"}",
                            hash,
                            false);
            f.ledger.finish(run, fakeRead.id(), "COMPLETED", "private", "");
            var ordinaryWrite =
                    f.ledger.start(run, 3, "ordinary_write", "clock_now", "{}", "hash", true);
            f.ledger.finish(run, ordinaryWrite.id(), "UNKNOWN", "private", "private");
            var invalidFlag =
                    f.ledger.start(
                            run,
                            4,
                            "invalid_flag",
                            "sandbox_execute",
                            "{\"code\":\"four\"}",
                            "not_frozen",
                            true);
            f.base.db.update(
                    "UPDATE agent_tool_call SET is_write=2,schema_hash=? WHERE call_id=?",
                    hash,
                    invalidFlag.id());
            toolEvent(
                    f,
                    run,
                    "tool.started",
                    f.access.encode(
                            Map.of("call_id", invalidFlag.id(), "tool", "sandbox_execute")));
            f.ledger.finish(run, invalidFlag.id(), "UNKNOWN", "private", "private");
            var foreignCall =
                    f.ledger.start(
                            foreign,
                            1,
                            "foreign",
                            "sandbox_execute",
                            "{\"code\":\"foreign\"}",
                            hash,
                            true);
            toolEvent(
                    f,
                    run,
                    "tool.started",
                    f.access.encode(
                            Map.of("call_id", foreignCall.id(), "tool", "sandbox_execute")));
            var unbound =
                    f.ledger.start(
                            read,
                            1,
                            "unbound",
                            "sandbox_execute",
                            "{\"code\":\"unbound\"}",
                            hash,
                            true);
            f.ledger.finish(read, unbound.id(), "UNKNOWN", "private", "private");
            var ordinaryRead =
                    f.ledger.start(
                            read,
                            2,
                            "ordinary_read",
                            "clock_now",
                            "{}",
                            "legacy_read_schema",
                            false);
            f.ledger.finish(read, ordinaryRead.id(), "UNKNOWN", "private", "private");
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                var batch = f.events.read(sub, 0);
                assertEquals(List.of("task.accepted", "task.running"), types(batch));
                assertEquals(2, batch.cursor());
            } finally {
                f.events.close(sub);
            }
            var readSub = f.events.open(caller, readTask.id(), null, true, 2);
            try {
                var batch = f.events.read(readSub, 0);
                assertEquals(
                        List.of("task.accepted", "task.running", "tool.started"), types(batch));
                assertEquals(3, batch.cursor());
            } finally {
                f.events.close(readSub);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void projectionAndRevisionRollbackTogetherAndFencedWorkersCannotAppend(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller("alpha");
            var task = f.submit(caller, "rollback", 2);
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.sessionTransaction(
                                    run.sessionId(),
                                    () -> {
                                        f.base.store.complete(run, "{\"answer\":\"rolled_back\"}");
                                        throw new IllegalStateException("rollback fixture");
                                    }));
            assertEquals("RUNNING", f.tasks.view(caller, task.id(), 2).get("status"));
            assertEquals(2, number(f.tasks.view(caller, task.id(), 2).get("revision")));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.sessionTransaction(
                                    run.sessionId(),
                                    () -> {
                                        f.ledger.start(
                                                run,
                                                1,
                                                "rollback",
                                                "clock_now",
                                                "{}",
                                                "hash",
                                                false);
                                        throw new IllegalStateException("rollback fixture");
                                    }));
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                assertEquals(
                        List.of("task.accepted", "task.running"), types(f.events.read(sub, 0)));
                f.tasks.cancel(caller, task.id(), 2, "cancel", 2);
                assertFalse(f.base.store.output(run, event("text.delta", "late_private_text")));
                var cancelled = f.events.read(sub, 2);
                assertEquals(List.of("task.cancelled"), types(cancelled));
                assertTrue(cancelled.terminal());
                assertEquals(3, number(cancelled.events().getFirst().data().get("task_revision")));
                assertEquals(3, cancelled.cursor());
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?",
                                Integer.class,
                                run.id()));
            } finally {
                f.events.close(sub);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void subscriptionsEnforceProtocolAndOwnershipAndRecheckRevokedKeys(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller("alpha");
            var other = f.caller("beta");
            var task = f.submit(caller, "v2", 2);
            var old = f.submit(caller, "v1", 1);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(caller, task.id(), null, true))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(caller, old.id(), null, true, 2))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(other, task.id(), null, true, 2))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
            var sub = f.events.open(caller, task.id(), null, true, 2);
            try {
                assertEquals(List.of("task.accepted"), types(f.events.read(sub, 0)));
                f.access.revoke(caller.clientId(), caller.keyId(), "admin");
                assertEquals(
                        401, assertThrows(ApiProblem.class, () -> f.events.read(sub, 1)).status);
                assertEquals(401, assertThrows(ApiProblem.class, () -> f.events.renew(sub)).status);
            } finally {
                f.events.close(sub);
            }
            var replacement = f.events.open(f.replacement("alpha"), task.id(), null, true, 2);
            try {
                assertEquals(List.of("task.accepted"), types(f.events.read(replacement, 0)));
            } finally {
                f.events.close(replacement);
            }
            var nativeShape = f.events.open(f.replacement("alpha"), old.id(), null, true);
            try {
                var accepted = f.events.read(nativeShape, 0).events().getFirst();
                var legacy = new java.util.LinkedHashMap<>(accepted.data());
                var processing = (Map<?, ?>) legacy.remove("processing");
                assertEquals("PROCESSING", processing.get("type"));
                assertEquals("Agent", processing.get("component_type"));
                assertEquals(Map.of("task_id", old.id(), "status", "QUEUED"), legacy);
            } finally {
                f.events.close(nativeShape);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void largeSequencesStayDecimalStringsAndSseTransmitsPersistedEnvelopeWithoutFlattening(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller("alpha");
            var task = f.submit(caller, "large_sequence", 2);
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            long high = 9007199254740992L;
            f.base.db.update(
                    "UPDATE agent_api_task SET event_seq=? WHERE task_id=?", high, task.id());
            f.base.store.output(run, event("text.delta", "unvalidated_preview"));
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            var hidden = f.events.open(caller, task.id(), task.id() + ":" + high, false, 2);
            try {
                var batch = f.events.read(hidden, high);
                assertEquals(List.of("task.completed"), types(batch));
                assertEquals(high + 2, batch.cursor());
                assertFalse(f.access.encode(batch).contains("unvalidated_preview"));
            } finally {
                f.events.close(hidden);
            }
            var sub = f.events.open(caller, task.id(), task.id() + ":" + high, true, 2);
            var database = new org.streamagent.gateway.http.DatabaseTasks();
            try {
                var frames =
                        new org.streamagent.gateway.api.ApiEventStreams(
                                        f.events,
                                        database,
                                        Duration.ofSeconds(5),
                                        Duration.ofSeconds(1))
                                .stream(sub).collectList().block(Duration.ofSeconds(5));
                assertNotNull(frames);
                assertEquals(3, frames.size());
                assertEquals("connected", frames.getFirst().comment());
                var preview = frames.get(1);
                assertEquals("task.preview", preview.event());
                assertEquals(task.id() + ":" + (high + 1), preview.id());
                assertEquals(Long.toString(high + 1), preview.data().get("sequence"));
                assertEquals(
                        "unvalidated_preview",
                        ((Map<?, ?>) preview.data().get("data")).get("delta"));
                assertFalse(preview.data().containsKey("delta"));
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE stream_id=?",
                                Integer.class,
                                sub.id()));
            } finally {
                f.events.close(sub);
                database.close();
            }
        }
    }
}
