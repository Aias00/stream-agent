package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.worker.tools.ToolRegistry;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class ConversationExtensionsTest {
    static class Fixture extends ApplicationConversationsTest.Fixture {
        final ToolSettings tools =
                new ToolSettings(
                        true,
                        true,
                        List.of(
                                "user_memory_search",
                                "user_memory_put",
                                "business_read",
                                "business_apply",
                                "business_receipt"),
                        8,
                        4,
                        20000,
                        16000,
                        32000,
                        "");
        final BusinessConnectionGrants grants;
        final UserMemories memories;
        final ConversationReminders reminders;
        final BusinessConnectionSettings connections = new BusinessConnectionSettings();

        Fixture() throws Exception {
            ReflectionTestUtils.setField(agents, "tools", tools);
            ReflectionTestUtils.setField(conversations, "toolSettings", tools);
            ReflectionTestUtils.setField(conversations, "businessConnections", connections);
            grants =
                    new BusinessConnectionGrants(
                            base.db,
                            base.store,
                            access,
                            connections,
                            governance,
                            ApiPlatformTest.JSON,
                            new org.streamagent.domain.admin.AdminAudit(
                                    base.db, ApiPlatformTest.JSON));
            ReflectionTestUtils.setField(conversations, "businessGrants", grants);
            var beans = new StaticListableBeanFactory();
            beans.addBean("conversations", conversations);
            memories =
                    new UserMemories(
                            base.db, base.store, beans.getBeanProvider(Conversations.class), tools);
            reminders =
                    new ConversationReminders(
                            conversations, base.db, base.store, governance, access);
        }

        String publish(String name, List<String> names, Conversations.Features features) {
            for (String connection : features.businessConnections())
                grants.save(
                        "alpha",
                        connection,
                        new BusinessConnectionGrants.Grant(
                                0,
                                true,
                                connections.getConnections().get(connection).getResources()),
                        "admin");
            agents.create(
                    new AgentConfiguration.Configuration(
                            name,
                            0,
                            name,
                            "Use authorized operations only.",
                            true,
                            16000,
                            8,
                            1,
                            16000,
                            2048,
                            64000,
                            names,
                            8,
                            0,
                            0),
                    "admin");
            conversations.publish(
                    new Conversations.Publication(
                            name, "1", name, null, null, null, null, 3600, features),
                    agents.get(name).revision(),
                    "admin");
            conversations.grant("alpha", name, "1", true, "admin");
            return (String) conversations.create(caller, "create-" + name, name, "1").get("id");
        }

        String another(String name, String key, ApiAccess.Principal caller) {
            return (String) conversations.create(caller, key, name, "1").get("id");
        }

        void connector(int port) {
            var c = new BusinessConnectionSettings.Connection();
            c.setEndpoint("http://127.0.0.1:" + port);
            c.setCredentialVariable("BUSINESS_SECRET");
            c.setEnabled(true);
            c.setClients(Set.of("alpha"));
            c.setResources(Set.of("ticket:42"));
            String input =
                    "{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\"}},\"required\":[\"note\"],\"additionalProperties\":false}";
            c.setOperations(
                    Map.of(
                            "note",
                            new BusinessConnectionSettings.Operation(
                                    "1",
                                    true,
                                    input,
                                    "{\"type\":\"object\",\"required\":[\"ok\"]}"),
                            "read",
                            new BusinessConnectionSettings.Operation(
                                    "1", false, input, "{\"type\":\"object\"}")));
            connections.getConnections().put("tickets", c);
            connections.validate();
        }

        BusinessOperations business() {
            return new BusinessOperations(
                    grants,
                    conversations,
                    connections,
                    base.db,
                    base.store,
                    access,
                    ApiPlatformTest.JSON,
                    new MockEnvironment().withProperty("BUSINESS_SECRET", "business-secret"),
                    governance,
                    tools);
        }

        ToolRegistry.Invocation invocation(String id) {
            var turn = turn(id, "business-turn", "Perform the prepared operation");
            var run = base.store.claim(turn.runId(), "worker", 60000);
            assertNotNull(run);
            return new ToolRegistry.Invocation(
                    run,
                    "call",
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(20),
                    "",
                    "api:alpha",
                    "service",
                    () -> security.identity(run.sessionId()));
        }
    }

    @Test
    void userMemoryIsSharedOnlyWithinExplicitApplicationTenantSubjectScope() throws Exception {
        try (var f = new Fixture()) {
            String id =
                    f.publish(
                            "memory-users",
                            List.of("user_memory_search", "user_memory_put"),
                            new Conversations.Features(true, false, Set.of()));
            var first = f.memories.put(f.caller, id, "drink", "tea", 0, 3600);
            assertEquals(1, first.version());
            String second = f.another("memory-users", "second", f.caller);
            assertEquals("tea", f.memories.list(f.caller, second).getFirst().text());
            var other =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:create", "household", "user-2");
            String their = f.another("memory-users", "third", other);
            assertTrue(f.memories.list(other, their).isEmpty());
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.memories.list(other, id)).status);
            var tenant =
                    f.access.authenticate(
                            f.credential.apiKey(),
                            "conversations:create",
                            "other-tenant",
                            "user-1");
            assertTrue(
                    f.memories.list(tenant, f.another("memory-users", "fourth", tenant)).isEmpty());
            var memory =
                    new MemoryService(
                            f.base.db,
                            f.base.store,
                            new org.streamagent.bootstrap.deployment.DeploymentSettings("all"));
            var beans = new StaticListableBeanFactory();
            beans.addBean("userMemories", f.memories);
            ReflectionTestUtils.setField(
                    memory, "userMemories", beans.getBeanProvider(UserMemories.class));
            assertEquals(
                    "tea", memory.retrieve(f.session(second), "drink", 4, 2000).getFirst().text());
            assertTrue(memory.list(f.session(second)).isEmpty());
            assertEquals(
                    403,
                    assertThrows(ApiProblem.class, () -> f.memories.list(f.caller, f.create()))
                            .status);
        }
    }

    @Test
    void userMemoryUsesOptimisticVersionsAndDeletionDoesNotResetVersion() throws Exception {
        try (var f = new Fixture()) {
            String id =
                    f.publish(
                            "memory-cas",
                            List.of("user_memory_search", "user_memory_put"),
                            new Conversations.Features(true, false, Set.of()));
            f.memories.put(f.caller, id, "drink", "tea", 0, 3600);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var attempts = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < 6; i++)
                    attempts.add(
                            pool.submit(
                                    () -> {
                                        try {
                                            f.memories.put(
                                                    f.caller, id, "drink", "coffee", 1, 3600);
                                            return true;
                                        } catch (ApiProblem conflict) {
                                            assertEquals(409, conflict.status);
                                            return false;
                                        }
                                    }));
                int success = 0;
                for (var result : attempts) if (result.get(5, TimeUnit.SECONDS)) success++;
                assertEquals(1, success);
            }
            assertEquals(3, f.memories.delete(f.caller, id, "drink", 2).version());
            assertTrue(f.memories.list(f.caller, id).isEmpty());
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.memories.put(f.caller, id, "drink", "tea", 0, 3600))
                            .status);
            assertEquals(4, f.memories.put(f.caller, id, "drink", "tea", 3, 3600).version());
            f.base.db.update(
                    "UPDATE agent_conversation_user_memory SET expires_at=?",
                    f.base.store.now() - 1);
            f.memories.prune();
            assertTrue(f.memories.list(f.caller, id).isEmpty());
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT body FROM agent_conversation_user_memory", String.class));
        }
    }

    @Test
    void reminderOutboxSurvivesCloseAndReplaysUntilExplicitAck() throws Exception {
        try (var f = new Fixture()) {
            String id =
                    f.publish(
                            "reminder",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            long due = f.base.store.now() + 60000;
            var scheduled =
                    f.reminders.schedule(
                            f.caller,
                            id,
                            "schedule",
                            "Drink water",
                            "device:one",
                            due,
                            due + 60000);
            assertEquals(
                    scheduled,
                    f.reminders.schedule(
                            f.caller,
                            id,
                            "schedule",
                            "Drink water",
                            "device:one",
                            due,
                            due + 60000));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.reminders.schedule(
                                                    f.caller,
                                                    id,
                                                    "schedule",
                                                    "different",
                                                    "device:one",
                                                    due,
                                                    due + 60000))
                            .status);
            f.conversations.close(f.caller, id);
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET due_at=?", f.base.store.now() - 1);
            f.reminders.sweep();
            f.reminders.sweep();
            var deliveries = f.reminders.deliveries(f.caller, id);
            assertEquals(1, deliveries.size());
            assertEquals(deliveries, f.reminders.deliveries(f.caller, id));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_conversation_delivery", Integer.class));
            String delivery = (String) deliveries.getFirst().get("delivery_id");
            var stranger =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:read", "household", "other");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.reminders.ack(stranger, id, delivery))
                            .status);
            f.reminders.ack(f.caller, id, delivery);
            assertEquals("ACKED", f.reminders.ack(f.caller, id, delivery).get("status"));
            assertTrue(f.reminders.deliveries(f.caller, id).isEmpty());
        }
    }

    @Test
    void reminderCancelExpiryAndRevocationNeverProduceReadyDelivery() throws Exception {
        try (var f = new Fixture()) {
            String id =
                    f.publish(
                            "reminder-guards",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            long due = f.base.store.now() + 60000;
            var a = f.reminders.schedule(f.caller, id, "a", "a", "device:one", due, due + 60000);
            var b = f.reminders.schedule(f.caller, id, "b", "b", "device:one", due, due + 60000);
            var c = f.reminders.schedule(f.caller, id, "c", "c", "device:one", due, due + 60000);
            f.reminders.cancel(f.caller, id, (String) a.get("reminder_id"));
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET expires_at=? WHERE reminder_id=?",
                    f.base.store.now() - 1,
                    b.get("reminder_id"));
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET due_at=?", f.base.store.now() - 2);
            f.conversations.grant("alpha", "reminder-guards", "1", false, "admin");
            f.reminders.sweep();
            assertEquals(
                    "EXPIRED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_conversation_reminder WHERE reminder_id=?",
                            String.class,
                            b.get("reminder_id")));
            assertEquals(
                    "BLOCKED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_conversation_reminder WHERE reminder_id=?",
                            String.class,
                            c.get("reminder_id")));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_conversation_delivery", Integer.class));
        }
    }

    @Test
    void uncertainBusinessWriteIsQueriedWithoutSecondMutationAcrossRuns() throws Exception {
        try (var f = new Fixture()) {
            var server =
                    com.sun.net.httpserver.HttpServer.create(
                            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            var writes = new AtomicInteger();
            var requestHash = new java.util.concurrent.atomic.AtomicReference<String>();
            server.createContext(
                    "/invoke",
                    exchange -> {
                        var body = ApiPlatformTest.JSON.readTree(exchange.getRequestBody());
                        requestHash.set(body.path("request_hash").asText());
                        assertEquals(
                                "user-1", exchange.getRequestHeaders().getFirst("X-Agent-Subject"));
                        writes.incrementAndGet();
                        exchange.sendResponseHeaders(503, -1);
                        exchange.close();
                    });
            server.createContext(
                    "/receipts/query",
                    exchange -> {
                        var body = ApiPlatformTest.JSON.readTree(exchange.getRequestBody());
                        byte[] reply =
                                ApiPlatformTest.JSON.writeValueAsBytes(
                                        Map.of(
                                                "operation_id",
                                                body.path("operation_id").asText(),
                                                "request_hash",
                                                requestHash.get(),
                                                "status",
                                                "APPLIED",
                                                "receipt_id",
                                                "receipt-1",
                                                "result",
                                                Map.of("ok", true)));
                        exchange.sendResponseHeaders(200, reply.length);
                        exchange.getResponseBody().write(reply);
                        exchange.close();
                    });
            server.start();
            try (var business = f.business()) {
                f.connector(server.getAddress().getPort());
                String id =
                        f.publish(
                                "business",
                                List.of("business_apply", "business_receipt"),
                                new Conversations.Features(false, false, Set.of("tickets")));
                var request =
                        new BusinessOperations.Prepare(
                                "tickets",
                                "note",
                                "ticket:42",
                                ApiPlatformTest.JSON.readTree("{\"note\":\"ok\"}"));
                var prepared = business.prepare(f.caller, id, "op", request);
                String operation = (String) prepared.get("operation_id");
                assertEquals(
                        operation,
                        business.prepare(f.caller, id, "op", request).get("operation_id"));
                var context = f.invocation(id);
                assertThrows(
                        ToolFailure.class, () -> business.invoke(context, operation, true, false));
                assertEquals("UNKNOWN", business.view(f.caller, id, operation).get("status"));
                assertEquals(
                        "UNKNOWN",
                        ((Map<?, ?>) business.invoke(context, operation, true, false))
                                .get("status"));
                assertEquals(1, writes.get());
                f.base.store.fail(context.run(), "business_result_unknown");
                String next = f.another("business", "new-chat", f.caller);
                var nextContext = f.invocation(next);
                assertEquals(
                        "APPLIED",
                        ((Map<?, ?>) business.invoke(nextContext, operation, false, true))
                                .get("status"));
                assertEquals(1, writes.get());
                var wrong =
                        f.access.authenticate(
                                f.credential.apiKey(), "conversations:read", "household", "other");
                assertEquals(
                        404,
                        assertThrows(ApiProblem.class, () -> business.view(wrong, id, operation))
                                .status);
                f.connections.getConnections().get("tickets").setEnabled(false);
                assertEquals(
                        403,
                        assertThrows(ApiProblem.class, () -> business.view(f.caller, id, operation))
                                .status);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void deploymentConfigurationBindsVersionedSchemasWithoutAcceptingNonLoopbackPlaintext() {
        var env =
                new MockEnvironment()
                        .withProperty(
                                "agent.conversations.business.connections.tickets.endpoint",
                                "http://127.0.0.1:1234")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.enabled", "true")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.credential-variable",
                                "BUSINESS_SECRET")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.clients[0]",
                                "alpha")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.resources[0]",
                                "ticket:42")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.operations.note.version",
                                "1")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.operations.note.writes",
                                "true")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.operations.note.input-schema",
                                "{\"type\":\"object\"}")
                        .withProperty(
                                "agent.conversations.business.connections.tickets.operations.note.output-schema",
                                "{\"type\":\"object\"}");
        var config =
                org.springframework.boot.context.properties.bind.Binder.get(env)
                        .bind("agent.conversations.business", BusinessConnectionSettings.class)
                        .get();
        config.validate();
        assertTrue(config.require("tickets", "alpha").getOperations().get("note").writes());
        config.getConnections().get("tickets").setEndpoint("http://external.invalid");
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    void durableBusinessGrantRevocationFencesAlreadyRunningWorker() throws Exception {
        try (var f = new Fixture()) {
            f.connector(1);
            String id =
                    f.publish(
                            "business-revoke",
                            List.of("business_read"),
                            new Conversations.Features(false, false, Set.of("tickets")));
            var context = f.invocation(id);
            f.grants.save(
                    "alpha",
                    "tickets",
                    new BusinessConnectionGrants.Grant(1, false, Set.of()),
                    "admin");
            assertEquals("CANCELLED", f.base.store.run(context.run().id()).status());
            assertFalse(
                    f.base.store.output(
                            context.run(),
                            org.streamagent.proto.ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            assertEquals(
                    403,
                    assertThrows(ApiProblem.class, () -> f.conversations.view(f.caller, id))
                            .status);
        }
    }

    @Test
    void businessRejectsParametersResourcesAndReadWriteConfusion() throws Exception {
        try (var f = new Fixture();
                var business = f.business()) {
            f.connector(1);
            String id =
                    f.publish(
                            "business-guard",
                            List.of("business_apply", "business_read", "business_receipt"),
                            new Conversations.Features(false, false, Set.of("tickets")));
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            business.prepare(
                                                    f.caller,
                                                    id,
                                                    "invalid",
                                                    new BusinessOperations.Prepare(
                                                            "tickets",
                                                            "note",
                                                            "ticket:another",
                                                            ApiPlatformTest.JSON.readTree(
                                                                    "{\"note\":\"ok\"}"))))
                            .status);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            business.prepare(
                                    f.caller,
                                    id,
                                    "invalid",
                                    new BusinessOperations.Prepare(
                                            "tickets",
                                            "note",
                                            "ticket:42",
                                            ApiPlatformTest.JSON.readTree(
                                                    "{\"url\":\"https://bad\"}"))));
            var read =
                    business.prepare(
                            f.caller,
                            id,
                            "read",
                            new BusinessOperations.Prepare(
                                    "tickets",
                                    "read",
                                    "ticket:42",
                                    ApiPlatformTest.JSON.readTree("{\"note\":\"ok\"}")));
            assertThrows(
                    ToolFailure.class,
                    () ->
                            business.invoke(
                                    f.invocation(id),
                                    (String) read.get("operation_id"),
                                    true,
                                    false));
        }
    }
}
