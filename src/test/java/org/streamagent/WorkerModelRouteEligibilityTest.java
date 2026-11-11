package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.model.ExecutionSelection.ModelBinding;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.NativeAgentRuntime;
import org.streamagent.worker.tools.*;

import java.util.*;

/**
 * Independent worker gates over one real H2 journal. No model transport or remote health probes.
 */
class WorkerModelRouteEligibilityTest {
    private static ModelSettings models(String problem) {
        var models = new ModelSettings();
        models.setMode("compatible");
        models.setChatModel("unused-default");
        if (!problem.equals("missing")) {
            var route = new ModelSettings.Route();
            route.setBaseUrl(
                    problem.equals("blank")
                            ? ""
                            : problem.equals("relative")
                                    ? "relative/path"
                                    : "https://model.invalid/v1");
            route.setEnabled(!problem.equals("disabled"));
            models.getRoutes().put("published-route", route);
        }
        return models;
    }

    private static DurableStore node(ApiAgentTaskAccessTest.Fixture f, ModelSettings models) {
        var tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(f.base.db.getDataSource()));
        var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
        var store = new DurableStore(f.base.db, tx, ApiAgentTaskAccessTest.JSON);
        var tasks =
                new ApiTasks(f.access, f.base.db, ApiAgentTaskAccessTest.JSON, store, governance);
        var tools = mock(ToolRegistry.class);
        when(tools.supports(any())).thenReturn(true);
        var runtime = new NativeAgentRuntime(mock(AgentTools.class), store);
        ReflectionTestUtils.setField(
                tasks,
                "executionCapabilities",
                new WorkerExecutionCapabilities(
                        tools, mock(SandboxBackend.class), null, runtime, models));
        var events = new ApiTaskEvents(f.access, tasks, f.base.db, store, tx, governance);
        var beans = new StaticListableBeanFactory();
        beans.addBean("tasks", tasks);
        beans.addBean("events", events);
        ReflectionTestUtils.setField(store, "security", f.security);
        ReflectionTestUtils.setField(store, "governance", governance);
        ReflectionTestUtils.setField(store, "agents", f.agents);
        ReflectionTestUtils.setField(store, "apiTasks", beans.getBeanProvider(ApiTasks.class));
        ReflectionTestUtils.setField(
                store, "apiEvents", beans.getBeanProvider(ApiTaskEvents.class));
        return store;
    }

    @ParameterizedTest
    @CsvSource({
        "1,missing",
        "2,missing",
        "1,blank",
        "2,blank",
        "1,disabled",
        "2,disabled",
        "1,relative",
        "2,relative"
    })
    void unavailableRouteCannotConsumeClaimOrRecoveryAndAnotherWorkerFinishes(
            int protocol, String problem) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var gateway = (ModelSettings) ReflectionTestUtils.getField(f.catalog, "models");
            gateway.setRoutes(models("ready").getRoutes());
            f.catalog.save(
                    new ModelBinding(
                            "bound-model",
                            0,
                            "Published model",
                            true,
                            "published-route",
                            "fixture"),
                    "test");
            var capability =
                    new ApiAccess.Capability(
                            "routed",
                            "1",
                            protocol == 1 ? "generate" : "reader",
                            ApiAgentTaskAccessTest.INPUT,
                            ApiAgentTaskAccessTest.OUTPUT,
                            120,
                            "bound-model",
                            null);
            if (protocol == 1) f.access.register(capability, "test");
            else f.access.registerAgentTask(capability, ApiAgentTaskAccessTest.policy(), "test");
            f.grants(Set.of("routed@1"));
            var caller = f.caller();
            var task = f.submit(caller, "routed", "1", protocol);
            String id = (String) task.get("id"),
                    runId =
                            f.base.db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    id);
            var unavailable = node(f, models(problem));
            var ready = node(f, models("ready"));
            assertFalse(unavailable.candidates().contains(runId));
            assertNull(unavailable.claim(runId, "missing-route-worker", 60000));
            assertEquals("CREATED", f.base.store.run(runId).status());
            assertEquals(0, f.base.store.run(runId).epoch());
            assertNull(f.tasks.view(caller, id, protocol).get("error"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage", Integer.class));
            assertTrue(ready.candidates().contains(runId));
            var first = ready.claim(runId, "ready-worker", 60000);
            assertNotNull(first);
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", runId);
            assertEquals(0, unavailable.recoverExpired(32, 250, 2));
            assertEquals("RUNNING", f.base.store.run(runId).status());
            assertEquals(1, ready.recoverExpired(32, 250, 2));
            assertEquals("CREATED", f.base.store.run(runId).status());
            assertNull(unavailable.claim(runId, "missing-route-worker", 60000));
            var replacement = ready.claim(runId, "ready-worker", 60000);
            assertNotNull(replacement);
            assertTrue(replacement.epoch() > first.epoch());
            ready.complete(replacement, "{\"answer\":\"validated fixture\"}");
            assertEquals("COMPLETED", f.tasks.view(caller, id, protocol).get("status"));
            assertEquals(
                    "validated fixture",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.tasks.result(caller, id, protocol).get("data"))
                            .path("answer")
                            .asText());
        }
    }
}
