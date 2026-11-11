package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ExecutionBindingsTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static class Fixture extends ExecutionTasksTest.Fixture {
        final ExecutionBindings bindings;
        final ExecutionTasks boundTasks;

        Fixture() throws Exception {
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            bindings =
                    new ExecutionBindings(
                            base.db,
                            access,
                            definitions,
                            governance,
                            new AdminAudit(base.db, JSON));
            boundTasks =
                    new ExecutionTasks(
                            base.db,
                            access,
                            definitions,
                            flows,
                            engine,
                            base.store,
                            governance,
                            JSON,
                            bindings);
            ReflectionTestUtils.setField(boundTasks, "multiAgentEnabled", true);
            ReflectionTestUtils.setField(bindings, "multiAgentEnabled", true);
            publish(single("1"));
            publish(single("2"));
        }

        ExecutionBindings.Binding save(
                String name, long revision, String version, boolean enabled) {
            return bindings.save("alpha", name, revision, "answer", version, enabled, "fixture");
        }

        ExecutionTasks.Request binding(String name, String text) {
            return new ExecutionTasks.Request(
                    null, null, JSON.valueToTree(Map.of("text", text)), null, name);
        }

        Map<String, Object> submit(String key, String name, String text) {
            return boundTasks.submit(caller, key, binding(name, text), ApiWorkflowsTest.PARENT);
        }

        String frozen(String task) {
            return base.db.queryForObject(
                    "SELECT execution_definition_json FROM agent_api_workflow WHERE workflow_id=?",
                    String.class,
                    task);
        }

        void leafGrants(Set<String> grants) {
            var client = access.client("alpha");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            client.enabled(),
                            client.revision(),
                            grants,
                            client.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
        }
    }

    record LegacyRequest(
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            JsonNode businessReference) {}

    static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var result = JSON.createObjectNode();
            var names = new TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(node.get(name)));
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            node.forEach(value -> result.add(canonical(value)));
            return result;
        }
        return node;
    }

    @Test
    void switchingAndRollbackOnlySelectNewCommandsWhileOldSnapshotsAndReplayStayFrozen()
            throws Exception {
        try (var f = new Fixture()) {
            var initial = f.save("production", 0, "1", true);
            assertEquals(1, initial.revision());
            var first = f.submit("one", "production", "hello");
            String id = (String) first.get("id"), frozen = f.frozen(id);
            f.save("production", 1, "2", true);
            var second = f.submit("two", "production", "hello");
            assertEquals("2", second.get("capability_version"));
            assertNotEquals(id, second.get("id"));
            assertEquals(id, f.submit("one", "production", "hello").get("id"));
            assertEquals("1", f.submit("one", "production", "hello").get("capability_version"));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.submit("one", "production", "changed"))
                            .code);
            assertEquals(frozen, f.frozen(id));
            // A rollback is another CAS selection, and does not dispatch a task.
            int parents = f.count("agent_api_workflow");
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.save("production", 1, "1", true)).code);
            var rollback = f.save("production", 2, "1", true);
            assertEquals(3, rollback.revision());
            assertEquals(parents, f.count("agent_api_workflow"));
            assertEquals("1", f.submit("three", "production", "hello").get("capability_version"));
            assertEquals(
                    List.of("1", "2", "1"),
                    f.bindings.history("alpha", "production", 100, null).items().stream()
                            .map(ExecutionBindings.History::capabilityVersion)
                            .toList());
            assertEquals(
                    List.of(3L, 2L, 1L),
                    f.bindings.history("alpha", "production", 100, null).items().stream()
                            .map(ExecutionBindings.History::revision)
                            .toList());
        }
    }

    @Test
    void disablingAndRevokingTheBindingNeverChangeAnAlreadyAcceptedCommand() throws Exception {
        try (var f = new Fixture()) {
            f.save("production", 0, "1", true);
            String id = (String) f.submit("same", "production", "hello").get("id");
            String frozen = f.frozen(id);
            f.save("production", 1, "2", false);
            assertEquals(id, f.submit("same", "production", "hello").get("id"));
            assertEquals(
                    "EXECUTION_BINDING_DISABLED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.submit("different", "production", "hello"))
                            .code);
            // The accepted task follows its frozen publication, not the now-disabled selector.
            f.flows.scan();
            f.complete(id, "result", "{\"answer\":\"finished\"}");
            f.flows.scan();
            assertEquals("COMPLETED", f.boundTasks.view(f.caller, id).get("status"));
            assertEquals(frozen, f.frozen(id));
            f.revokeTop();
            assertEquals(id, f.submit("same", "production", "hello").get("id"));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.boundTasks.submit(
                                                    f.caller,
                                                    "same",
                                                    f.request("answer", "1", "hello"),
                                                    ""))
                            .code);
        }
    }

    @Test
    void bindingsRequireBothTopAndLeafAuthorityAndCanStillBeDisabledAfterRevocation()
            throws Exception {
        try (var f = new Fixture()) {
            f.save("production", 0, "1", true);
            f.revokeTop();
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(ApiProblem.class, () -> f.save("production", 1, "2", true)).code);
            assertThrows(
                    ApiProblem.class,
                    () -> f.bindings.resolve(f.access.client("alpha"), "production"));
            assertTrue(
                    f.bindings.publicPage(f.access.client("alpha"), 100, null).items().isEmpty());
            assertFalse(f.save("production", 1, "1", false).enabled());
            assertEquals(2, f.count("agent_execution_binding_history"));
            f.definitions.saveGrants(
                    "alpha",
                    f.definitions.grants("alpha").revision(),
                    Set.of("answer@1", "answer@2"));
            f.leafGrants(Set.of());
            assertThrows(ApiProblem.class, () -> f.save("production", 2, "1", true));
            assertFalse(f.save("production", 2, "1", false).enabled());
            f.leafGrants(Set.of("generate.text@1"));
            f.definitions.enable("answer", "1", false);
            assertEquals(
                    "EXECUTION_DEFINITION_NOT_FOUND",
                    assertThrows(ApiProblem.class, () -> f.save("production", 3, "1", true)).code);
            assertFalse(f.save("production", 3, "1", false).enabled());
            assertEquals(Set.of("answer@1", "answer@2"), f.definitions.grants("alpha").grants());
        }
    }

    @Test
    void concurrentCasUpdatesHaveOneWinnerAndAppendOnlyOneHistoryEntry() throws Exception {
        try (var f = new Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.save("production", 0, "1", true);
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < 6; i++)
                futures.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    try {
                                        f.save("production", 1, "2", true);
                                        return "saved";
                                    } catch (ApiProblem failure) {
                                        return failure.code;
                                    }
                                }));
            start.countDown();
            var outcomes = new ArrayList<String>();
            for (var future : futures) outcomes.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(1, Collections.frequency(outcomes, "saved"));
            assertEquals(5, Collections.frequency(outcomes, "REVISION_CONFLICT"));
            assertEquals(2, f.bindings.view("alpha", "production").revision());
            assertEquals(2, f.count("agent_execution_binding_history"));
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='execution_binding_saved'",
                            Integer.class));
        }
    }

    @Test
    void rollbackAndAuditFailureLeaveBindingHistoryAndAuditAtomic() throws Exception {
        try (var f = new Fixture()) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.save("production", 0, "1", true);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(0, f.count("agent_execution_binding"));
            assertEquals(0, f.count("agent_execution_binding_history"));
            f.save("production", 0, "1", true);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.save("production", 1, "2", true);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.bindings.save(
                                    "alpha",
                                    "production",
                                    1,
                                    "answer",
                                    "2",
                                    true,
                                    "x".repeat(129)));
            assertEquals(1, f.bindings.view("alpha", "production").revision());
            assertEquals("1", f.bindings.view("alpha", "production").capabilityVersion());
            assertEquals(1, f.count("agent_execution_binding_history"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='execution_binding_saved'",
                            Integer.class));
        }
    }

    @Test
    void applicationIsolationAndScopedCursorsPreventUsingAnotherApplicationsSelection()
            throws Exception {
        try (var f = new Fixture()) {
            f.save("production", 0, "1", true);
            f.save("test", 0, "1", true);
            f.client("beta");
            assertEquals(
                    "EXECUTION_BINDING_NOT_FOUND",
                    assertThrows(ApiProblem.class, () -> f.bindings.view("beta", "production"))
                            .code);
            assertThrows(
                    ApiProblem.class,
                    () -> f.bindings.save("beta", "production", 0, "answer", "2", true, "fixture"));
            f.definitions.saveGrants("beta", 0, Set.of("answer@2"));
            f.bindings.save("beta", "production", 0, "answer", "2", true, "fixture");
            assertEquals(
                    "1",
                    f.bindings
                            .resolve(f.access.client("alpha"), "production")
                            .publication()
                            .version());
            assertEquals(
                    "2",
                    f.bindings
                            .resolve(f.access.client("beta"), "production")
                            .publication()
                            .version());
            var page = f.bindings.adminPage("alpha", 1, null);
            assertNotNull(page.nextCursor());
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.bindings.adminPage("beta", 1, page.nextCursor()))
                            .code);
            var publicPage = f.bindings.publicPage(f.access.client("alpha"), 1, null);
            assertNotNull(publicPage.nextCursor());
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.bindings.publicPage(
                                                    f.access.client("beta"),
                                                    1,
                                                    publicPage.nextCursor()))
                            .code);
        }
    }

    @Test
    void bindingLimitsAndHistoryPagesAreBoundedAndPublicPagesFilterBeforePagination()
            throws Exception {
        try (var f = new Fixture()) {
            f.save("a-disabled", 0, "1", false);
            f.save("b-hidden", 0, "2", true);
            for (int i = 0; i < 62; i++)
                f.save(String.format(Locale.ROOT, "live-%02d", i), 0, "1", true);
            assertEquals(
                    "EXECUTION_BINDING_LIMIT",
                    assertThrows(ApiProblem.class, () -> f.save("overflow", 0, "1", false)).code);
            f.definitions.enable("answer", "2", false);
            var first = f.bindings.publicPage(f.access.client("alpha"), 3, null);
            assertEquals(3, first.items().size());
            assertNotNull(first.nextCursor());
            assertEquals("live-00", first.items().getFirst().get("name"));
            for (var item : first.items())
                assertEquals(
                        Set.of("name", "revision", "capability_id", "capability_version", "mode"),
                        item.keySet());
            assertEquals(
                    "live-03",
                    f.bindings
                            .publicPage(f.access.client("alpha"), 3, first.nextCursor())
                            .items()
                            .getFirst()
                            .get("name"));
            var names = new HashSet<String>();
            String cursor = null;
            do {
                var page = f.bindings.adminPage("alpha", 7, cursor);
                for (var item : page.items()) assertTrue(names.add(item.name()));
                cursor = page.nextCursor();
            } while (cursor != null);
            assertEquals(64, names.size());
            f.save("live-00", 1, "1", false);
            f.save("live-00", 2, "1", true);
            var history = f.bindings.history("alpha", "live-00", 2, null);
            assertEquals(
                    List.of(3L, 2L),
                    history.items().stream().map(ExecutionBindings.History::revision).toList());
            var last = f.bindings.history("alpha", "live-00", 2, history.nextCursor());
            assertEquals(1, last.items().getFirst().revision());
            assertNull(last.nextCursor());
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.bindings.history(
                                                    "alpha", "live-01", 2, history.nextCursor()))
                            .code);
            for (int limit : List.of(0, 101)) {
                assertEquals(
                        "INVALID_PAGE_LIMIT",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.bindings.adminPage("alpha", limit, null))
                                .code);
                assertEquals(
                        "INVALID_PAGE_LIMIT",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.bindings.publicPage(
                                                        f.access.client("alpha"), limit, null))
                                .code);
                assertEquals(
                        "INVALID_PAGE_LIMIT",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.bindings.history("alpha", "live-00", limit, null))
                                .code);
            }
        }
    }

    @Test
    void selectorValidationIsExclusiveAndLegacySerializationAndFingerprintDoNotDrift()
            throws Exception {
        try (var f = new Fixture()) {
            var request = f.request("answer", "1", "hello");
            var legacy =
                    new LegacyRequest("answer", "1", request.input(), request.businessReference());
            assertEquals(JSON.valueToTree(legacy), JSON.valueToTree(request));
            assertFalse(JSON.valueToTree(request).has("capabilityBinding"));
            var parsed =
                    f.boundTasks.request(
                            JSON.valueToTree(
                                    Map.of(
                                            "capability_id",
                                            "answer",
                                            "capability_version",
                                            "1",
                                            "input",
                                            Map.of("text", "hello"))));
            assertEquals(JSON.valueToTree(request), JSON.valueToTree(parsed));
            String id = (String) f.boundTasks.submit(f.caller, "legacy", parsed, "").get("id");
            assertEquals(
                    ApiAccess.hash(canonical(JSON.valueToTree(legacy)).toString()),
                    f.base.db.queryForObject(
                            "SELECT request_hash FROM agent_api_workflow WHERE workflow_id=?",
                            String.class,
                            id));
            for (String invalid : List.of("", "Production", "-bad", "a/b", "a".repeat(65)))
                assertEquals(
                        "INVALID_EXECUTION_BINDING",
                        assertThrows(ApiProblem.class, () -> f.binding(invalid, "hello")).code);
            for (String body :
                    List.of(
                            "{\"input\":{}}",
                            "{\"capability_binding\":null,\"input\":{}}",
                            "{\"capability_binding\":2,\"input\":{}}",
                            "{\"capability_binding\":\"production\",\"capability_id\":null,\"input\":{}}",
                            "{\"capability_binding\":\"production\",\"capability_version\":\"1\",\"input\":{}}",
                            "{\"capability_id\":\"answer\",\"capability_version\":\"1\",\"capability_binding\":\"production\",\"input\":{}}")) {
                var parsedBody = JSON.readTree(body);
                assertEquals(
                        "INVALID_REQUEST",
                        assertThrows(ApiProblem.class, () -> f.boundTasks.request(parsedBody))
                                .code);
            }
            assertEquals(
                    "INVALID_REQUEST",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            new ExecutionTasks.Request(
                                                    "answer",
                                                    "1",
                                                    request.input(),
                                                    null,
                                                    "production"))
                            .code);
            assertEquals(
                    "INVALID_REVISION",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.save("production", 9007199254740991L, "1", false))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void storedClientIdentityIsUsedForBindingsHistoryAuditAndTenantLocks(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var audit = new AdminAudit(f.base.db, JSON);
            var definitions =
                    new ExecutionDefinitions(f.base.db, f.access, governance, JSON, audit);
            var bindings =
                    new ExecutionBindings(f.base.db, f.access, definitions, governance, audit);
            var leaf = f.access.definition("generate.text", "1", true).capability();
            definitions.register(
                    new ExecutionDefinitions.Publication(
                            "answer",
                            "1",
                            ExecutionDefinitions.Mode.SINGLE_AGENT,
                            leaf.inputSchema(),
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                            new ExecutionDefinitions.Single(
                                    new ExecutionDefinitions.CapabilityRef("generate.text", "1")),
                            null,
                            null));
            definitions.saveGrants("alpha", 0, Set.of("answer@1"));
            String lookup = backend.equals("h2") ? "alpha" : "ALPHA";
            assertEquals(
                    "alpha",
                    bindings.save(lookup, "production", 0, "answer", "1", true, "fixture")
                            .clientId());
            assertEquals("alpha", bindings.view(lookup, "production").clientId());
            assertEquals(
                    "alpha",
                    bindings.history(lookup, "production", 100, null)
                            .items()
                            .getFirst()
                            .clientId());
            assertEquals(
                    "api:alpha",
                    f.base.db.queryForObject(
                            "SELECT tenant_id FROM agent_admin_audit WHERE"
                                    + " action_name='execution_binding_saved'",
                            String.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id='api:ALPHA'",
                            Integer.class));
            assertEquals(
                    "INVALID_EXECUTION_BINDING",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            bindings.save(
                                                    lookup,
                                                    "Production",
                                                    0,
                                                    "answer",
                                                    "1",
                                                    true,
                                                    "fixture"))
                            .code);
            if (backend.equals("h2")) {
                f.client("ALPHA");
                definitions.saveGrants("ALPHA", 0, Set.of("answer@1"));
                bindings.save("ALPHA", "production", 0, "answer", "1", false, "fixture");
                assertTrue(bindings.view("alpha", "production").enabled());
                assertFalse(bindings.view("ALPHA", "production").enabled());
            }
        }
    }

    private static final class TestDatabase extends DatabaseTasks implements AutoCloseable {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebFlux
    static class HttpConfiguration {}

    @Test
    void publicHttpDirectoryAndBindingSubmissionEnforceScopesAndPreserveIdempotency()
            throws Exception {
        try (var f = new Fixture();
                var database = new TestDatabase();
                var context = new AnnotationConfigApplicationContext()) {
            f.save("production", 0, "1", true);
            var controller =
                    new ExecutionApiController(
                            database,
                            f.access,
                            f.definitions,
                            f.boundTasks,
                            new ApiTransport(false));
            context.register(HttpConfiguration.class);
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(context);
            context.registerBean(ExecutionBindings.class, () -> f.bindings);
            context.registerBean(ExecutionTaskEvents.class, () -> mock(ExecutionTaskEvents.class));
            context.registerBean(ApiEventStreams.class, () -> mock(ApiEventStreams.class));
            context.registerBean(
                    org.streamagent.domain.access.ExecutionInteractions.class,
                    () -> mock(org.streamagent.domain.access.ExecutionInteractions.class));
            context.registerBean(ExecutionApiController.class, () -> controller);
            context.registerBean(ApiProblems.class);
            context.refresh();
            var http =
                    WebTestClient.bindToApplicationContext(context)
                            .configureClient()
                            .baseUrl("https://example.test")
                            .responseTimeout(Duration.ofSeconds(5))
                            .build();
            String key = f.credential.apiKey();
            http.get()
                    .uri("/api/v3/bindings")
                    .header("X-API-Key", key)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items[0].name")
                    .isEqualTo("production")
                    .jsonPath("$.items[0].capability_version")
                    .isEqualTo("1")
                    .jsonPath("$.items[0].clientId")
                    .doesNotExist()
                    .jsonPath("$.items[0].enabled")
                    .doesNotExist();
            String createOnly =
                    f.access
                            .issue(
                                    "alpha",
                                    new ApiAccess.KeyRequest(
                                            Set.of("tasks:create"),
                                            System.currentTimeMillis() + 3600000),
                                    "fixture")
                            .apiKey();
            http.get()
                    .uri("/api/v3/bindings")
                    .header("X-API-Key", createOnly)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            http.get()
                    .uri("/api/v3/bindings")
                    .header("X-API-Key", key)
                    .header("Authorization", "Bearer unwanted")
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            var body = Map.of("capability_binding", "production", "input", Map.of("text", "hello"));
            var accepted =
                    http.post()
                            .uri("/api/v3/tasks")
                            .header("X-API-Key", key)
                            .header("Idempotency-Key", "http-one")
                            .bodyValue(body)
                            .exchange()
                            .expectStatus()
                            .isAccepted()
                            .expectBody()
                            .returnResult();
            String id = JSON.readTree(accepted.getResponseBody()).path("id").asText();
            f.save("production", 1, "2", true);
            http.post()
                    .uri("/api/v3/tasks")
                    .header("X-API-Key", key)
                    .header("Idempotency-Key", "http-one")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isAccepted()
                    .expectBody()
                    .jsonPath("$.id")
                    .isEqualTo(id)
                    .jsonPath("$.capability_version")
                    .isEqualTo("1");
            http.post()
                    .uri("/api/v3/tasks")
                    .header("X-API-Key", key)
                    .header("Idempotency-Key", "http-two")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isAccepted()
                    .expectBody()
                    .jsonPath("$.capability_version")
                    .isEqualTo("2");
            var duplicate = (ObjectNode) JSON.valueToTree(body);
            duplicate.put("capability_id", "answer");
            duplicate.put("capability_version", "2");
            http.post()
                    .uri("/api/v3/tasks")
                    .header("X-API-Key", key)
                    .header("Idempotency-Key", "bad")
                    .bodyValue(duplicate)
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
        }
    }
}
