package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.tools.ToolSettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class AgentTaskCommandsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static class Fixture extends ApiPlatformTest.Fixture {
        final ApiAccess.Principal caller;

        Fixture(String backend) throws Exception {
            super(backend);
            var settings =
                    new ToolSettings(
                            true, false, List.of("service_read"), 4, 3, 20000, 8000, 24000, "");
            ReflectionTestUtils.setField(access, "agentTasksEnabled", true);
            ReflectionTestUtils.setField(access, "toolSettings", settings);
            ReflectionTestUtils.setField(agents, "tools", settings);
            agents.create(
                    new AgentConfiguration.Configuration(
                            "service",
                            0,
                            "Service",
                            "Return JSON.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of("service_read"),
                            4,
                            0,
                            0),
                    "test");
            var schema =
                    ApiPlatformTest.JSON.readTree(
                            "{\"type\":\"object\",\"additionalProperties\":true}");
            access.registerAgentTask(
                    new ApiAccess.Capability("read.service", "1", "service", schema, schema, 120),
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            "service_read", "1", schema, schema))),
                    "test");
            access.save(
                    new ApiAccess.Client(
                            "service-client",
                            "Service",
                            "test",
                            true,
                            0,
                            Set.of("read.service@1", "generate.text@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            caller = access.authenticate(key("service-client").apiKey(), "tasks:create");
        }

        ApiTasks.Request readRequest() {
            return tasks.request(
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "read.service",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "hello"))),
                    2);
        }

        Map<String, Object> submit(String key) {
            return tasks.submit(caller, key, readRequest(), 2);
        }

        String run(String task) {
            return base.db.queryForObject(
                    "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        }

        String nativeRun() {
            var identity =
                    new org.streamagent.domain.security.SessionSecurity.Identity(
                            "native-tenant",
                            "user",
                            Set.of("runs:read", "runs:execute", "runs:cancel"),
                            Map.of(),
                            System.currentTimeMillis() + 60000);
            var credentials = base.store.create(UUID.randomUUID().toString(), identity, "generate");
            var binding =
                    base.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            try {
                return base.store
                        .accept(binding, DurableStoreTest.command(1, "native"), identity)
                        .runId();
            } finally {
                base.store.detach(binding);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void protocolsAndIdempotencyNamespacesRemainSeparate(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            String legacy =
                    (String) f.tasks.submit(f.caller, "v2.create:same", f.request()).get("id");
            String modern = (String) f.submit("same").get("id");
            assertNotEquals(legacy, modern);
            assertEquals(modern, f.submit("same").get("id"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.view(f.caller, modern)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.view(f.caller, legacy, 2)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.cancel(f.caller, modern)).status);
            assertThrows(
                    ApiProblem.class,
                    () -> f.tasks.submit(f.caller, "wrong-version", f.readRequest()));
            assertThrows(
                    ApiProblem.class,
                    () -> f.tasks.submit(f.caller, "wrong-version", f.request(), 2));
            assertEquals(
                    2,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(1, f.access.capabilities(f.access.client("service-client")).size());
            assertEquals(1, f.access.capabilities(f.access.client("service-client"), 2).size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentCancelReplaysOneDurableCommandAcrossCredentialRotation(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var task = f.submit("cancel");
            String id = (String) task.get("id");
            long revision = ((Number) task.get("revision")).longValue();
            var futures = new ArrayList<Future<Map<String, Object>>>();
            for (int i = 0; i < 6; i++)
                futures.add(
                        executor.submit(
                                () -> f.tasks.cancel(f.caller, id, revision, "cancel-command", 2)));
            var commands = new HashSet<String>();
            for (var result : futures)
                commands.add((String) result.get(15, TimeUnit.SECONDS).get("command_id"));
            assertEquals(1, commands.size());
            assertEquals("CANCELLED", f.tasks.view(f.caller, id, 2).get("status"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_command WHERE task_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.cancelled'",
                            Integer.class,
                            id));
            var rotated = f.access.authenticate(f.key("service-client").apiKey(), "tasks:cancel");
            f.access.revoke("service-client", f.caller.keyId(), "test");
            assertEquals(
                    commands.iterator().next(),
                    f.tasks.cancel(rotated, id, revision, "cancel-command", 2).get("command_id"));
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.cancel(
                                                    f.caller, id, revision, "cancel-command", 2))
                            .status);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.cancel(
                                                    rotated, id, revision + 1, "cancel-command", 2))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cancelUsesCurrentRevisionAndDatabaseDeadlineUnderTheExecutionLock(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var task = f.submit("revision");
            String id = (String) task.get("id");
            long stale = ((Number) task.get("revision")).longValue();
            var run = f.base.store.claim(f.run(id), "worker", 60000);
            assertNotNull(run);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.cancel(f.caller, id, stale, "cancel-stale", 2))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_command WHERE task_id=?",
                            Integer.class,
                            id));
            long current = ((Number) f.tasks.view(f.caller, id, 2).get("revision")).longValue();
            f.base.db.update(
                    "UPDATE agent_api_task SET deadline=? WHERE task_id=?",
                    f.base.store.now() - 1,
                    id);
            f.tasks.cancel(f.caller, id, current, "cancel-expired", 2);
            assertEquals("EXPIRED", f.tasks.view(f.caller, id, 2).get("status"));
            assertFalse(f.base.store.active(run));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.cancelled'",
                            Integer.class,
                            id));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.expired'",
                            Integer.class,
                            id));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledWorkerLeavesAgentTasksQueuedAndDoesNotRecoverTheirLease(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String id = (String) f.submit("worker").get("id");
            String run = f.run(id);
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertNull(f.base.store.claim(run, "disabled", 60000));
            assertEquals("CREATED", f.base.store.run(run).status());
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", true);
            assertNotNull(f.base.store.claim(run, "enabled", 60000));
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    f.base.store.now() - 1,
                    run);
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("RUNNING", f.base.store.run(run).status());
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", true);
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("CREATED", f.base.store.run(run).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledAgentTaskProtocolCannotBlockOlderTenantQueuePositions(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String v2 = f.run((String) f.submit("old-v2").get("id"));
            String unknownTask = (String) f.submit("future-protocol").get("id"),
                    unknown = f.run(unknownTask);
            String v1 = f.run((String) f.tasks.submit(f.caller, "new-v1", f.request()).get("id"));
            String nativeRun = f.nativeRun();
            f.base.db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", unknown);
            f.base.db.update("UPDATE agent_run SET created_at=2 WHERE run_id=?", v2);
            f.base.db.update(
                    "UPDATE agent_api_task SET protocol_version=99 WHERE task_id=?", unknownTask);
            var governance =
                    (org.streamagent.domain.security.TenantGovernance)
                            ReflectionTestUtils.getField(f.base.store, "governance");
            assertTrue(
                    governance.candidates(f.base.store.now()).contains(unknown),
                    "legacy governance entry point retains its unfiltered behavior");
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertEquals(
                    Set.of(v1, nativeRun),
                    new HashSet<>(f.base.store.candidates()),
                    "filter protocol before per-tenant ROW_NUMBER");
            assertNull(f.base.store.claim(v2, "v1-only", 60000));
            assertNull(f.base.store.claim(unknown, "v1-only", 60000));
            assertNotNull(f.base.store.claim(v1, "v1-only", 60000));
            assertNotNull(f.base.store.claim(nativeRun, "v1-only", 60000));
            assertEquals("CREATED", f.base.store.run(v2).status());
            assertEquals("CREATED", f.base.store.run(unknown).status());
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", true);
            assertEquals(
                    List.of(v2),
                    f.base.store.candidates(),
                    "an enabled worker still excludes unknown protocols");
            assertNotNull(f.base.store.claim(v2, "v2-enabled", 60000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledAgentTaskProtocolIsFilteredBeforeUngovernedCandidateLimit(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var client = f.access.client(f.caller.clientId());
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            client.enabled(),
                            client.revision(),
                            client.grants(),
                            client.scopes(),
                            64,
                            client.maxRunning(),
                            client.requestsPerMinute(),
                            client.dailyTokens(),
                            client.maxTaskSeconds()),
                    "test");
            var blocked = new HashSet<String>();
            for (int i = 0; i < 32; i++) {
                String run = f.run((String) f.submit("queued-v2-" + i).get("id"));
                blocked.add(run);
                f.base.db.update("UPDATE agent_run SET created_at=? WHERE run_id=?", i + 2, run);
            }
            String unknownTask = (String) f.submit("unknown").get("id"),
                    unknown = f.run(unknownTask);
            f.base.db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", unknown);
            f.base.db.update(
                    "UPDATE agent_api_task SET protocol_version=99 WHERE task_id=?", unknownTask);
            String v1 = f.run((String) f.tasks.submit(f.caller, "new-v1", f.request()).get("id"));
            String nativeRun = f.nativeRun();
            ReflectionTestUtils.setField(f.base.store, "governance", null);
            assertEquals(
                    blocked,
                    new HashSet<>(f.base.store.candidates()),
                    "unknown protocol is excluded even when v2 is enabled");
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertEquals(
                    Set.of(v1, nativeRun),
                    new HashSet<>(f.base.store.candidates()),
                    "32 unsupported runs must not fill the candidate page");
            assertNotNull(f.base.store.claim(v1, "v1-only", 60000));
            assertNotNull(f.base.store.claim(nativeRun, "v1-only", 60000));
            for (String run : blocked) assertEquals("CREATED", f.base.store.run(run).status());
            assertEquals("CREATED", f.base.store.run(unknown).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void workerWithoutApplicationApiLeavesApiWorkForCompatibleNodes(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String run = f.run((String) f.submit("api-disabled").get("id"));
            ReflectionTestUtils.setField(f.base.store, "apiTasks", null);
            assertFalse(f.base.store.candidates().contains(run));
            ReflectionTestUtils.setField(f.base.store, "governance", null);
            assertFalse(f.base.store.candidates().contains(run));
            assertNull(f.base.store.claim(run, "no-api", 60000));
            assertEquals("CREATED", f.base.store.run(run).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void requiredFeaturesAndDeadlineParticipateInCanonicalRequestIdentity(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var body =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "read.service",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of(),
                                    "required_features",
                                    List.of("tool_progress", "read_only_tools"),
                                    "deadline_seconds",
                                    100));
            String id =
                    (String)
                            f.tasks
                                    .submit(f.caller, "identity", f.tasks.request(body, 2), 2)
                                    .get("id");
            var reordered = body.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) reordered)
                    .set(
                            "required_features",
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of("read_only_tools", "tool_progress")));
            assertEquals(
                    id,
                    f.tasks
                            .submit(f.caller, "identity", f.tasks.request(reordered, 2), 2)
                            .get("id"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) reordered)
                    .put("deadline_seconds", 90);
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.submit(
                                                    f.caller,
                                                    "identity",
                                                    f.tasks.request(reordered, 2),
                                                    2))
                            .status);
            ((com.fasterxml.jackson.databind.node.ObjectNode) reordered)
                    .put("deadline_seconds", 121);
            assertEquals(
                    422,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.submit(
                                                    f.caller,
                                                    "excess",
                                                    f.tasks.request(reordered, 2),
                                                    2))
                            .status);
        }
    }
}
