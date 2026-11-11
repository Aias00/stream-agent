package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.access.ExecutionDefinitions.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ExecutionDefinitionsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final CapabilityRef LEAF = new CapabilityRef("generate.text", "1");

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static class Fixture extends ApiPlatformTest.Fixture {
        final ExecutionDefinitions definitions;

        Fixture(String backend) throws Exception {
            super(backend);
            definitions =
                    new ExecutionDefinitions(
                            base.db,
                            access,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            JSON,
                            new AdminAudit(base.db, JSON));
            client("alpha");
        }

        Publication single(String id) {
            var leaf = access.definition(LEAF.id(), LEAF.version(), true);
            return new Publication(
                    id,
                    "1",
                    Mode.SINGLE_AGENT,
                    leaf.capability().inputSchema(),
                    leaf.capability().resultSchema(),
                    new Limits(64000, 120, 1, 1),
                    new Single(LEAF),
                    null,
                    null);
        }

        Publication workflow(String id) throws Exception {
            var input =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"question\":{\"type\":\"string\"}},\"required\":[\"question\"],\"additionalProperties\":false}");
            var plan =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "answer",
                                            LEAF.id(),
                                            LEAF.version(),
                                            JSON.createObjectNode(),
                                            List.of(),
                                            List.of())),
                            "answer",
                            1,
                            64000,
                            120,
                            JSON.createObjectNode());
            return new Publication(
                    id,
                    "1",
                    Mode.WORKFLOW,
                    input,
                    single("unused").resultSchema(),
                    new Limits(64000, 120, 1, 1),
                    null,
                    new Workflow(plan, List.of(new InputBinding("answer", "text", "/question"))),
                    null);
        }

        Publication multi(String id) {
            access.register(
                    new ApiAccess.Capability(
                            "plan",
                            "1",
                            "generate",
                            DynamicProtocol.inputSchema(),
                            DynamicProtocol.decisionSchema(),
                            120),
                    "test");
            return new Publication(
                    id,
                    "1",
                    Mode.MULTI_AGENT,
                    single("unused").inputSchema(),
                    single("unused").resultSchema(),
                    new Limits(192000, 120, 1, 3),
                    null,
                    null,
                    new MultiAgent(
                            new CapabilityRef("plan", "1"),
                            List.of(new Member("writer", "Write an answer", LEAF, "/answer")),
                            2));
        }

        ApiAccess.Client current() {
            return access.client("alpha");
        }

        void leafGrants(Set<String> values) {
            var c = current();
            access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            c.enabled(),
                            c.revision(),
                            values,
                            c.scopes(),
                            c.maxPending(),
                            c.maxRunning(),
                            c.requestsPerMinute(),
                            c.dailyTokens(),
                            c.maxTaskSeconds()),
                    "test");
        }

        void grant(String... values) {
            var old = definitions.grants("alpha");
            definitions.saveGrants("alpha", old.revision(), Set.of(values), "test");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void immutableVersionsFreezeLeafSchemasAndDoNotChangeOldLeafCatalog(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var publication = f.single("answer");
            var frozen = f.definitions.register(publication, "test");
            assertEquals(
                    "EXECUTION_VERSION_EXISTS",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(publication)).code);
            ((ObjectNode) publication.inputSchema()).put("title", "mutated");
            ((ObjectNode) frozen.leaf(LEAF).capability().resultSchema()).put("title", "mutated");
            var loaded = f.definitions.definition("answer", "1", true);
            assertEquals(frozen.definitionHash(), loaded.definitionHash());
            assertFalse(loaded.publication().inputSchema().has("title"));
            assertFalse(loaded.leaf(LEAF).capability().resultSchema().has("title"));
            assertEquals(1, f.access.capabilities(f.current()).size());
            assertEquals(
                    "generate.text",
                    f.access.capabilities(f.current()).getFirst().capability().id());
            assertEquals(frozen, JSON.readValue(JSON.writeValueAsString(frozen), Definition.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void topLevelAndLeafGrantsIntersectWhileKeyRotationDoesNotRevokeExecution(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var definition = f.definitions.register(f.single("answer"));
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.requireAuthorized(
                                                    f.current(), "answer", "1"))
                            .code);
            f.grant("answer@1");
            assertEquals(
                    definition.definitionHash(),
                    f.definitions.requireAuthorized(f.current(), "answer", "1").definitionHash());
            var key = f.key("alpha");
            f.access.revoke("alpha", key.credential().id(), "test");
            assertDoesNotThrow(() -> f.definitions.requireActive(f.current(), definition));
            f.leafGrants(Set.of());
            assertEquals(
                    "CAPABILITY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.leafGrants(Set.of("generate.text@1"));
            f.grant();
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.grant("answer@1");
            f.definitions.enable("answer", "1", false, "test");
            assertEquals(
                    "EXECUTION_DEFINITION_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.definitions.enable("answer", "1", true);
            f.access.enableCapability("generate.text", "1", false, "test");
            assertThrows(
                    ApiProblem.class, () -> f.definitions.requireActive(f.current(), definition));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentGrantUpdatesUseIndependentCasAndRollbackAtomically(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.definitions.register(f.single("one"));
            f.definitions.register(f.single("two"));
            var clientBefore = f.current();
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<Boolean>>();
            for (String value : List.of("one@1", "two@1"))
                results.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    try {
                                        f.definitions.saveGrants("alpha", 0, Set.of(value));
                                        return true;
                                    } catch (ApiProblem failure) {
                                        assertEquals("REVISION_CONFLICT", failure.code);
                                        return false;
                                    }
                                }));
            start.countDown();
            int success = 0;
            for (var result : results) if (result.get(10, TimeUnit.SECONDS)) success++;
            assertEquals(1, success);
            assertEquals(1, f.definitions.grants("alpha").revision());
            assertEquals(1, f.definitions.grants("alpha").grants().size());
            assertEquals(clientBefore, f.current());
            var before = f.definitions.grants("alpha");
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            tx.execute(
                    status -> {
                        f.definitions.saveGrants("alpha", before.revision(), Set.of());
                        status.setRollbackOnly();
                        return null;
                    });
            assertEquals(before, f.definitions.grants("alpha"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.definitions.saveGrants(
                                    "alpha", before.revision(), Set.of("missing@1")));
            assertEquals(before, f.definitions.grants("alpha"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicPaginationFiltersLeafAccessBeforeLimitAndDoesNotExposeSnapshots(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.definitions.register(f.single("one"));
            f.definitions.register(f.single("two"));
            f.definitions.register(f.single("three"));
            f.grant("one@1", "two@1", "three@1");
            var page = f.definitions.publicPage(f.current(), 1, null);
            assertEquals(1, page.items().size());
            assertNotNull(page.nextCursor());
            var next = f.definitions.publicPage(f.current(), 1, page.nextCursor());
            assertNotEquals(page.items().getFirst().get("id"), next.items().getFirst().get("id"));
            String encoded = JSON.writeValueAsString(page);
            for (String forbidden :
                    List.of("systemPrompt", "allowedTools", "modelBinding", "leaves", "agentId"))
                assertFalse(encoded.contains(forbidden), forbidden);
            f.client("beta");
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.publicPage(
                                                    f.access.client("beta"), 1, page.nextCursor()))
                            .code);
            assertEquals(
                    0, f.definitions.publicPage(f.access.client("beta"), 10, null).items().size());
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.adminPage(1, page.nextCursor()))
                            .code);
            f.leafGrants(Set.of());
            assertEquals(0, f.definitions.publicPage(f.current(), 1, null).items().size());
            assertEquals(3, f.definitions.adminPage(10, null).items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void workflowInputBindingsResolveWithoutMutatingPublicationAndPreserveBusinessReference(
            String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var publication = f.workflow("answer");
            var definition = f.definitions.register(publication);
            var input = JSON.readTree("{\"question\":\"hello\"}");
            var reference = JSON.readTree("{\"order\":\"123\"}");
            var plan = f.definitions.resolve(definition, input, reference);
            assertEquals("hello", plan.nodes().getFirst().input().path("text").asText());
            assertEquals(reference, plan.businessReference());
            assertTrue(publication.workflow().template().nodes().getFirst().input().isEmpty());
            ((ObjectNode) input).put("question", "changed");
            ((ObjectNode) reference).put("order", "changed");
            assertEquals("hello", plan.nodes().getFirst().input().path("text").asText());
            assertEquals("123", plan.businessReference().path("order").asText());
            var unknown =
                    new Publication(
                            "missing",
                            "1",
                            publication.mode(),
                            publication.inputSchema(),
                            publication.resultSchema(),
                            publication.limits(),
                            null,
                            new Workflow(
                                    publication.workflow().template(),
                                    List.of(new InputBinding("answer", "text", "/absent"))),
                            null);
            assertEquals(
                    "EXECUTION_BINDING_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.resolve(
                                                    f.definitions.register(unknown),
                                                    JSON.readTree("{\"question\":\"hi\"}"),
                                                    JSON.createObjectNode()))
                            .code);
            assertEquals(
                    "INPUT_SCHEMA_INVALID",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.resolve(
                                                    definition,
                                                    JSON.readTree(
                                                            "{\"question\":\""
                                                                    + "x".repeat(101)
                                                                    + "\"}"),
                                                    JSON.createObjectNode()))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void schemaBudgetAndModeContractsAreCheckedBeforeWriting(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var single = f.single("answer");
            var different =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"other\":{\"type\":\"string\"}}}");
            var changed =
                    new Publication(
                            single.id(),
                            single.version(),
                            single.mode(),
                            single.inputSchema(),
                            different,
                            single.limits(),
                            single.single(),
                            null,
                            null);
            assertEquals(
                    "EXECUTION_SCHEMA_MISMATCH",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(changed)).code);
            var budget =
                    new Publication(
                            single.id(),
                            single.version(),
                            single.mode(),
                            single.inputSchema(),
                            single.resultSchema(),
                            new Limits(63999, 120, 1, 1),
                            single.single(),
                            null,
                            null);
            assertEquals(
                    "EXECUTION_TOKEN_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(budget)).code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition", Integer.class));
            var workflow = f.workflow("workflow");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Publication(
                                    workflow.id(),
                                    workflow.version(),
                                    workflow.mode(),
                                    workflow.inputSchema(),
                                    workflow.resultSchema(),
                                    new Limits(64000, 120, 2, 1),
                                    null,
                                    workflow.workflow(),
                                    null));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void multiAgentRequiresExactPlannerProtocolAndEveryMemberGrant(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var publication = f.multi("team");
            var definition = f.definitions.register(publication);
            assertEquals(2, definition.leaves().size());
            f.grant("team@1");
            assertEquals(
                    "CAPABILITY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.definitions.requireActive(f.current(), definition))
                            .code);
            f.leafGrants(Set.of("generate.text@1", "plan@1"));
            assertDoesNotThrow(() -> f.definitions.requireActive(f.current(), definition));
            assertTrue(
                    f.definitions.publicPage(f.current(), 10, null).items().isEmpty(),
                    "disabled mode must not be advertised");
            ReflectionTestUtils.setField(f.definitions, "multiAgentEnabled", true);
            assertEquals(
                    "MULTI_AGENT",
                    f.definitions.publicPage(f.current(), 10, null).items().getFirst().get("mode"));
            ReflectionTestUtils.setField(f.definitions, "multiAgentEnabled", false);
            assertDoesNotThrow(
                    () -> f.definitions.requireActive(f.current(), definition),
                    "feature advertisement does not revoke accepted execution authority");
            var bad =
                    new Publication(
                            "bad",
                            "1",
                            Mode.MULTI_AGENT,
                            publication.inputSchema(),
                            publication.resultSchema(),
                            publication.limits(),
                            null,
                            null,
                            new MultiAgent(LEAF, publication.multiAgent().members(), 2));
            assertEquals(
                    "EXECUTION_PLANNER_INVALID",
                    assertThrows(ApiProblem.class, () -> f.definitions.register(bad)).code);
            assertEquals(
                    "EXECUTION_MODE_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.definitions.resolve(
                                                    definition,
                                                    JSON.readTree("{\"text\":\"hello\"}"),
                                                    JSON.createObjectNode()))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicationAndGrantWritesRespectOuterRollbackAndCanonicalIdentifiers(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            tx.execute(
                    status -> {
                        f.definitions.register(f.single("Answer"));
                        f.definitions.saveGrants("alpha", 0, Set.of("Answer@1"));
                        status.setRollbackOnly();
                        return null;
                    });
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_definition", Integer.class));
            assertEquals(0, f.definitions.grants("alpha").revision());
            f.definitions.register(f.single("Answer"));
            assertThrows(
                    ApiProblem.class,
                    () -> f.definitions.saveGrants("alpha", 0, Set.of("answer@1")));
            f.definitions.saveGrants("alpha", 0, Set.of("Answer@1"));
            assertDoesNotThrow(() -> f.definitions.requireAuthorized(f.current(), "Answer", "1"));
            assertFalse(
                    f.base.db
                            .queryForList(
                                    "SELECT details_json FROM agent_admin_audit", String.class)
                            .toString()
                            .contains("Return a JSON object"));
        }
    }

    @Test
    void strictAdminParserUsesCamelCaseAndRejectsUnknownFieldsCoercionAndAmbiguousModes()
            throws Exception {
        try (var f = new Fixture("h2")) {
            var expected = f.workflow("workflow");
            var body = JSON.valueToTree(expected);
            assertEquals(expected, f.definitions.request(body));
            var cases = new ArrayList<JsonNode>();
            var unknown = body.deepCopy();
            ((ObjectNode) unknown).put("agentId", "unsafe");
            cases.add(unknown);
            var nested = body.deepCopy();
            ((ObjectNode) nested.path("workflow").path("template").path("nodes").get(0))
                    .put("capability_id", "generate.text");
            cases.add(nested);
            var string = body.deepCopy();
            ((ObjectNode) string.path("limits")).put("maxTokens", "64000");
            cases.add(string);
            var fraction = body.deepCopy();
            ((ObjectNode) fraction.path("limits")).put("maxSteps", 1.2);
            cases.add(fraction);
            var zero = body.deepCopy();
            ((ObjectNode) zero.path("limits")).put("deadlineSeconds", 0);
            cases.add(zero);
            var nul = body.deepCopy();
            ((ObjectNode) nul.path("limits")).putNull("maxParallel");
            cases.add(nul);
            var duplicateMode = body.deepCopy();
            ((ObjectNode) duplicateMode).set("single", JSON.valueToTree(new Single(LEAF)));
            cases.add(duplicateMode);
            var reference = body.deepCopy();
            ((ObjectNode) reference.path("inputSchema"))
                    .put("$ref", "https://example.invalid/schema");
            cases.add(reference);
            for (var invalid : cases)
                assertEquals(
                        "INVALID_EXECUTION_DEFINITION",
                        assertThrows(ApiProblem.class, () -> f.definitions.request(invalid)).code);
        }
    }

    @Test
    void
            externalBindingsRejectStaticOrResultOverwriteUnknownNodesDuplicateTargetsAndInvalidPointers()
                    throws Exception {
        try (var f = new Fixture("h2")) {
            var workflow = f.workflow("answer").workflow();
            var plan = workflow.template();
            assertThrows(
                    ApiProblem.class,
                    () -> new Workflow(plan, List.of(new InputBinding("absent", "text", ""))));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Workflow(
                                    plan,
                                    List.of(
                                            new InputBinding("answer", "text", ""),
                                            new InputBinding("answer", "text", "/other"))));
            var staticPlan =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "answer",
                                            LEAF.id(),
                                            LEAF.version(),
                                            JSON.readTree("{\"text\":null}"),
                                            List.of(),
                                            List.of())),
                            "answer",
                            1,
                            64000,
                            120,
                            null);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Workflow(
                                    staticPlan, List.of(new InputBinding("answer", "text", ""))));
            var predecessor =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "first",
                                            LEAF.id(),
                                            LEAF.version(),
                                            JSON.readTree("{\"text\":\"hello\"}"),
                                            List.of(),
                                            List.of()),
                                    new WorkflowPlan.Node(
                                            "last",
                                            LEAF.id(),
                                            LEAF.version(),
                                            JSON.createObjectNode(),
                                            List.of(),
                                            List.of(
                                                    new WorkflowPlan.Binding(
                                                            "text", "first", "/answer")))),
                            "last",
                            1,
                            128000,
                            120,
                            null);
            assertThrows(
                    ApiProblem.class,
                    () -> new Workflow(predecessor, List.of(new InputBinding("last", "text", ""))));
            var existing = new ArrayList<WorkflowPlan.Binding>();
            for (int i = 0; i < 15; i++)
                existing.add(new WorkflowPlan.Binding("value" + i, "first", "/answer"));
            var nearLimit =
                    new WorkflowPlan(
                            List.of(
                                    predecessor.nodes().getFirst(),
                                    new WorkflowPlan.Node(
                                            "last",
                                            LEAF.id(),
                                            LEAF.version(),
                                            JSON.createObjectNode(),
                                            List.of(),
                                            existing)),
                            "last",
                            1,
                            128000,
                            120,
                            null);
            assertDoesNotThrow(
                    () ->
                            new Workflow(
                                    nearLimit,
                                    List.of(new InputBinding("last", "external1", "/first"))),
                    "15 result bindings plus one external binding fit the shared budget");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Workflow(
                                    nearLimit,
                                    List.of(
                                            new InputBinding("last", "external1", "/first"),
                                            new InputBinding("last", "external2", "/second"))),
                    "15 result bindings plus two external bindings exceed the shared budget");
            for (String pointer :
                    List.of(
                            "#fragment",
                            "https://example.invalid",
                            "/bad~",
                            "/bad~2",
                            "/" + "x".repeat(256)))
                assertThrows(ApiProblem.class, () -> new InputBinding("answer", "text", pointer));
            assertDoesNotThrow(() -> new InputBinding("answer", "text", "/a~1b/~0"));
        }
    }

    @Test
    void storedDefinitionRejectsMissingLeavesAndHashTampering() throws Exception {
        try (var f = new Fixture("h2")) {
            var definition = f.definitions.register(f.single("answer"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Definition(
                                    definition.publication(),
                                    List.of(),
                                    definition.definitionHash()));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            new Definition(
                                    definition.publication(), definition.leaves(), "0".repeat(64)));
            var tree = (ObjectNode) JSON.valueToTree(definition);
            ((ObjectNode)
                            tree.path("leaves")
                                    .get(0)
                                    .path("definition")
                                    .path("capability")
                                    .path("resultSchema"))
                    .put("title", "changed");
            assertThrows(
                    com.fasterxml.jackson.core.JsonProcessingException.class,
                    () -> JSON.treeToValue(tree, Definition.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void singleAgentWrapperPreservesProtocolTwoToolIdentityAndFrozenPolicy(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var definitions =
                    new ExecutionDefinitions(
                            f.base.db, f.access, governance, JSON, new AdminAudit(f.base.db, JSON));
            var ref = new CapabilityRef("read.service", "1");
            var leaf = f.access.definition(ref.id(), ref.version(), true);
            var published =
                    definitions.register(
                            new Publication(
                                    "service-wrapper",
                                    "1",
                                    Mode.SINGLE_AGENT,
                                    leaf.capability().inputSchema(),
                                    leaf.capability().resultSchema(),
                                    new Limits(64000, 120, 1, 1),
                                    new Single(ref),
                                    null,
                                    null));
            definitions.saveGrants(f.caller.clientId(), 0, Set.of("service-wrapper@1"));
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("definitions", definitions);
            ReflectionTestUtils.setField(
                    f.access,
                    "executionDefinitions",
                    beans.getBeanProvider(ExecutionDefinitions.class));
            var dynamic =
                    new DynamicWorkflowEngine(f.base.db, f.access, f.tasks, f.base.store, JSON);
            var workflows =
                    new ApiWorkflows(f.base.db, f.access, f.tasks, f.base.store, governance, JSON);
            ReflectionTestUtils.setField(workflows, "executions", definitions);
            ReflectionTestUtils.setField(workflows, "dynamic", dynamic);
            var executions =
                    new ExecutionTasks(
                            f.base.db,
                            f.access,
                            definitions,
                            workflows,
                            dynamic,
                            f.base.store,
                            governance,
                            JSON);
            var request =
                    new ExecutionTasks.Request(
                            "service-wrapper",
                            "1",
                            JSON.readTree("{\"question\":\"test\"}"),
                            JSON.createObjectNode());
            String parent = (String) executions.submit(f.caller, "wrapper", request, "").get("id");
            workflows.scan();
            String child =
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=?",
                            String.class,
                            parent);
            assertNotNull(child);
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT protocol_version FROM agent_api_task WHERE task_id=?",
                            Integer.class,
                            child));
            var frozen =
                    f.access.decode(
                            f.base.db.queryForObject(
                                    "SELECT definition_json FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    child),
                            ApiAccess.Definition.class);
            assertEquals(published.leaf(ref).agentTaskPolicy(), frozen.agentTaskPolicy());
            assertEquals(List.of("service_read"), frozen.agent().allowedTools());
            var run = f.base.store.claim(f.run(child), "tools", 60000);
            assertNotNull(run);
            var security =
                    (org.streamagent.domain.security.SessionSecurity)
                            ReflectionTestUtils.getField(f.base.store, "security");
            var identity = security.identity(run.sessionId());
            assertEquals("2", identity.profile().get("api_protocol_version"));
            assertEquals("read.service", identity.profile().get("api_capability_id"));
            assertEquals(
                    Set.of("runs:read", "runs:execute", "runs:cancel", "tool:service_read"),
                    identity.permissions());
            assertEquals(
                    frozen.agentTaskPolicy().fingerprint(),
                    identity.profile().get("api_tool_policy_hash"));
            f.base.store.complete(run, "{\"answer\":\"tool policy retained\"}");
            workflows.scan();
            assertEquals("COMPLETED", executions.view(f.caller, parent).get("status"));
            assertEquals(
                    "tool policy retained",
                    ((JsonNode) executions.result(f.caller, parent).get("data"))
                            .path("answer")
                            .asText());
        }
    }
}
