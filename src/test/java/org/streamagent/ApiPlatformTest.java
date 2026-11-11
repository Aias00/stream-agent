package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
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
import org.streamagent.domain.tools.ToolSettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ApiPlatformTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void databaseClockReturnsEpochWithoutJvmTimezoneReinterpretation(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            long before = System.currentTimeMillis(),
                    actual = f.store.now(),
                    after = System.currentTimeMillis();
            assertTrue(
                    actual >= before - 2000 && actual <= after + 2000,
                    "Database epoch differs from system clock: " + actual);
        }
    }

    static class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base;
        final ApiAccess access;
        final ApiTasks tasks;
        final AgentConfiguration agents;
        final ExecutionCatalog catalog;
        final ApiTaskEvents events;

        Fixture(String backend) throws Exception {
            base = new DurableStoreTest.Fixture(backend);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(base.db.getDataSource()));
            var security =
                    new SessionSecurity(
                            base.db, JSON, true, "", "", "", "", "tenant_id", "scope", false, true);
            var governance = new TenantGovernance(base.db, tx, true, 16, 1000000, 31000000);
            agents =
                    new AgentConfiguration(
                            base.db,
                            tx,
                            JSON,
                            new ModelSettings(),
                            new ToolSettings(false, false, List.of(), 1, 1, 20000, 8000, 24000, ""),
                            16000,
                            1,
                            0);
            agents.create(
                    new AgentConfiguration.Configuration(
                            "generate",
                            0,
                            "Generate",
                            "Return a JSON object.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            1,
                            0,
                            0),
                    "admin");
            var audit = new AdminAudit(base.db, JSON);
            access = new ApiAccess(base.db, JSON, agents, governance, audit, security, tx);
            catalog = new ExecutionCatalog(base.db, JSON, governance, new ModelSettings(), audit);
            ReflectionTestUtils.setField(access, "executionCatalog", catalog);
            tasks = new ApiTasks(access, base.db, JSON, base.store, governance);
            events = new ApiTaskEvents(access, tasks, base.db, base.store, tx, governance);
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
            var input =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":100}},\"required\":[\"text\"],\"additionalProperties\":false}");
            var output =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
            access.register(
                    new ApiAccess.Capability("generate.text", "1", "generate", input, output, 120),
                    "admin");
        }

        ApiAccess.Client client(String id) {
            return access.save(
                    new ApiAccess.Client(
                            id,
                            id,
                            "test",
                            true,
                            0,
                            Set.of("generate.text@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
        }

        ApiAccess.Issued key(String client) {
            return access.issue(
                    client,
                    new ApiAccess.KeyRequest(
                            ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                    "admin");
        }

        ApiTasks.Request request() {
            return tasks.request(
                    JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "generate.text",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "hello"))));
        }

        public void close() {
            base.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void keyAuthenticationIsIndependentOfJwtAndSecretsAreNeverListedOrAudited(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.client("alpha");
            var key = f.key("alpha");
            var principal = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals("alpha", principal.clientId());
            assertFalse(f.access.encode(f.access.keys("alpha")).contains(key.apiKey()));
            assertFalse(
                    f.base.db
                            .queryForList(
                                    "SELECT details_json FROM agent_admin_audit", String.class)
                            .toString()
                            .contains(key.apiKey()));
            assertNotEquals(
                    key.apiKey(),
                    f.base.db.queryForObject(
                            "SELECT secret_hash FROM agent_api_key WHERE key_id=?",
                            String.class,
                            key.credential().id()));
            assertFalse(key.toString().contains(key.apiKey()));
            f.access.revoke("alpha", key.credential().id(), "admin");
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(key.apiKey(), "tasks:create"))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void taskLifecycleUsesFencedRunsAndCrossApplicationAccessIsHidden(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            var a = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var b = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            var task = f.tasks.submit(a, "request-one", f.request());
            String id = (String) task.get("id");
            assertEquals("QUEUED", task.get("status"));
            assertEquals(id, f.tasks.submit(a, "request-one", f.request()).get("id"));
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(404, assertThrows(ApiProblem.class, () -> f.tasks.view(b, id)).status);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
            var claimed = f.base.store.claim(run, "worker", 60000);
            assertNotNull(claimed);
            f.base.store.complete(claimed, "{\"answer\":\"ok\"}");
            assertEquals("COMPLETED", f.tasks.view(a, id).get("status"));
            assertEquals(
                    "ok", ((JsonNode) f.tasks.result(a, id).get("data")).path("answer").asText());
            assertFalse(task.containsKey("session_id"));
            assertFalse(task.containsKey("resume_token"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void mismatchedPayloadAndInvalidOutputAreExplicitFailures(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.client("alpha");
            var a = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task = f.tasks.submit(a, "request", f.request());
            var changed =
                    new ApiTasks.Request(
                            "generate.text",
                            "1",
                            JSON.readTree("{\"text\":\"changed\"}"),
                            JSON.createObjectNode());
            assertEquals(
                    409,
                    assertThrows(ApiProblem.class, () -> f.tasks.submit(a, "request", changed))
                            .status);
            String id = (String) task.get("id"),
                    run =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    id);
            f.base.store.complete(f.base.store.claim(run, "worker", 60000), "not-json");
            assertEquals("FAILED", f.tasks.view(a, id).get("status"));
            assertEquals("RESULT_SCHEMA_INVALID", f.tasks.view(a, id).get("error"));
            assertEquals(422, assertThrows(ApiProblem.class, () -> f.tasks.result(a, id)).status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentRetriesAcrossRotatedKeysCreateOneTask(String backend) throws Exception {
        try (var f = new Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.client("alpha");
            var a = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var b = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++) {
                var p = i % 2 == 0 ? a : b;
                futures.add(
                        threads.submit(
                                () ->
                                        (String)
                                                f.tasks
                                                        .submit(p, "same-intent", f.request())
                                                        .get("id")));
            }
            var ids = new HashSet<String>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void capabilitySnapshotIsImmutableAndScopeAndRevocationAreEnforced(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var client = f.client("alpha");
            var key = f.key("alpha");
            var principal = f.access.authenticate(key.apiKey(), "tasks:create");
            var task = f.tasks.submit(principal, "snapshot", f.request());
            String id = (String) task.get("id"),
                    run =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    id);
            var original = f.agents.get("generate");
            f.agents.update(
                    new AgentConfiguration.Configuration(
                            original.id(),
                            original.revision(),
                            original.name(),
                            "new prompt",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            1,
                            0,
                            0),
                    "admin");
            String session = f.base.store.run(run).sessionId();
            try (var scope = f.agents.openForSession(session)) {
                assertTrue(
                        AgentConfiguration.current()
                                .systemPrompt()
                                .contains("Return a JSON object."));
            }
            var narrow =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:read"), System.currentTimeMillis() + 3600000),
                            "admin");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(narrow.apiKey(), "tasks:create"))
                            .status);
            f.access.enableCapability("generate.text", "1", false, "admin");
            assertNull(f.base.store.claim(run, "worker", 60000));
            assertEquals("CANCELLED", f.base.store.run(run).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cancellationAndQueueAndRateLimitsAreSharedByAllKeys(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var c = f.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            1,
                            1,
                            1000,
                            1000000,
                            120),
                    "admin");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            var task = f.tasks.submit(caller, "one", f.request());
            assertEquals(
                    429,
                    assertThrows(ApiProblem.class, () -> f.tasks.submit(caller, "two", f.request()))
                            .status);
            assertEquals(
                    "CANCELLED", f.tasks.cancel(caller, (String) task.get("id")).get("status"));
            f.base.db.update(
                    "UPDATE agent_api_client SET rate_window=?,rate_count=1000 WHERE"
                            + " client_id='alpha'",
                    f.base.store.now() / 60000);
            assertEquals(
                    429,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(key.apiKey(), "tasks:read"))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiryIsPersistedAndDoesNotChangeAlreadyCancelledTasks(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(caller, "expired", f.request()).get("id");
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", id);
            f.tasks.expire();
            assertEquals("EXPIRED", f.tasks.view(caller, id).get("status"));
            String cancelled = (String) f.tasks.submit(caller, "cancelled", f.request()).get("id");
            f.tasks.cancel(caller, cancelled);
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", cancelled);
            f.tasks.expire();
            assertEquals("CANCELLED", f.tasks.view(caller, cancelled).get("status"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentAuthenticationUsesLatestApplicationRateCounter(String backend) throws Exception {
        try (var f = new Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var c = f.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            16,
                            4,
                            1,
                            1000000,
                            120),
                    "admin");
            var first = f.key("alpha");
            var second = f.key("alpha");
            // Initialize the window; assertions allow an adjacent-minute boundary.
            f.base.db.update(
                    "UPDATE agent_api_client SET rate_window=?,rate_count=0 WHERE"
                            + " client_id='alpha'",
                    f.base.store.now() / 60000);
            var futures = new ArrayList<Future<Boolean>>();
            var start = new CountDownLatch(1);
            for (int i = 0; i < 8; i++) {
                String key = i % 2 == 0 ? first.apiKey() : second.apiKey();
                futures.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    try {
                                        f.access.authenticate(key, "tasks:read");
                                        return true;
                                    } catch (ApiProblem limited) {
                                        assertEquals(429, limited.status);
                                        return false;
                                    }
                                }));
            }
            start.countDown();
            int accepted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            // A boundary can legitimately admit one request in each adjacent minute.
            assertTrue(accepted >= 1 && accepted <= 2);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revokedAndExpiredCredentialsCannotSubmitAfterEarlierAuthentication(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.client("alpha");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            f.access.revoke("alpha", key.credential().id(), "admin");
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(caller, "revoked", f.request()))
                            .status);
            var expired = f.key("alpha");
            f.base.db.update(
                    "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?",
                    expired.credential().id());
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(expired.apiKey(), "tasks:read"))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publishedExecutionIsFrozenAndDisabledReferencesStopQueuedWork(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var binding =
                    f.catalog.save(
                            new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                                    "route-model", 0, "Model", true, "default", "original-model"),
                            "admin");
            var profile =
                    f.catalog.save(
                            new org.streamagent.domain.model.ExecutionSelection.ExecutionProfile(
                                    "bounded", 0, "Bounded", true, 30, 20, 10, 8000, 128, 10000),
                            "admin");
            var old = f.access.definition("generate.text", "1", true).capability();
            var published =
                    f.access.register(
                            new ApiAccess.Capability(
                                    old.id(),
                                    "2",
                                    old.agentId(),
                                    old.inputSchema(),
                                    old.resultSchema(),
                                    120,
                                    binding.id(),
                                    profile.id()),
                            "admin");
            var c = f.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            Set.of("generate.text@2"),
                            c.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
            var principal = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var request =
                    new ApiTasks.Request(
                            old.id(),
                            "2",
                            JSON.readTree("{\"text\":\"hello\"}"),
                            JSON.createObjectNode());
            var task = f.tasks.submit(principal, "frozen-execution", request);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            assertTrue(
                    ((Number) task.get("deadline")).longValue()
                                    - ((Number) task.get("created_at")).longValue()
                            <= 30000);
            f.catalog.save(
                    new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                            binding.id(),
                            binding.revision(),
                            binding.name(),
                            true,
                            "default",
                            "replacement-model"),
                    "admin");
            try (var scope = f.agents.openForSession(f.base.store.run(run).sessionId())) {
                assertEquals(
                        "original-model",
                        org.streamagent.domain.model.ExecutionSelection.current().model().model());
                assertEquals(128, AgentConfiguration.current().maxOutputTokens());
                assertEquals(
                        20,
                        org.streamagent.domain.model.ExecutionSelection.current()
                                .profile()
                                .generationSeconds());
            }
            assertNull(org.streamagent.domain.model.ExecutionSelection.current());
            assertEquals(
                    409,
                    assertThrows(ApiProblem.class, () -> f.catalog.save(binding, "admin")).status);
            assertEquals(
                    400,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.catalog.save(
                                                    new org.streamagent.domain.model
                                                            .ExecutionSelection.ModelBinding(
                                                            "bad", 0, "Bad", true, "unknown",
                                                            "model"),
                                                    "admin"))
                            .status);
            f.catalog.save(
                    new org.streamagent.domain.model.ExecutionSelection.ExecutionProfile(
                            profile.id(),
                            profile.revision(),
                            profile.name(),
                            false,
                            30,
                            20,
                            10,
                            8000,
                            128,
                            10000),
                    "admin");
            assertNull(f.base.store.claim(run, "worker", 60000));
            assertEquals("CANCELLED", f.base.store.run(run).status());
            assertEquals("original-model", published.modelBinding().model());
        }
    }

    @Test
    void transportRequiresTlsUnlessLoopbackExplicitlyAllowed() {
        var transport = new org.streamagent.gateway.api.ApiTransport(false);
        var request =
                org.springframework.mock.http.server.reactive.MockServerHttpRequest.get(
                                "http://localhost/api/v1/tasks")
                        .build();
        assertEquals(403, assertThrows(ApiProblem.class, () -> transport.require(request)).status);
        new org.streamagent.gateway.api.ApiTransport(true)
                .require(
                        org.springframework.mock.http.server.reactive.MockServerHttpRequest.get(
                                        "http://127.0.0.1/api/v1/tasks")
                                .remoteAddress(new java.net.InetSocketAddress("127.0.0.1", 1234))
                                .build());
    }
}
