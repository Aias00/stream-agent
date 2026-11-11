package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

class TaskDeliveryToolsTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static class Fixture extends ApiWorkflowsTest.Fixture {
        final TaskDeliveryTools tools;
        final org.streamagent.domain.security.AgentAcl acl;

        Fixture() throws Exception {
            var schema =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"},\"resource\":{\"type\":\"string\"}},\"required\":[\"text\",\"resource\"],\"additionalProperties\":false}");
            var catalog =
                    new DeliveryToolCatalog(
                            JSON,
                            List.of(
                                    new DeliveryToolCatalog.Tool(
                                            "example_submit",
                                            "1",
                                            Set.of("WRITE"),
                                            schema,
                                            new DeliveryToolCatalog.Authorization(
                                                    "resource",
                                                    "",
                                                    "",
                                                    Map.of("WRITE", "write")))));
            ReflectionTestUtils.setField(tasks, "deliveryToolCatalog", catalog);
            ReflectionTestUtils.setField(agents, "adapterCatalog", catalog);
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    base.db.getDataSource()));
            acl =
                    new org.streamagent.domain.security.AgentAcl(
                            base.db, JSON, tx, agents, new AdminAudit(base.db, JSON));
            ReflectionTestUtils.setField(acl, "catalog", catalog);
            ReflectionTestUtils.setField(base.store, "agentAcl", acl);
            tools =
                    new TaskDeliveryTools(
                            base.db,
                            access,
                            tasks,
                            agents,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            base.store,
                            new AdminAudit(base.db, JSON),
                            JSON,
                            catalog);
            ReflectionTestUtils.setField(tools, "agentAcl", acl);
        }

        void grant() {
            var p = tools.policy("generate");
            tools.save(
                    "generate",
                    new TaskDeliveryTools.Policy(
                            "generate",
                            p.revision(),
                            true,
                            List.of(
                                    new TaskDeliveryTools.Grant(
                                            "example_submit",
                                            "1",
                                            Set.of("WRITE"),
                                            Set.of("resource:one"),
                                            Set.of("alpha")))),
                    "test");
            var old = acl.get("generate", "alpha", "");
            acl.save(
                    "generate",
                    new org.streamagent.domain.security.AgentAcl.Policy(
                            "generate",
                            "alpha",
                            "",
                            old.revision(),
                            List.of(
                                    new org.streamagent.domain.security.AgentAcl.Permission(
                                            "resource:one", Set.of("write")))),
                    "test");
        }

        String completed(String key) {
            String id = (String) tasks.submit(caller, key, request()).get("id");
            var run = base.store.claim(run(id), "test", 60000);
            assertNotNull(run);
            base.store.complete(run, "{\"answer\":\"valid\"}");
            return id;
        }
    }

    static TaskDeliveryTools.Request request(String resource) throws Exception {
        return new TaskDeliveryTools.Request(
                "example_submit",
                "1",
                "WRITE",
                resource,
                JSON.valueToTree(Map.of("text", "action", "resource", resource)));
    }

    @Test
    void grantsAreExplicitFrozenAndCannotAuthorizeHistoricalTasks() throws Exception {
        try (var f = new Fixture()) {
            String old = f.completed("old");
            assertEquals(
                    "AGENT_PERMISSION_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tools.prepare(
                                                    f.caller,
                                                    old,
                                                    1,
                                                    "delivery",
                                                    request("resource:one")))
                            .code);
            f.grant();
            assertThrows(
                    ApiProblem.class,
                    () -> f.tools.prepare(f.caller, old, 1, "delivery", request("resource:one")));
            String task = f.completed("new");
            var op = f.tools.prepare(f.caller, task, 1, "delivery", request("resource:one"));
            assertEquals("PREPARED", op.get("status"));
            assertEquals(
                    op, f.tools.prepare(f.caller, task, 1, "delivery", request("resource:one")));
            assertThrows(
                    ApiProblem.class,
                    () -> f.tools.prepare(f.caller, task, 1, "other", request("resource:two")));
            String id = (String) op.get("operation_id");
            assertEquals(true, f.tools.start(f.caller, task, 1, id).get("execute_once"));
            assertEquals(
                    "DELIVERY_OUTCOME_REQUIRES_RECONCILIATION",
                    assertThrows(ApiProblem.class, () -> f.tools.start(f.caller, task, 1, id))
                            .code);
            var receipt = JSON.readTree("{\"external_id\":\"receipt-1\"}");
            assertEquals(
                    "COMPLETED", f.tools.receipt(f.caller, task, 1, id, receipt).get("status"));
            assertEquals(
                    "COMPLETED", f.tools.receipt(f.caller, task, 1, id, receipt).get("status"));
        }
    }

    @Test
    void revocationAndCrossApplicationAccessAreDeniedBeforeWrite() throws Exception {
        try (var f = new Fixture()) {
            f.grant();
            String task = f.completed("new");
            String id =
                    (String)
                            f.tools
                                    .prepare(f.caller, task, 1, "delivery", request("resource:one"))
                                    .get("operation_id");
            var p = f.tools.policy("generate");
            f.tools.save(
                    "generate",
                    new TaskDeliveryTools.Policy("generate", p.revision(), false, p.tools()),
                    "test");
            assertThrows(ApiProblem.class, () -> f.tools.start(f.caller, task, 1, id));
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tools.get(other, task, 1, id)).status);
            assertEquals("PREPARED", f.tools.get(f.caller, task, 1, id).get("status"));
        }
    }

    @Test
    void scopeAndRegisteredContractAreRequired() throws Exception {
        try (var f = new Fixture()) {
            var p = f.tools.policy("generate");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.tools.save(
                                    "generate",
                                    new TaskDeliveryTools.Policy(
                                            "generate",
                                            p.revision(),
                                            true,
                                            List.of(
                                                    new TaskDeliveryTools.Grant(
                                                            "unregistered",
                                                            "1",
                                                            Set.of("WRITE"),
                                                            Set.of("resource:one"),
                                                            Set.of("alpha")))),
                                    "test"));
            f.grant();
            String task = f.completed("new");
            var key =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create", "tasks:read"),
                                    System.currentTimeMillis() + 3600000),
                            "test");
            var restricted = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tools.prepare(
                                                    restricted,
                                                    task,
                                                    1,
                                                    "delivery",
                                                    request("resource:one")))
                            .code);
            var invalid =
                    new TaskDeliveryTools.Request(
                            "example_submit",
                            "1",
                            "WRITE",
                            "resource:one",
                            JSON.readTree("{\"unknown\":true}"));
            assertEquals(
                    "DELIVERY_TOOL_ARGUMENTS_INVALID",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tools.prepare(f.caller, task, 1, "delivery", invalid))
                            .code);
        }
    }

    @Test
    void unifiedConfigurationPreservesGrantsAndRollsBackInvalidChanges() throws Exception {
        try (var f = new Fixture()) {
            f.grant();
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    f.base.db.getDataSource()));
            var unified = new AgentToolConfigurationService(f.agents, f.tools, tx);
            var before = unified.get("generate");
            assertTrue(
                    before.tools().stream()
                            .anyMatch(
                                    b ->
                                            b.tool().equals("example_submit")
                                                    && b.executor()
                                                            == AgentToolConfigurationService
                                                                    .Executor.ADAPTER));
            assertEquals(before, unified.save("generate", before, "test"));
            var invalid =
                    new AgentToolConfigurationService.Binding(
                            "unregistered",
                            "1",
                            AgentToolConfigurationService.Executor.ADAPTER,
                            Set.of("WRITE"),
                            Set.of("resource:one"),
                            Set.of("alpha"));
            var bad =
                    new AgentToolConfigurationService.Configuration(
                            "generate",
                            before.agentRevision(),
                            before.adapterRevision(),
                            true,
                            List.of(invalid));
            assertThrows(
                    IllegalArgumentException.class, () -> unified.save("generate", bad, "test"));
            assertEquals(before, unified.get("generate"));
            var disabled =
                    new AgentToolConfigurationService.Configuration(
                            "generate",
                            before.agentRevision(),
                            before.adapterRevision(),
                            false,
                            before.tools());
            var saved = unified.save("generate", disabled, "test");
            assertFalse(saved.adapterEnabled());
            assertThrows(ApiProblem.class, () -> unified.save("generate", before, "test"));
        }
    }

    @Test
    void canonicalAgentToolsPersistUnderOneRevisionAndRevokeWrites() throws Exception {
        try (var f = new Fixture()) {
            f.grant();
            var a = f.agents.get("generate");
            assertEquals("example_submit", a.tools().getFirst().name());
            assertTrue(
                    f.base.db
                            .queryForObject(
                                    "SELECT config_json FROM agent_runtime_config WHERE"
                                            + " config_id='generate'",
                                    String.class)
                            .contains("\"tools\""));
            String task = f.completed("canonical");
            String op =
                    (String)
                            f.tools
                                    .prepare(f.caller, task, 1, "delivery", request("resource:one"))
                                    .get("operation_id");
            var b = a.tools().getFirst();
            var disabled =
                    new org.streamagent.domain.tools.AgentToolBinding(
                            b.name(),
                            b.version(),
                            false,
                            b.operations(),
                            b.resources(),
                            b.clients());
            var saved =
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
                                    List.of(disabled)),
                            "test");
            assertEquals(a.revision() + 1, saved.revision());
            assertFalse(f.agents.get("generate").tools().getFirst().enabled());
            assertThrows(ApiProblem.class, () -> f.tools.start(f.caller, task, 1, op));
            assertThrows(
                    org.streamagent.domain.admin.AgentConfiguration.Conflict.class,
                    () -> f.agents.update(a, "test"));
        }
    }

    @Test
    void legacyModelEditsPreserveAdapterBindingsAndInvalidCombinedEditsAreAtomic()
            throws Exception {
        try (var f = new Fixture()) {
            f.grant();
            var a = f.agents.get("generate");
            long policyRevision = f.tools.policy("generate").revision();
            var legacy =
                    new org.streamagent.domain.admin.AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            "Updated prompt",
                            a.enabled(),
                            a.contextMaxCharacters(),
                            a.historyTurns(),
                            a.ragTopK(),
                            a.maxInputTokens(),
                            a.maxOutputTokens(),
                            a.maxRunTokens(),
                            a.allowedTools(),
                            a.maxToolCalls(),
                            a.maxToolRetries(),
                            a.updatedAt(),
                            a.processors());
            var saved = f.agents.update(legacy, "test");
            assertEquals(a.tools(), saved.tools());
            assertEquals(policyRevision, f.tools.policy("generate").revision());
            var invalid =
                    new org.streamagent.domain.tools.AgentToolBinding(
                            "unregistered",
                            "1",
                            true,
                            Set.of("WRITE"),
                            Set.of("resource:one"),
                            Set.of("alpha"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.agents.update(
                                    new org.streamagent.domain.admin.AgentConfiguration
                                            .Configuration(
                                            saved.id(),
                                            saved.revision(),
                                            saved.name(),
                                            "Must not persist",
                                            saved.enabled(),
                                            saved.contextMaxCharacters(),
                                            saved.historyTurns(),
                                            saved.ragTopK(),
                                            saved.maxInputTokens(),
                                            saved.maxOutputTokens(),
                                            saved.maxRunTokens(),
                                            null,
                                            saved.maxToolCalls(),
                                            saved.maxToolRetries(),
                                            saved.updatedAt(),
                                            saved.processors(),
                                            List.of(invalid)),
                                    "test"));
            assertEquals(saved, f.agents.get("generate"));
            assertEquals(policyRevision, f.tools.policy("generate").revision());
        }
    }

    @Test
    void actualParametersCannotClaimAWeakerActionOrAnotherResource() throws Exception {
        try (var f = new Fixture()) {
            var schema =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"resource\":{\"type\":\"string\"},\"operation\":{\"type\":\"string\"}},\"required\":[\"resource\",\"operation\"],\"additionalProperties\":false}");
            var catalog =
                    new DeliveryToolCatalog(
                            JSON,
                            List.of(
                                    new DeliveryToolCatalog.Tool(
                                            "example_submit",
                                            "1",
                                            Set.of("WRITE"),
                                            schema,
                                            new DeliveryToolCatalog.Authorization(
                                                    "resource",
                                                    "",
                                                    "operation",
                                                    Map.of("WRITE", "write")))));
            ReflectionTestUtils.setField(f.tools, "catalog", catalog);
            ReflectionTestUtils.setField(f.acl, "catalog", catalog);
            ReflectionTestUtils.setField(f.tasks, "deliveryToolCatalog", catalog);
            ReflectionTestUtils.setField(f.agents, "adapterCatalog", catalog);
            f.grant();
            String task = f.completed("bound-parameters");
            for (var params :
                    List.of(
                            Map.of("resource", "resource:two", "operation", "WRITE"),
                            Map.of("resource", "resource:one", "operation", "READ"))) {
                var forged =
                        new TaskDeliveryTools.Request(
                                "example_submit",
                                "1",
                                "WRITE",
                                "resource:one",
                                JSON.valueToTree(params));
                assertEquals(
                        "DELIVERY_TOOL_ARGUMENTS_INVALID",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.tools.prepare(f.caller, task, 1, "forged", forged))
                                .code);
            }
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_delivery_tool_call", Integer.class));
        }
    }
}
