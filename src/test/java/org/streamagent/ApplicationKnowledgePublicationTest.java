package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.access.ExecutionDefinitions.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Real publication/admission/worker fences with a controlled retrieval-authority boundary. */
class ApplicationKnowledgePublicationTest {
    private static final ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    private static ApplicationKnowledge.Profile profile(String id, long revision, int topK) {
        return new ApplicationKnowledge.Profile(
                id, revision, "alpha", List.of("manuals"), "bm25", topK, 2000, 0, 0, 0, 2);
    }

    private static ApplicationKnowledge install(ApiAccess access) {
        var knowledge = mock(ApplicationKnowledge.class);
        install(access, knowledge);
        return knowledge;
    }

    private static void install(ApiAccess access, ApplicationKnowledge knowledge) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("applicationKnowledge", knowledge);
        ReflectionTestUtils.setField(
                access, "applicationKnowledge", beans.getBeanProvider(ApplicationKnowledge.class));
    }

    private static ApiAccess.Capability capability(
            int protocol, String id, String version, ApplicationKnowledge.Profile profile) {
        return new ApiAccess.Capability(
                id,
                version,
                protocol == 1 ? "generate" : "reader",
                ApiAgentTaskAccessTest.INPUT,
                ApiAgentTaskAccessTest.OUTPUT,
                120,
                null,
                null,
                profile.ref());
    }

    private static ApiAccess.Definition publish(
            ApiAgentTaskAccessTest.Fixture f, int protocol, ApiAccess.Capability capability) {
        return protocol == 1
                ? f.access.register(capability, "test")
                : f.access.registerAgentTask(capability, ApiAgentTaskAccessTest.policy(), "test");
    }

    private static void grants(ApiAccess access, String... values) {
        var c = access.client("alpha");
        var grants = new HashSet<>(c.grants());
        grants.addAll(List.of(values));
        access.save(
                new ApiAccess.Client(
                        c.id(),
                        c.name(),
                        c.environment(),
                        c.enabled(),
                        c.revision(),
                        grants,
                        c.scopes(),
                        c.maxPending(),
                        c.maxRunning(),
                        c.requestsPerMinute(),
                        c.dailyTokens(),
                        c.maxTaskSeconds()),
                "test");
    }

    private static DurableStore.Run run(DurableStoreTest.Fixture base, String task) {
        return base.store.run(
                base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task));
    }

    private static Publication single(String id, ApiAccess.Capability leaf) {
        return new Publication(
                id,
                "1",
                Mode.SINGLE_AGENT,
                leaf.inputSchema(),
                leaf.resultSchema(),
                new Limits(64000, 120, 1, 1),
                new Single(new CapabilityRef(leaf.id(), leaf.version())),
                null,
                null);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void legacyDefinitionBytesAndTaskSnapshotsDoNotAcquireRetrievalFields(int protocol)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var original =
                    protocol == 1 ? f.access.definition("generate.text", "1", true) : f.definition;
            String before = JSON.writeValueAsString(original);
            assertFalse(before.contains("retrievalProfile"));
            var decoded = JSON.readValue(before, ApiAccess.Definition.class);
            assertEquals(before, JSON.writeValueAsString(decoded));
            assertEquals(ApiAccess.hash(before), ApiAccess.hash(JSON.writeValueAsString(decoded)));
            var caller = f.caller();
            var task =
                    f.submit(
                            caller,
                            original.capability().id(),
                            original.capability().version(),
                            protocol);
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT definition_json FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id")));
            assertNotNull(
                    f.base.store.claim(run(f.base, (String) task.get("id")).id(), "legacy", 60000));
        }
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            var parent = f.definitions.register(f.single("legacy"));
            String before = JSON.writeValueAsString(parent);
            assertFalse(before.contains("retrievalProfile"));
            var decoded = JSON.readValue(before, ExecutionDefinitions.Definition.class);
            assertEquals(before, JSON.writeValueAsString(decoded));
            assertEquals(parent.definitionHash(), decoded.definitionHash());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void publicationFreezesExactProfileVersionAndTasksKeepIndependentSnapshots(int protocol)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var knowledge = install(f.access);
            var first = profile("policy", 1, 2);
            var second = profile("policy", 2, 5);
            var one = capability(protocol, "rag.answer", "1", first);
            var two = capability(protocol, "rag.answer", "2", second);
            when(knowledge.freeze(first.ref(), one.agentId())).thenReturn(first);
            when(knowledge.freeze(second.ref(), two.agentId())).thenReturn(second);
            assertEquals(
                    protocol,
                    f.access
                            .previewPublication(
                                    one,
                                    protocol == 1 ? null : ApiAgentTaskAccessTest.policy(),
                                    null)
                            .protocolVersion());
            var old = publish(f, protocol, one);
            var updated = publish(f, protocol, two);
            assertEquals(first, old.retrievalProfile());
            assertEquals(second, updated.retrievalProfile());
            assertEquals(
                    old.schemaHash(),
                    updated.schemaHash(),
                    "retrieval changes must not silently change the result contract hash");
            grants(f.access, "rag.answer@1", "rag.answer@2");
            var caller = f.caller();
            String a = (String) f.submit(caller, one.id(), one.version(), protocol).get("id");
            String b = (String) f.submit(caller, two.id(), two.version(), protocol).get("id");
            var ra = run(f.base, a);
            var rb = run(f.base, b);
            assertEquals(first, f.access.published(ra.sessionId()).retrievalProfile());
            assertEquals(second, f.access.published(rb.sessionId()).retrievalProfile());
            verify(knowledge).bindTask(caller, a, ra.sessionId(), one.agentId(), first);
            verify(knowledge).bindTask(caller, b, rb.sessionId(), two.agentId(), second);
            assertNotNull(f.base.store.claim(ra.id(), "first", 60000));
            assertNotNull(f.base.store.claim(rb.id(), "second", 60000));
            verify(knowledge, atLeastOnce())
                    .requireSession(ra.sessionId(), "alpha", one.agentId(), first);
            verify(knowledge, atLeastOnce())
                    .requireSession(rb.sessionId(), "alpha", two.agentId(), second);
            assertEquals(
                    first, f.access.definition(one.id(), one.version(), true).retrievalProfile());
        }
    }

    @Test
    void missingServiceAndMismatchedSnapshotCannotPublishOrExecute() throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var selected = profile("policy", 1, 2);
            var c = capability(1, "rag.answer", "1", selected);
            int before =
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability", Integer.class);
            assertEquals(
                    "APPLICATION_KNOWLEDGE_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.access.previewPublication(c, null, null))
                            .code);
            assertEquals(
                    "APPLICATION_KNOWLEDGE_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.access.register(c, "test")).code);
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability", Integer.class));
            var knowledge = install(f.access);
            when(knowledge.freeze(c.retrievalProfile(), c.agentId()))
                    .thenReturn(profile("other", 1, 2));
            assertThrows(IllegalArgumentException.class, () -> f.access.register(c, "test"));
            when(knowledge.freeze(c.retrievalProfile(), c.agentId())).thenReturn(selected);
            var definition = f.access.register(c, "test");
            grants(f.access, "rag.answer@1");
            var caller = f.caller();
            var task = f.submit(caller, c.id(), c.version(), 1);
            var queued = run(f.base, (String) task.get("id"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ApiAccess.Definition(c, definition.agent(), definition.schemaHash()));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new ApiAccess.Definition(
                                    f.definition.capability(),
                                    f.definition.agent(),
                                    f.definition.schemaHash(),
                                    null,
                                    null,
                                    f.definition.agentTaskPolicy(),
                                    null,
                                    selected));
            ReflectionTestUtils.setField(f.access, "applicationKnowledge", null);
            assertTrue(
                    f.access.capabilities(f.access.client("alpha")).stream()
                            .noneMatch(d -> d.capability().id().equals(c.id())));
            assertEquals(
                    "APPLICATION_KNOWLEDGE_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.submit(caller, c.id(), c.version(), 1))
                            .code);
            assertNull(f.base.store.claim(queued.id(), "missing-component", 60000));
            assertEquals("CANCELLED", f.base.store.run(queued.id()).status());
            assertEquals(
                    "AUTHORIZATION_REVOKED",
                    f.tasks.view(caller, (String) task.get("id")).get("error"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void deniedAdmissionAndFailedBindingRollBackAllNewTaskState(int protocol) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var c = capability(protocol, "rag.answer", "1", selected);
            when(knowledge.freeze(c.retrievalProfile(), c.agentId())).thenReturn(selected);
            publish(f, protocol, c);
            grants(f.access, "rag.answer@1");
            var caller = f.caller();
            doThrow(new ApiProblem(403, "KNOWLEDGE_SCOPE_REQUIRED"))
                    .when(knowledge)
                    .requireAuthorized(caller, c.agentId(), selected);
            assertEquals(
                    "KNOWLEDGE_SCOPE_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.submit(caller, c.id(), c.version(), protocol))
                            .code);
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            doNothing().when(knowledge).requireAuthorized(caller, c.agentId(), selected);
            doThrow(new ApiProblem(403, "KNOWLEDGE_REVOKED"))
                    .when(knowledge)
                    .bindTask(eq(caller), anyString(), anyString(), eq(c.agentId()), eq(selected));
            assertEquals(
                    "KNOWLEDGE_REVOKED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.submit(caller, c.id(), c.version(), protocol))
                            .code);
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void scopedIdentityReachesAuthorizationUnchangedAndForeignScopeCannotCreateTask()
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            f.enable();
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var c = capability(1, "rag.answer", "1", selected);
            when(knowledge.freeze(c.retrievalProfile(), c.agentId())).thenReturn(selected);
            f.access.register(c, "test");
            grants(f.access, "rag.answer@1");
            var alice = f.caller("family:A", "Alice");
            var other = f.caller("family:a", "Alice");
            doThrow(new ApiProblem(403, "KNOWLEDGE_SCOPE_DENIED"))
                    .when(knowledge)
                    .requireAuthorized(other, c.agentId(), selected);
            var request =
                    new ApiTasks.Request(
                            c.id(),
                            c.version(),
                            JSON.createObjectNode().put("text", "hello"),
                            JSON.createObjectNode());
            String task = (String) f.tasks.submit(alice, "same", request).get("id");
            assertEquals(
                    "KNOWLEDGE_SCOPE_DENIED",
                    assertThrows(ApiProblem.class, () -> f.tasks.submit(other, "same", request))
                            .code);
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            verify(knowledge).requireAuthorized(alice, c.agentId(), selected);
            verify(knowledge).bindTask(alice, task, f.session(task), c.agentId(), selected);
            assertEquals("family:A", f.tenants.sessionPrincipal(f.session(task)).businessTenant());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void sessionAuthorizationRevocationFencesOutputWithoutRecheckingTheOriginalKey(int protocol)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var c = capability(protocol, "rag.answer", "1", selected);
            when(knowledge.freeze(c.retrievalProfile(), c.agentId())).thenReturn(selected);
            publish(f, protocol, c);
            grants(f.access, "rag.answer@1");
            var credential = f.key();
            var caller = f.access.authenticate(credential.apiKey(), "tasks:create");
            var task = f.submit(caller, c.id(), c.version(), protocol);
            var queued = run(f.base, (String) task.get("id"));
            var running = Objects.requireNonNull(f.base.store.claim(queued.id(), "worker", 60000));
            f.access.revoke("alpha", credential.credential().id(), "test");
            assertTrue(
                    f.base.store.active(running),
                    "credential rotation does not revoke accepted task authority");
            doThrow(new ApiProblem(403, "KNOWLEDGE_REVOKED"))
                    .when(knowledge)
                    .requireSession(running.sessionId(), "alpha", c.agentId(), selected);
            assertFalse(f.base.store.active(running));
            assertFalse(f.base.store.renew(running, 60000));
            f.base.store.complete(running, "{\"answer\":\"forbidden\"}");
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT result_json FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id")));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.completed'",
                            Integer.class,
                            task.get("id")));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void idempotentRetryReturnsTheOriginalTaskAfterRetrievalWasDisabled(int protocol)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var c = capability(protocol, "rag.answer", "1", selected);
            when(knowledge.freeze(c.retrievalProfile(), c.agentId())).thenReturn(selected);
            publish(f, protocol, c);
            grants(f.access, "rag.answer@1");
            var caller = f.caller();
            var request =
                    new ApiTasks.Request(
                            c.id(),
                            c.version(),
                            JSON.createObjectNode().put("text", "hello"),
                            JSON.createObjectNode());
            String task =
                    (String) f.tasks.submit(caller, "same-intent", request, protocol).get("id");
            doThrow(new ApiProblem(403, "KNOWLEDGE_REVOKED"))
                    .when(knowledge)
                    .requireActive("alpha", c.agentId(), selected);
            assertEquals(task, f.tasks.submit(caller, "same-intent", request, protocol).get("id"));
            assertEquals(
                    "KNOWLEDGE_REVOKED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(caller, "new-intent", request, protocol))
                            .code);
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"single", "workflow", "multi", "subflow"})
    void allExecutionModesFreezeRetrievalAndAuthorizeTheCallerBeforeParentAdmission(String mode)
            throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var leaf = capability(1, "rag.answer", "1", selected);
            when(knowledge.freeze(selected.ref(), "generate")).thenReturn(selected);
            f.access.register(leaf, "test");
            grants(f.access, "rag.answer@1");
            Publication publication;
            if (mode.equals("single")) publication = single("rag-single", leaf);
            else if (mode.equals("workflow"))
                publication =
                        CompiledWorkflowTest.workflow(
                                "rag-workflow",
                                leaf.inputSchema(),
                                leaf.resultSchema(),
                                List.of(
                                        new WorkflowPlan.Node(
                                                "result",
                                                leaf.id(),
                                                leaf.version(),
                                                JSON.createObjectNode(),
                                                List.of(),
                                                List.of())),
                                List.of(new InputBinding("result", "text", "/text")),
                                1,
                                64000,
                                120,
                                1);
            else if (mode.equals("subflow")) {
                f.publish(single("rag-child", leaf));
                publication =
                        CompiledWorkflowTest.workflow(
                                "rag-nested",
                                leaf.inputSchema(),
                                leaf.resultSchema(),
                                List.of(
                                        CompiledWorkflowTest.slot(
                                                "inner",
                                                "rag-child",
                                                JSON.createObjectNode(),
                                                List.of(),
                                                List.of())),
                                List.of(new InputBinding("inner", "text", "/text")),
                                1,
                                64000,
                                120,
                                1);
            } else {
                var plannerProfile = profile("policy", 2, 5);
                when(knowledge.freeze(plannerProfile.ref(), "generate")).thenReturn(plannerProfile);
                var planner =
                        new ApiAccess.Capability(
                                "rag-plan",
                                "1",
                                "generate",
                                DynamicProtocol.inputSchema(),
                                DynamicProtocol.decisionSchema(),
                                120,
                                null,
                                null,
                                plannerProfile.ref());
                f.access.register(planner, "test");
                grants(f.access, "rag-plan@1");
                publication =
                        new Publication(
                                "rag-team",
                                "1",
                                Mode.MULTI_AGENT,
                                leaf.inputSchema(),
                                leaf.resultSchema(),
                                new Limits(192000, 120, 1, 3),
                                null,
                                null,
                                new MultiAgent(
                                        new CapabilityRef(planner.id(), planner.version()),
                                        List.of(
                                                new Member(
                                                        "writer",
                                                        "Write an answer",
                                                        new CapabilityRef(
                                                                leaf.id(), leaf.version()),
                                                        "/answer")),
                                        2));
            }
            f.publish(publication);
            var frozen = f.definitions.definition(publication.id(), publication.version(), true);
            for (var value : frozen.leaves())
                assertEquals(
                        f.access
                                .definition(value.ref().id(), value.ref().version(), true)
                                .retrievalProfile(),
                        value.definition().retrievalProfile());
            assertEquals(
                    frozen,
                    JSON.readValue(
                            JSON.writeValueAsString(frozen),
                            ExecutionDefinitions.Definition.class));
            ObjectNode tampered = JSON.valueToTree(frozen);
            ((ObjectNode)
                            tampered.path("leaves")
                                    .get(0)
                                    .path("definition")
                                    .path("retrievalProfile"))
                    .put("topK", 3);
            assertThrows(
                    com.fasterxml.jackson.core.JsonProcessingException.class,
                    () -> JSON.treeToValue(tampered, ExecutionDefinitions.Definition.class));
            doThrow(new ApiProblem(403, "KNOWLEDGE_SCOPE_REQUIRED"))
                    .when(knowledge)
                    .requireAuthorized(eq(f.caller), eq("generate"), eq(selected));
            assertEquals(
                    "KNOWLEDGE_SCOPE_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.start(publication.id())).code);
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_api_workflow_node"));
            doNothing()
                    .when(knowledge)
                    .requireAuthorized(eq(f.caller), eq("generate"), eq(selected));
            String workflow = f.start(publication.id());
            verify(knowledge, atLeast(2)).requireAuthorized(f.caller, "generate", selected);
            f.flows.scan();
            assertEquals(1, f.count("agent_api_task"));
            String child =
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " task_id IS NOT NULL",
                            String.class,
                            workflow);
            var childRun = run(f.base, child);
            var childDefinition = f.access.published(childRun.sessionId());
            assertEquals(
                    frozen.leaf(
                                    new CapabilityRef(
                                            childDefinition.capability().id(),
                                            childDefinition.capability().version()))
                            .retrievalProfile(),
                    childDefinition.retrievalProfile());
            verify(knowledge)
                    .bindTask(
                            argThat(
                                    c ->
                                            c.clientId().equals(f.caller.clientId())
                                                    && c.businessTenant()
                                                            .equals(f.caller.businessTenant())
                                                    && c.businessSubject()
                                                            .equals(f.caller.businessSubject())),
                            eq(child),
                            eq(childRun.sessionId()),
                            eq("generate"),
                            eq(childDefinition.retrievalProfile()));
        }
    }

    @Test
    void disabledRetrievalStopsAnAcceptedWaitingParentBeforeItCreatesAnyChild() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var leaf = capability(1, "rag.answer", "1", selected);
            when(knowledge.freeze(selected.ref(), "generate")).thenReturn(selected);
            f.access.register(leaf, "test");
            grants(f.access, "rag.answer@1");
            f.publish(single("rag-single", leaf));
            var request = f.request("rag-single", "1", "hello");
            String id =
                    (String) f.executions.submit(f.caller, "same-intent", request, "").get("id");
            assertEquals(0, f.count("agent_api_task"));
            doThrow(new ApiProblem(403, "KNOWLEDGE_REVOKED"))
                    .when(knowledge)
                    .requireActive("alpha", "generate", selected);
            assertEquals(id, f.executions.submit(f.caller, "same-intent", request, "").get("id"));
            f.flows.scan();
            assertEquals("FAILED", f.executions.view(f.caller, id).get("status"));
            assertEquals(0, f.count("agent_api_task"));
            assertThrows(ApiProblem.class, () -> f.start("rag-single"));
        }
    }

    @Test
    void legacyWorkflowAlsoChecksBusinessScopeBeforeCreatingParentAndRetainsIdempotency()
            throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var knowledge = install(f.access);
            var selected = profile("policy", 1, 2);
            var leaf = capability(1, "rag.answer", "1", selected);
            when(knowledge.freeze(selected.ref(), "generate")).thenReturn(selected);
            f.access.register(leaf, "test");
            grants(f.access, "rag.answer@1");
            var plan =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "answer",
                                            leaf.id(),
                                            leaf.version(),
                                            JSON.createObjectNode().put("text", "hello"),
                                            List.of(),
                                            List.of())),
                            "answer",
                            1,
                            64000,
                            120,
                            null);
            doThrow(new ApiProblem(403, "KNOWLEDGE_SCOPE_REQUIRED"))
                    .when(knowledge)
                    .requireAuthorized(f.caller, "generate", selected);
            assertEquals(
                    "KNOWLEDGE_SCOPE_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.flows.submit(f.caller, "same-intent", plan, ""))
                            .code);
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_api_workflow_node"));
            doNothing().when(knowledge).requireAuthorized(f.caller, "generate", selected);
            String id = (String) f.flows.submit(f.caller, "same-intent", plan, "").get("id");
            doThrow(new ApiProblem(403, "KNOWLEDGE_REVOKED"))
                    .when(knowledge)
                    .requireActive("alpha", "generate", selected);
            assertEquals(id, f.flows.submit(f.caller, "same-intent", plan, "").get("id"));
            f.flows.scan();
            assertEquals("FAILED", f.status(id));
            assertEquals(0, f.count("agent_api_task"));
        }
    }
}
