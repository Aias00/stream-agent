package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.GenericContextRetentionTest.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

class GenericContextRegistryTest {
    @Test
    void deploymentRegistryWiresRealCleanupWithApiDisabledDefaultsAndReviewProviderAbsent()
            throws Exception {
        new ApplicationContextRunner()
                .withUserConfiguration(ContextResourceReferences.class)
                .withPropertyValues("agent.api.enabled=false")
                .run(
                        c -> {
                            assertNull(c.getStartupFailure());
                            assertTrue(c.getBeansOfType(ContextResourceReferences.class).isEmpty());
                        });
        try (var f = new Fixture()) {
            var r = f.upload("spring");
            f.age();
            fixtureContext(f)
                    .withUserConfiguration(
                            ContextRetentionPolicies.class,
                            ContextResourceRetention.class,
                            ContextResourceReferences.class)
                    .withBean(
                            ContextRetentionPolicy.Provider.class,
                            () -> () -> List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of())))
                    .withPropertyValues(
                            "agent.api.enabled=true",
                            "agent.local-execution.enabled=true",
                            "agent.api.context.cleanup-dry-run=false")
                    .run(
                            c -> {
                                assertNull(c.getStartupFailure());
                                var gc = c.getBean(ContextResourceRetention.class);
                                assertTrue(gc.localNativeEnabled());
                                assertEquals(1, gc.cleanup().purged());
                            });
            assertNull(f.body(r));
            fixtureContext(f)
                    .withUserConfiguration(
                            ContextRetentionPolicies.class, ContextResourceRetention.class)
                    .withPropertyValues(
                            "agent.api.enabled=true", "agent.local-execution.enabled=true")
                    .run(
                            c -> {
                                assertNull(c.getStartupFailure());
                                assertFalse(c.getBean(ContextResourceRetention.class).enabled());
                            });
        }
    }

    private static ApplicationContextRunner fixtureContext(Fixture f) {
        // Existing fixture services already have their real security/governance wiring. Register
        // instances without asking this focused policy context to autowire an entire application.
        return new ApplicationContextRunner()
                .withInitializer(
                        c -> {
                            var b = c.getBeanFactory();
                            b.registerSingleton("db", f.base.db);
                            b.registerSingleton("tx", f.tx);
                            b.registerSingleton("store", f.timed);
                            b.registerSingleton("resources", f.resources);
                            b.registerSingleton("access", f.access);
                            b.registerSingleton("governance", f.governance);
                        });
    }

    @ParameterizedTest
    @EnumSource(
            value = Kind.class,
            names = {"TASK", "RUN"})
    void explicitTaskAndRunOwnersUseActualDurableStatusInsteadOfProviderTerminalClaim(Kind kind)
            throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("ref");
            String task = (String) f.tasks.submit(f.caller, "owner-task", f.request()).get("id");
            String ownerId = kind == Kind.TASK ? task : ContextResourceRetentionTest.run(f, task);
            var owner = f.provider.create(f.caller, kind, ownerId, f.base.store.now());
            f.references().bind(f.caller, r, owner);
            f.provider.finish(owner, "COMPLETED", f.base.store.now());
            assertEquals(
                    0, f.clean().purged(), "SPI terminal claim cannot hide actual pending Run");
            f.finish(task, "COMPLETED");
            assertEquals(1, f.clean().purged());
        }
    }

    @Test
    void explicitWorkflowOwnerWaitsForAllActualLeafTasksAndRetainsParentResults() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            dropReview(f.base.db);
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", resources);
            f.publish(f.workflow());
            var r = ContextResourceRetentionTest.upload(resources, f.caller, "parent");
            var request =
                    new ExecutionTasks.Request(
                            "chain",
                            "1",
                            ApiPlatformTest.JSON.valueToTree(Map.of("text", "hello")),
                            null,
                            null,
                            null,
                            List.of());
            String parent =
                    (String) f.executions.submit(f.caller, "workflow", request, "").get("id");
            var provider = new OwnerProvider(f.base.db);
            var policies =
                    registry(
                            List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of(PROVIDER))),
                            provider);
            var owner = provider.create(f.caller, Kind.WORKFLOW, parent, f.base.store.now());
            var references =
                    new ContextResourceReferences(
                            f.base.db,
                            resources,
                            f.access,
                            (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                            policies,
                            f.base.store);
            references.bind(f.caller, r, owner);
            provider.finish(owner, "COMPLETED", f.base.store.now());
            var clock = org.mockito.Mockito.spy(f.base.store);
            org.mockito.Mockito.doReturn(f.base.store.now() + 120000).when(clock).now();
            var gc =
                    new ContextResourceRetention(
                            f.base.db,
                            ContextResourceRetentionTest.tx(f),
                            clock,
                            0,
                            0,
                            false,
                            32,
                            1000);
            ReflectionTestUtils.setField(gc, "policies", policies);
            assertEquals(0, gc.cleanup().purged());
            f.flows.scan();
            f.complete(parent, "first", "{\"answer\":\"first\"}");
            f.flows.scan();
            ContextResourceRetentionTest.due(f);
            assertEquals(0, gc.cleanup().purged());
            f.complete(parent, "result", "{\"answer\":\"parent result\"}");
            f.flows.scan();
            ContextResourceRetentionTest.due(f);
            assertEquals(1, gc.cleanup().purged());
            assertNull(ContextResourceRetentionTest.body(f, r));
            assertEquals(
                    "parent result",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.executions.result(f.caller, parent).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @Test
    void
            actualOfflineDeliveryIntentPinsUntilReceiptAndFingerprintProofThenBodyRetiresWithoutRepeatingAction()
                    throws Exception {
        try (var f = new TaskDeliveryToolsTest.Fixture()) {
            dropReview(f.base.db);
            f.grant();
            var resources = ContextResourcesTest.resources(f);
            var ref = ContextResourceRetentionTest.upload(resources, f.caller, "delivery");
            String task =
                    (String)
                            f.tasks
                                    .submit(
                                            f.caller,
                                            "delivery-task",
                                            ContextResourcesTest.request(f, ref))
                                    .get("id");
            var run = f.base.store.claim(f.run(task), "fixture", 60000);
            f.base.store.complete(run, "{\"answer\":\"valid\"}");
            var clock = org.mockito.Mockito.spy(f.base.store);
            org.mockito.Mockito.doReturn(f.base.store.now() + 120000).when(clock).now();
            var gc =
                    new ContextResourceRetention(
                            f.base.db,
                            ContextResourceRetentionTest.tx(f),
                            clock,
                            1000,
                            1000,
                            false,
                            32,
                            1000);
            var op =
                    f.tools.prepare(
                            f.caller,
                            task,
                            1,
                            "once",
                            TaskDeliveryToolsTest.request("resource:one"));
            String operation = (String) op.get("operation_id");
            assertEquals(0, gc.cleanup().purged());
            assertEquals(true, f.tools.start(f.caller, task, 1, operation).get("execute_once"));
            ContextResourceRetentionTest.due(f);
            assertEquals(0, gc.cleanup().purged());
            var receipt = ApiPlatformTest.JSON.readTree("{\"external_id\":\"offline-receipt\"}");
            f.tools.receipt(f.caller, task, 1, operation, receipt);
            var original =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_delivery_tool_call WHERE operation_id=?",
                            operation);
            f.base.db.update(
                    "UPDATE agent_delivery_tool_call SET request_hash=? WHERE operation_id=?",
                    ApiAccess.hash("corrupt"),
                    operation);
            ContextResourceRetentionTest.due(f);
            assertEquals(0, gc.cleanup().purged());
            assertNotNull(ContextResourceRetentionTest.body(f, ref));
            f.base.db.update(
                    "UPDATE agent_delivery_tool_call SET request_hash=? WHERE operation_id=?",
                    original.get("request_hash"),
                    operation);
            ContextResourceRetentionTest.due(f);
            assertEquals(1, gc.cleanup().purged());
            assertEquals(
                    original,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_delivery_tool_call WHERE operation_id=?",
                            operation));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_delivery_tool_call", Integer.class));
            assertEquals(
                    "COMPLETED",
                    f.tools.receipt(f.caller, task, 1, operation, receipt).get("status"));
        }
    }
}
