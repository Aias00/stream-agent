package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ExecutionSelection.ExecutionProfile;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.stream.Stream;

class ApiAgentTaskAccessTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final JsonNode INPUT =
            node(
                    "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":100}},\"required\":[\"text\"],\"additionalProperties\":false}");
    static final JsonNode OUTPUT =
            node(
                    "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
    static final JsonNode TOOL_INPUT =
            node("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
    static final JsonNode TOOL_OUTPUT =
            node(
                    "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"],\"additionalProperties\":false}");

    static JsonNode node(String value) {
        try {
            return JSON.readTree(value);
        } catch (Exception failure) {
            throw new IllegalArgumentException(failure);
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static AgentTaskPolicy policy() {
        return new AgentTaskPolicy(
                List.of(
                        new AgentTaskPolicy.ToolContract(
                                "lookup_public", "1", TOOL_INPUT, TOOL_OUTPUT)));
    }

    static ToolSettings tools(List<String> allowed) {
        return new ToolSettings(true, false, allowed, 2, 3, 20000, 8000, 24000, "");
    }

    static AgentConfiguration.Configuration agent(String id, List<String> names, int history) {
        return new AgentConfiguration.Configuration(
                id,
                0,
                id,
                "Use authorized public data.",
                true,
                16000,
                history,
                1,
                16000,
                2048,
                64000,
                names,
                4,
                0,
                0);
    }

    static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base;
        final ApiAccess access;
        final ApiTasks tasks;
        final SessionSecurity security;
        final AgentConfiguration agents;
        final ExecutionCatalog catalog;
        final ApiAccess.Definition definition;

        Fixture(String backend) throws Exception {
            base = new DurableStoreTest.Fixture(backend);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(base.db.getDataSource()));
            var settings = tools(List.of("lookup_public", "lookup_other"));
            security =
                    new SessionSecurity(
                            base.db, JSON, true, "", "", "", "", "tenant_id", "scope", false, true);
            var governance = new TenantGovernance(base.db, tx, true, 16, 1000000, 31000000);
            ReflectionTestUtils.setField(governance, "store", base.store);
            agents =
                    new AgentConfiguration(
                            base.db, tx, JSON, new ModelSettings(), settings, 16000, 1, 0);
            agents.create(agent("generate", List.of(), 0), "admin");
            agents.create(agent("reader", settings.allowed(), 0), "admin");
            var audit = new AdminAudit(base.db, JSON);
            access = new ApiAccess(base.db, JSON, agents, governance, audit, security, tx);
            ReflectionTestUtils.setField(access, "agentTasksEnabled", true);
            ReflectionTestUtils.setField(access, "toolSettings", settings);
            catalog = new ExecutionCatalog(base.db, JSON, governance, new ModelSettings(), audit);
            ReflectionTestUtils.setField(access, "executionCatalog", catalog);
            tasks = new ApiTasks(access, base.db, JSON, base.store, governance);
            var events = new ApiTaskEvents(access, tasks, base.db, base.store, tx, governance);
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
            access.register(
                    new ApiAccess.Capability("generate.text", "1", "generate", INPUT, OUTPUT, 120),
                    "admin");
            definition =
                    access.registerAgentTask(
                            new ApiAccess.Capability(
                                    "read.public", "2", "reader", INPUT, OUTPUT, 120),
                            policy(),
                            "admin");
            access.save(
                    new ApiAccess.Client(
                            "alpha",
                            "Alpha",
                            "test",
                            true,
                            0,
                            Set.of("generate.text@1", "read.public@2"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
        }

        ApiAccess.Issued key() {
            return access.issue(
                    "alpha",
                    new ApiAccess.KeyRequest(ApiAccess.SCOPES, base.store.now() + 3600000),
                    "admin");
        }

        ApiAccess.Principal caller() {
            return access.authenticate(key().apiKey(), "tasks:create");
        }

        Map<String, Object> submit(
                ApiAccess.Principal caller, String capability, String version, int protocol) {
            return tasks.submit(
                    caller,
                    UUID.randomUUID().toString(),
                    new ApiTasks.Request(
                            capability,
                            version,
                            JSON.valueToTree(Map.of("text", "hello")),
                            JSON.createObjectNode()),
                    protocol);
        }

        String session(Map<String, Object> task) {
            return base.db.queryForObject(
                    "SELECT session_id FROM agent_api_task WHERE task_id=?",
                    String.class,
                    task.get("id"));
        }

        void grants(Set<String> grants) {
            var c = access.client("alpha");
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
                    "admin");
        }

        void updateAgent(List<String> allowed, boolean enabled) {
            var a = agents.get("reader");
            agents.update(
                    new AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            a.systemPrompt(),
                            enabled,
                            a.contextMaxCharacters(),
                            a.historyTurns(),
                            a.ragTopK(),
                            a.maxInputTokens(),
                            a.maxOutputTokens(),
                            a.maxRunTokens(),
                            allowed,
                            a.maxToolCalls(),
                            a.maxToolRetries(),
                            a.updatedAt()),
                    "admin");
        }

        public void close() {
            base.close();
        }
    }

    @Test
    void workItemDispatchReplayAndStopSupportToolTasks() throws Exception {
        try (var f = new Fixture("h2")) {
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var tenants =
                    new ApplicationTenants(f.base.db, governance, new AdminAudit(f.base.db, JSON));
            var beans = new StaticListableBeanFactory();
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    f.access,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            var old = tenants.get("alpha");
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            true,
                            false,
                            old.revision(),
                            old.tenant(),
                            old.subject(),
                            100,
                            100),
                    "fixture");
            var caller = f.access.authenticate(f.key().apiKey(), "work:write");
            var work = new WorkItems(f.access, f.tasks, f.base.db, governance, f.base.store);
            String id = (String) work.create(caller, "work", "review").get("id");
            long revision = ((Number) work.view(caller, id).get("revision")).longValue();
            String input =
                    (String) work.append(caller, id, "input", revision, "review").get("input_id");
            revision = ((Number) work.view(caller, id).get("revision")).longValue();
            var request =
                    new ApiTasks.Request(
                            "read.public",
                            "2",
                            JSON.valueToTree(Map.of("text", "review")),
                            JSON.createObjectNode());
            var receipt = work.dispatch(caller, id, input, revision, request);
            String task = (String) ((Map<?, ?>) receipt.get("task")).get("id");
            assertEquals(
                    "2",
                    ((Map<?, ?>) work.dispatch(caller, id, input, revision, request).get("task"))
                            .get("protocol_version"));
            work.transition(
                    caller,
                    id,
                    "stop",
                    ((Number) work.view(caller, id).get("revision")).longValue(),
                    "STOP",
                    "cancel");
            assertEquals("CANCELLED", f.tasks.view(caller, task, 2).get("status"));
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @Test
    void oldDefinitionJsonAndConstructorsKeepProtocolOneShape() throws Exception {
        var capability = new ApiAccess.Capability("generated", "1", "generate", INPUT, OUTPUT, 120);
        var old = new ApiAccess.Definition(capability, agent("generate", List.of(), 0), "hash");
        var encoded = JSON.writeValueAsString(old);
        assertFalse(encoded.contains("agentTaskPolicy"));
        assertFalse(encoded.contains("protocolVersion"));
        var restored = JSON.readValue(encoded, ApiAccess.Definition.class);
        assertEquals(1, restored.protocolVersion());
        assertNull(restored.agentTaskPolicy());
        assertEquals(
                1,
                new ApiAccess.Definition(capability, old.agent(), "hash", null, null)
                        .protocolVersion());
        assertEquals(
                Set.of(
                        "id",
                        "version",
                        "agentId",
                        "inputSchema",
                        "resultSchema",
                        "deadlineSeconds",
                        "modelBindingId",
                        "executionProfileId"),
                JSON.convertValue(capability, Map.class).keySet());
    }

    @Test
    void contractsAreCanonicalBoundedAndImmutable() throws Exception {
        var original = policy();
        var contract = original.tools().getFirst();
        var reordered =
                node("{\"additionalProperties\":false,\"properties\":{},\"type\":\"object\"}");
        assertEquals(
                contract.contractHash(),
                AgentTaskPolicy.contractHash("lookup_public", "1", reordered, TOOL_OUTPUT));
        assertNotEquals(
                contract.contractHash(),
                AgentTaskPolicy.contractHash("lookup_public", "2", reordered, TOOL_OUTPUT));
        ((com.fasterxml.jackson.databind.node.ObjectNode) contract.inputSchema())
                .put("additionalProperties", true);
        assertEquals(contract.contractHash(), original.tools().getFirst().contractHash());
        assertFalse(
                original.tools().getFirst().inputSchema().path("additionalProperties").asBoolean());
        assertEquals(
                original.fingerprint(),
                JSON.readValue(JSON.writeValueAsString(original), AgentTaskPolicy.class)
                        .fingerprint());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "lookup_public", "1", TOOL_INPUT, TOOL_OUTPUT, "forged"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "lookup_public",
                                "1",
                                node("{\"type\":\"object\",\"required\":3}"),
                                TOOL_OUTPUT));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "lookup_public",
                                "1",
                                TOOL_INPUT,
                                node(
                                        "{\"type\":\"array\",\"items\":{\"$ref\":\"https://example.test/schema\"}}")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentTaskPolicy(List.of(contract, contract)));
        assertThrows(IllegalArgumentException.class, () -> new AgentTaskPolicy(List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentTaskPolicy(Collections.nCopies(17, contract)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentTaskPolicy(
                                List.of(
                                        new AgentTaskPolicy.ToolContract(
                                                "memory_search", "1", TOOL_INPUT, TOOL_OUTPUT))));
        assertDoesNotThrow(
                () ->
                        new AgentTaskPolicy.ToolContract(
                                "lookup_public",
                                "1",
                                TOOL_INPUT,
                                node(
                                        "{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"maxItems\":10}")));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicationKeepsV1ClosedAndFreezesToolPolicy(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.access.register(
                                    new ApiAccess.Capability(
                                            "invalid.v1", "1", "reader", INPUT, OUTPUT, 120),
                                    "admin"));
            assertEquals(2, f.definition.protocolVersion());
            assertEquals(List.of("lookup_public"), f.definition.agent().allowedTools());
            assertEquals(2, f.definition.agent().maxToolCalls());
            assertEquals(0, f.definition.agent().historyTurns());
            assertEquals(
                    f.definition.agentTaskPolicy().fingerprint(),
                    f.access.definition("read.public", "2", true).agentTaskPolicy().fingerprint());
            var client = f.access.client("alpha");
            assertEquals(
                    List.of("generate.text"),
                    f.access.capabilities(client).stream().map(d -> d.capability().id()).toList());
            assertEquals(
                    List.of("read.public"),
                    f.access.capabilities(client, 2).stream()
                            .map(d -> d.capability().id())
                            .toList());
            assertEquals(
                    "CAPABILITY_PROTOCOL_MISMATCH",
                    assertThrows(ApiProblem.class, () -> f.access.requireProtocol(f.definition, 1))
                            .code);
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertFalse(f.access.agentTasksEnabled());
            assertEquals(
                    "AGENT_TASKS_DISABLED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.access.registerAgentTask(
                                                    new ApiAccess.Capability(
                                                            "disabled",
                                                            "1",
                                                            "reader",
                                                            INPUT,
                                                            OUTPUT,
                                                            120),
                                                    policy(),
                                                    "admin"))
                            .code);
            assertEquals(1, f.access.capabilities(client).size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicationRejectsHistoryAndMissingDeploymentToolGrant(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            f.agents.create(agent("with_history", List.of("lookup_public"), 1), "admin");
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.access.registerAgentTask(
                                    new ApiAccess.Capability(
                                            "history", "1", "with_history", INPUT, OUTPUT, 120),
                                    policy(),
                                    "admin"));
            ReflectionTestUtils.setField(f.access, "toolSettings", tools(List.of("lookup_other")));
            assertEquals(
                    "TOOL_POLICY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.access.registerAgentTask(
                                                    new ApiAccess.Capability(
                                                            "deployment_denied",
                                                            "1",
                                                            "reader",
                                                            INPUT,
                                                            OUTPUT,
                                                            120),
                                                    policy(),
                                                    "admin"))
                            .code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_capability WHERE capability_id IN"
                                    + " ('history','deployment_denied')",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void onlyBoundV2IdentityReceivesReadOnlyNamedToolPermissions(String backend) throws Exception {
        try (var f = new Fixture(backend)) {
            var caller = f.caller();
            var task = f.submit(caller, "read.public", "2", 2);
            String session = f.session(task);
            var identity = f.security.identity(session);
            assertEquals(
                    Set.of("runs:read", "runs:execute", "runs:cancel", "tool:lookup_public"),
                    identity.permissions());
            assertEquals("2", identity.profile().get("api_protocol_version"));
            assertDoesNotThrow(() -> f.security.requireTool(session, "lookup_public", false));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "lookup_other", false));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "lookup_public", true));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "knowledge_search", false));
            var v1 = f.submit(caller, "generate.text", "1", 1);
            String legacy = f.session(v1);
            assertEquals(
                    Set.of("runs:read", "runs:execute", "runs:cancel"),
                    f.security.identity(legacy).permissions());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(legacy, "lookup_public", false));
            var inflated =
                    f.access
                            .identity("alpha", f.base.store.now() + 120000)
                            .withPermissions(identity.permissions());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.access.requireServiceAgent(inflated, "generate"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void keyRotationDoesNotRevokeAcceptedTaskButGrantRevocationDoes(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var key = f.key();
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            var task = f.submit(caller, "read.public", "2", 2);
            String session = f.session(task);
            f.access.revoke("alpha", key.credential().id(), "admin");
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(key.apiKey(), "tasks:read"))
                            .status);
            assertDoesNotThrow(() -> f.security.requireTool(session, "lookup_public", false));
            var replacement = f.access.authenticate(f.key().apiKey(), "tasks:read");
            assertEquals(
                    task.get("id"),
                    f.tasks.view(replacement, (String) task.get("id"), 2).get("id"));
            f.grants(Set.of("generate.text@1"));
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void persistedAgentPolicyCanRevokeFrozenToolsButLocalDeploymentCannot(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String session = f.session(f.submit(f.caller(), "read.public", "2", 2));
            f.updateAgent(List.of("lookup_other"), true);
            assertEquals(
                    List.of("lookup_public"), f.access.published(session).agent().allowedTools());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.security.requireTool(session, "lookup_public", false));
            f.updateAgent(List.of("lookup_public", "lookup_other"), true);
            assertDoesNotThrow(() -> f.security.requireTool(session, "lookup_public", false));
            ReflectionTestUtils.setField(f.access, "toolSettings", tools(List.of("lookup_other")));
            assertDoesNotThrow(() -> f.security.identity(session));
            ReflectionTestUtils.setField(
                    f.access, "toolSettings", tools(List.of("lookup_public", "lookup_other")));
            f.updateAgent(List.of("lookup_public", "lookup_other"), false);
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void persistedProfileRevokesAuthorityButLocalProtocolSwitchDoesNot(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var p =
                    f.catalog.save(
                            new ExecutionProfile(
                                    "limited", 0, "Limited", true, 120, 60, 15, 16000, 1024, 64000),
                            "admin");
            f.access.registerAgentTask(
                    new ApiAccess.Capability(
                            "profiled.read", "1", "reader", INPUT, OUTPUT, 120, null, p.id()),
                    policy(),
                    "admin");
            f.grants(Set.of("generate.text@1", "read.public@2", "profiled.read@1"));
            String session = f.session(f.submit(f.caller(), "profiled.read", "1", 2));
            f.catalog.save(
                    new ExecutionProfile(
                            p.id(),
                            p.revision(),
                            p.name(),
                            false,
                            p.maxTaskSeconds(),
                            p.generationSeconds(),
                            p.firstResponseSeconds(),
                            p.idleSeconds(),
                            p.maxInputTokens(),
                            p.maxOutputTokens(),
                            p.maxRunTokens()),
                    "admin");
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
            String plain = f.session(f.submit(f.caller(), "read.public", "2", 2));
            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
            assertDoesNotThrow(() -> f.security.identity(plain));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void persistedIdentityMustMatchExactTaskVersionProtocolAndPolicy(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.access.registerAgentTask(
                    new ApiAccess.Capability("read.public", "3", "reader", INPUT, OUTPUT, 120),
                    policy(),
                    "admin");
            f.grants(Set.of("generate.text@1", "read.public@2", "read.public@3"));
            String session = f.session(f.submit(f.caller(), "read.public", "2", 2));
            var original = f.security.identity(session);
            var otherProfile = new HashMap<>(original.profile());
            otherProfile.put("api_capability_version", "3");
            var other =
                    new SessionSecurity.Identity(
                            original.tenant(),
                            original.user(),
                            original.permissions(),
                            Map.copyOf(otherProfile),
                            original.expiresAt());
            assertDoesNotThrow(() -> f.access.requireServiceAgent(other, "reader"));
            f.base.db.update(
                    "UPDATE agent_session SET identity_json=? WHERE session_id=?",
                    f.access.encode(other),
                    session);
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
            f.base.db.update(
                    "UPDATE agent_session SET identity_json=? WHERE session_id=?",
                    f.access.encode(original),
                    session);
            f.base.db.update(
                    "UPDATE agent_api_task SET protocol_version=1 WHERE session_id=?", session);
            assertThrows(DurableStore.ProtocolException.class, () -> f.security.identity(session));
            f.base.db.update(
                    "UPDATE agent_api_task SET protocol_version=2 WHERE session_id=?", session);
            var extra = new HashSet<>(original.permissions());
            extra.add("tool:lookup_other");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.access.requireServiceAgent(original.withPermissions(extra), "reader"));
            otherProfile = new HashMap<>(original.profile());
            otherProfile.put("api_tool_policy_hash", "forged");
            var forged =
                    new SessionSecurity.Identity(
                            original.tenant(),
                            original.user(),
                            original.permissions(),
                            Map.copyOf(otherProfile),
                            original.expiresAt());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.access.requireServiceAgent(forged, "reader"));
        }
    }
}
