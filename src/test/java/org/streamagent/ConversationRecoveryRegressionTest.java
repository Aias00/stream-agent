package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.speech.StreamingAsr;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.output.*;
import org.streamagent.proto.ServerEvent;

import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Adversarial regressions for the six conversation review findings. */
class ConversationRecoveryRegressionTest {
    @Test
    void disconnectDuringAsrOpenClosesLateProviderSession() throws Exception {
        var entered = new CountDownLatch(1);
        var allow = new CountDownLatch(1);
        var opened = new AtomicInteger();
        var closed = new AtomicInteger();
        StreamingAsr provider =
                new StreamingAsr() {
                    public boolean supports(String route) {
                        return true;
                    }

                    public Session open(
                            String route,
                            Request request,
                            java.util.function.Consumer<String> partial)
                            throws Exception {
                        entered.countDown();
                        assertTrue(allow.await(5, TimeUnit.SECONDS));
                        opened.incrementAndGet();
                        return new Session() {
                            public void append(byte[] bytes) {}

                            public CompletionStage<String> finish() {
                                return CompletableFuture.completedFuture("hello");
                            }

                            public void close() {
                                closed.incrementAndGet();
                            }
                        };
                    }
                };
        try (var f = new StreamingConversationAsrTest.Fixture(provider);
                var notifications = new ApiEventNotifications()) {
            var database = new DatabaseTasks();
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent e) {
                            return e;
                        }

                        public ServerEvent hydrate(ServerEvent e) {
                            return e;
                        }
                    };
            var events =
                    new ConversationEvents(
                            f.conversations,
                            f.base.store,
                            notifications,
                            f.governance,
                            f.base.db,
                            audio);
            var streams =
                    new ApiEventStreams(
                            f.events,
                            database,
                            Duration.ofSeconds(20),
                            Duration.ofSeconds(2),
                            Duration.ofMillis(20));
            var handler =
                    new ConversationWebSockets(
                            f.conversations,
                            events,
                            streams,
                            new ApiTransport(true),
                            f.access,
                            database,
                            ApiPlatformTest.JSON,
                            f.base.store);
            ReflectionTestUtils.setField(handler, "recognition", f.recognition);
            var gateway =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .handle(
                                    new ReactorHttpHandlerAdapter(
                                            WebHttpHandlerBuilder.webHandler(handler).build()))
                            .bindNow();
            var http = HttpClient.newHttpClient();
            WebSocket socket = null;
            try {
                socket =
                        http.newWebSocketBuilder()
                                .header("X-API-Key", f.credential.apiKey())
                                .header("X-Agent-Tenant", "household")
                                .header("X-Agent-Subject", "user-1")
                                .buildAsync(
                                        URI.create(
                                                "ws://127.0.0.1:"
                                                        + gateway.port()
                                                        + "/api/v1/conversations/"
                                                        + f.id
                                                        + "/stream"),
                                        new ConversationTransportIntegrationTest.Listener())
                                .get(5, TimeUnit.SECONDS);
                socket.sendText("{\"type\":\"audio.start\",\"command_id\":\"start\"}", true)
                        .get(5, TimeUnit.SECONDS);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                socket.abort();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(
                                () ->
                                        f.base.db.queryForObject(
                                                        "SELECT COUNT(*) FROM"
                                                                + " agent_api_stream_lease",
                                                        Integer.class)
                                                == 0);
                allow.countDown();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(() -> opened.get() == 1);
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(() -> closed.get() == 1);
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(
                                () ->
                                        "CANCELLED"
                                                .equals(
                                                        f.base.db.queryForObject(
                                                                "SELECT status FROM"
                                                                    + " agent_conversation_input",
                                                                String.class)));
            } finally {
                allow.countDown();
                if (socket != null) socket.abort();
                gateway.disposeNow();
                http.close();
                database.close();
            }
        }
    }

    @Test
    void asrFinalSurvivesFullQueueAndCanBeSubmittedExactlyOnceAfterReconnect() throws Exception {
        var provider = new StreamingConversationAsrTest.Provider();
        try (var f = new StreamingConversationAsrTest.Fixture(provider)) {
            var queued = new ArrayList<Conversations.Turn>();
            for (int i = 0; i < 4; i++) {
                String id =
                        (String)
                                f.conversations
                                        .create(f.caller, "queued-" + i, "chat", "1")
                                        .get("id");
                queued.add(f.turn(id, "turn", "wait"));
            }
            var connection = f.conversations.connect(f.caller, f.id);
            var recording = f.recognition.start(connection, "start", text -> {});
            recording.append(new byte[32]);
            assertEquals(429, assertThrows(ApiProblem.class, () -> recording.finish("end")).status);
            var input = f.inputs.view(f.caller, f.id, recording.id());
            assertEquals("Remember tea", input.get("transcript"));
            assertEquals("FINALIZED", input.get("status"));
            assertEquals("DISPATCH_PENDING", input.get("error_code"));
            assertEquals(1, provider.closed.get());
            f.base.db.update(
                    "UPDATE agent_conversation_input SET deadline=? WHERE input_id=?",
                    f.base.store.now() - 1,
                    recording.id());
            f.inputs.expire();
            assertEquals("FINALIZED", f.inputs.view(f.caller, f.id, recording.id()).get("status"));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.inputs.dispatch(
                                                    f.caller,
                                                    f.id,
                                                    recording.id(),
                                                    "other-key",
                                                    null))
                            .status);
            var wrong =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:write", "household", "other");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.inputs.dispatch(
                                                    wrong, f.id, recording.id(), "end", null))
                            .status);
            f.base.store.cancelApiTask(
                    f.session(
                            (String)
                                    f.base.db.queryForObject(
                                            "SELECT conversation_id FROM agent_conversation_turn"
                                                    + " WHERE turn_id=?",
                                            String.class,
                                            queued.getFirst().id())),
                    queued.getFirst().runId());
            var fresh = f.conversations.connect(f.caller, f.id);
            var turn = f.recognition.retryEnd(fresh, "end");
            assertFalse(turn.replayed());
            assertEquals(
                    turn.id(), f.inputs.dispatch(f.caller, f.id, recording.id(), "end", null).id());
            assertEquals(turn.id(), f.recognition.retryEnd(fresh, "end").id());
            assertEquals(1, provider.closed.get());
            assertEquals(
                    5, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals("SUBMITTED", f.inputs.view(f.caller, f.id, recording.id()).get("status"));
            assertEquals(
                    1,
                    f.base.store.events(f.session(f.id), 0, 100).stream()
                            .filter(e -> e.getType().equals("transcript.final"))
                            .count());
        }
    }

    @Test
    void disabledAgentCannotBlockHealthyReminderBatch() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            String bad =
                    f.publish(
                            "disabled-timer",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            String good =
                    f.publish(
                            "healthy-timer",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            long due = f.base.store.now() + 60000;
            var first =
                    f.reminders.schedule(
                            f.caller, bad, "bad", "bad", "device:one", due, due + 60000);
            var second =
                    f.reminders.schedule(
                            f.caller, good, "good", "good", "device:one", due, due + 60000);
            var a = f.agents.get("disabled-timer");
            f.agents.update(
                    new AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            a.systemPrompt(),
                            false,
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
                            a.processors()),
                    "admin");
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET due_at=? WHERE reminder_id=?",
                    f.base.store.now() - 2000,
                    first.get("reminder_id"));
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET due_at=? WHERE reminder_id=?",
                    f.base.store.now() - 1000,
                    second.get("reminder_id"));
            f.reminders.sweep();
            assertEquals(
                    "BLOCKED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_conversation_reminder WHERE reminder_id=?",
                            String.class,
                            first.get("reminder_id")));
            assertEquals(
                    "READY",
                    f.reminders
                            .view(f.caller, good, (String) second.get("reminder_id"))
                            .get("status"));
            assertEquals(1, f.reminders.deliveries(f.caller, good).size());
            f.reminders.sweep();
            assertEquals(1, f.reminders.deliveries(f.caller, good).size());
        }
    }

    @Test
    void largeCompletedAnswerUsesBoundedEventAndFullResultReference() throws Exception {
        try (var f = new ApplicationConversationsTest.Fixture();
                var notifications = new ApiEventNotifications()) {
            String id = f.create();
            var turn = f.turn(id, "large", "long reply");
            var run = f.base.store.claim(turn.runId(), "worker", 60000);
            assertNotNull(run);
            f.base.store.complete(run, "x".repeat(140000));
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent e) {
                            return e;
                        }

                        public ServerEvent hydrate(ServerEvent e) {
                            return e;
                        }
                    };
            var source =
                    new ConversationEvents(
                            f.conversations,
                            f.base.store,
                            notifications,
                            f.governance,
                            f.base.db,
                            audio);
            var sub = source.open(f.caller, id, null, true, 1, null);
            try {
                var batch = source.read(sub, 0);
                var completion =
                        batch.events().stream()
                                .filter(e -> e.type().equals("generation.completed"))
                                .findFirst()
                                .orElseThrow();
                assertFalse(completion.data().containsKey("text"));
                assertEquals(false, completion.data().get("output_text_included"));
                assertEquals(
                        "/api/v1/conversations/" + id + "/turns/" + turn.id(),
                        completion.data().get("result_ref"));
                assertEquals(
                        "x".repeat(140000),
                        f.conversations.getTurn(f.caller, id, turn.id()).get("output_text"));
                var type = Class.forName("org.streamagent.gateway.api.ApiWebSocketEventEncoder");
                var ctor =
                        type.getDeclaredConstructor(
                                com.fasterxml.jackson.databind.ObjectMapper.class, int.class);
                ctor.setAccessible(true);
                var encoder = ctor.newInstance(ApiPlatformTest.JSON, 131072);
                var frame =
                        org.springframework.http.codec.ServerSentEvent.<Map<String, Object>>builder(
                                        completion.data())
                                .event(completion.type())
                                .id(id + ":" + completion.sequence())
                                .build();
                var socket =
                        org.mockito.Mockito.mock(
                                org.springframework.web.reactive.socket.WebSocketSession.class);
                org.mockito.Mockito.when(socket.bufferFactory())
                        .thenReturn(
                                new org.springframework.core.io.buffer.DefaultDataBufferFactory());
                var encoded =
                        (org.springframework.web.reactive.socket.WebSocketMessage)
                                ReflectionTestUtils.invokeMethod(encoder, "encode", socket, frame);
                assertNotNull(encoded);
                assertTrue(encoded.getPayload().readableByteCount() < 32768);
                encoded.release();
            } finally {
                source.close(sub);
            }
        }
    }

    @Test
    void parallelWorkerMemoryWritesRespectSharedQuotaAndVersion() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            String a =
                    f.publish(
                            "memory-parallel",
                            List.of("user_memory_search", "user_memory_put"),
                            new Conversations.Features(true, false, Set.of()));
            String b = f.another("memory-parallel", "second", f.caller);
            for (int i = 0; i < 127; i++) f.memories.put(f.caller, a, "key" + i, "fact", 0, 3600);
            var gate = new CyclicBarrier(2);
            java.util.function.BiFunction<String, String, Boolean> write =
                    (id, key) -> {
                        try {
                            return f.base.store.sessionTransaction(
                                    f.session(id),
                                    () -> {
                                        try {
                                            gate.await(5, TimeUnit.SECONDS);
                                        } catch (Exception failure) {
                                            throw new RuntimeException(failure);
                                        }
                                        f.memories.putForSession(
                                                f.session(id), key, "fact", 0, 3600);
                                        return true;
                                    });
                        } catch (ApiProblem limit) {
                            assertEquals(429, limit.status);
                            return false;
                        }
                    };
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var one = pool.submit(() -> write.apply(a, "extraA"));
                var two = pool.submit(() -> write.apply(b, "extraB"));
                assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
            }
            assertEquals(
                    128,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_conversation_user_memory WHERE"
                                    + " deleted=FALSE",
                            Integer.class));
            assertEquals(128, f.memories.list(f.caller, a).size());
            f.base.db.execute(
                    "ALTER TABLE agent_conversation_user_memory ALTER COLUMN memory_key"
                            + " VARCHAR_IGNORECASE(80)");
            f.memories.put(f.caller, a, "KEY0", "updated", 1, 3600);
            assertEquals("updated", f.memories.get(f.caller, a, "key0").text());
        }
    }

    @Test
    void transientReminderFailureIsDeferredWithoutPoisoningTheNextBatch() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            String bad =
                    f.publish(
                            "retry-timer",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            String good =
                    f.publish(
                            "next-timer",
                            List.of(),
                            new Conversations.Features(false, true, Set.of()));
            long due = f.base.store.now() + 60000;
            var a = f.reminders.schedule(f.caller, bad, "a", "a", "device:one", due, due + 60000);
            var b = f.reminders.schedule(f.caller, good, "b", "b", "device:one", due, due + 60000);
            f.base.db.update(
                    "UPDATE agent_conversation_reminder SET due_at=?", f.base.store.now() - 1);
            var calls = new AtomicInteger();
            var conversations = org.mockito.Mockito.spy(f.conversations);
            org.mockito.Mockito.doAnswer(
                            call -> {
                                if (bad.equals(call.getArgument(1))) {
                                    calls.incrementAndGet();
                                    throw new org.springframework.dao
                                            .TransientDataAccessResourceException("temporary");
                                }
                                return call.callRealMethod();
                            })
                    .when(conversations)
                    .owned(
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.anyString());
            var reminders =
                    new ConversationReminders(
                            conversations, f.base.db, f.base.store, f.governance, f.access);
            reminders.sweep();
            reminders.sweep();
            assertEquals(1, calls.get());
            assertEquals(
                    "SCHEDULED",
                    f.reminders.view(f.caller, bad, (String) a.get("reminder_id")).get("status"));
            assertEquals(
                    "REMINDER_RETRY_PENDING",
                    f.reminders
                            .view(f.caller, bad, (String) a.get("reminder_id"))
                            .get("last_error"));
            assertEquals(
                    "READY",
                    f.reminders.view(f.caller, good, (String) b.get("reminder_id")).get("status"));
        }
    }

    @Test
    void actualToolEngineRetriesReadonlyOperationAndKeepsWriteProtection() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            var requests = new AtomicInteger();
            var upstream =
                    com.sun.net.httpserver.HttpServer.create(
                            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext(
                    "/invoke",
                    exchange -> {
                        var body = ApiPlatformTest.JSON.readTree(exchange.getRequestBody());
                        if (requests.incrementAndGet() == 1) {
                            exchange.sendResponseHeaders(503, -1);
                        } else {
                            byte[] bytes =
                                    ApiPlatformTest.JSON.writeValueAsBytes(
                                            Map.of(
                                                    "operation_id",
                                                    body.path("operation_id").asText(),
                                                    "request_hash",
                                                    body.path("request_hash").asText(),
                                                    "status",
                                                    "APPLIED",
                                                    "receipt_id",
                                                    "read-receipt",
                                                    "result",
                                                    Map.of()));
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        }
                        exchange.close();
                    });
            upstream.start();
            try (var business = f.business()) {
                f.connector(upstream.getAddress().getPort());
                String id =
                        f.publish(
                                "read-engine",
                                List.of("business_read", "business_receipt"),
                                new Conversations.Features(false, false, Set.of("tickets")));
                var prepared =
                        business.prepare(
                                f.caller,
                                id,
                                "read",
                                new BusinessOperations.Prepare(
                                        "tickets",
                                        "read",
                                        "ticket:42",
                                        ApiPlatformTest.JSON.readTree("{\"note\":\"hello\"}")));
                String op = (String) prepared.get("operation_id");
                var invocation = f.invocation(id);
                var registry =
                        new org.streamagent.worker.tools.ToolRegistry(
                                f.tools, f.base.store, null, null, ApiPlatformTest.JSON);
                ReflectionTestUtils.setField(registry, "security", f.security);
                new org.streamagent.worker.conversation.ConversationTools(
                        registry, f.memories, business, f.base.store, ApiPlatformTest.JSON);
                var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
                var telemetry =
                        new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                                io.micrometer.tracing.Tracer.NOOP, meters);
                var ledger =
                        new org.streamagent.infrastructure.persistence.ToolLedger(
                                f.base.db, f.base.store);
                var capacity =
                        new org.streamagent.worker.tools.ToolConcurrency(
                                f.base.db,
                                f.base.store,
                                new org.streamagent.worker.tools.ToolConcurrencySettings(),
                                telemetry);
                var engine =
                        new org.streamagent.worker.tools.ToolEngine(
                                ledger, f.base.store, f.tools, telemetry, capacity);
                ReflectionTestUtils.setField(engine, "security", f.security);
                ReflectionTestUtils.setField(engine, "registry", registry);
                var call =
                        new org.streamagent.domain.model.Models.ToolCall(
                                "read-call",
                                "function",
                                new org.streamagent.domain.model.Models.FunctionCall(
                                        "business_read",
                                        ApiPlatformTest.JSON.writeValueAsString(
                                                Map.of("operation_id", op))));
                String result =
                        engine.execute(
                                invocation.run(),
                                call,
                                1,
                                registry.snapshot(f.session(id)),
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(20),
                                "");
                assertTrue(ApiPlatformTest.JSON.readTree(result).path("ok").asBoolean());
                assertEquals(2, requests.get());
                assertEquals(
                        2,
                        f.base.db.queryForObject(
                                "SELECT attempts FROM agent_tool_call WHERE run_id=?",
                                Integer.class,
                                invocation.run().id()));
                assertEquals("APPLIED", business.view(f.caller, id, op).get("status"));
                assertFalse(
                        org.streamagent.worker.tools.ToolEngine.retryable(
                                true,
                                new org.streamagent.domain.tools.ToolFailure(
                                        "upstream_unavailable", true),
                                1,
                                2));
            } finally {
                upstream.stop(0);
            }
        }
    }

    @Test
    void lateReadonlyResultCannotOverwriteReplacementOwner() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            var upstream =
                    com.sun.net.httpserver.HttpServer.create(
                            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext(
                    "/invoke",
                    exchange -> {
                        var body = ApiPlatformTest.JSON.readTree(exchange.getRequestBody());
                        f.base.db.update(
                                "UPDATE agent_conversation_operation SET"
                                        + " read_owner='replacement',read_lease_until=? WHERE"
                                        + " operation_id=?",
                                f.base.store.now() + 60000,
                                body.path("operation_id").asText());
                        byte[] bytes =
                                ApiPlatformTest.JSON.writeValueAsBytes(
                                        Map.of(
                                                "operation_id",
                                                body.path("operation_id").asText(),
                                                "request_hash",
                                                body.path("request_hash").asText(),
                                                "status",
                                                "APPLIED",
                                                "receipt_id",
                                                "old-read",
                                                "result",
                                                Map.of()));
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                        exchange.close();
                    });
            upstream.start();
            try (var business = f.business()) {
                f.connector(upstream.getAddress().getPort());
                String id =
                        f.publish(
                                "read-fence",
                                List.of("business_read"),
                                new Conversations.Features(false, false, Set.of("tickets")));
                var prepared =
                        business.prepare(
                                f.caller,
                                id,
                                "read",
                                new BusinessOperations.Prepare(
                                        "tickets",
                                        "read",
                                        "ticket:42",
                                        ApiPlatformTest.JSON.readTree("{\"note\":\"hello\"}")));
                String op = (String) prepared.get("operation_id");
                var failure =
                        assertThrows(
                                org.streamagent.domain.tools.ToolFailure.class,
                                () -> business.invoke(f.invocation(id), op, false, false));
                assertEquals("upstream_unavailable", failure.code());
                assertEquals("IN_FLIGHT", business.view(f.caller, id, op).get("status"));
                assertEquals(
                        "replacement",
                        f.base.db.queryForObject(
                                "SELECT read_owner FROM agent_conversation_operation WHERE"
                                        + " operation_id=?",
                                String.class,
                                op));
            } finally {
                upstream.stop(0);
            }
        }
    }

    @Test
    void expiredReadonlyLeaseCanBeRecoveredAndLiveLeaseCannotBeStolen() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture();
                var business = f.business()) {
            f.connector(1);
            String id =
                    f.publish(
                            "read-lease",
                            List.of("business_read"),
                            new Conversations.Features(false, false, Set.of("tickets")));
            var prepared =
                    business.prepare(
                            f.caller,
                            id,
                            "read",
                            new BusinessOperations.Prepare(
                                    "tickets",
                                    "read",
                                    "ticket:42",
                                    ApiPlatformTest.JSON.readTree("{\"note\":\"hello\"}")));
            String op = (String) prepared.get("operation_id");
            var invocation = f.invocation(id);
            f.base.db.update(
                    "UPDATE agent_conversation_operation SET"
                            + " status='IN_FLIGHT',read_owner='old-owner',read_lease_until=? WHERE"
                            + " operation_id=?",
                    f.base.store.now() + 60000,
                    op);
            assertThrows(
                    org.streamagent.domain.tools.ToolFailure.class,
                    () -> business.invoke(invocation, op, false, false));
            assertEquals(
                    "old-owner",
                    f.base.db.queryForObject(
                            "SELECT read_owner FROM agent_conversation_operation WHERE"
                                    + " operation_id=?",
                            String.class,
                            op));
            f.base.db.update(
                    "UPDATE agent_conversation_operation SET read_lease_until=0 WHERE"
                            + " operation_id=?",
                    op);
            assertThrows(
                    org.streamagent.domain.tools.ToolFailure.class,
                    () -> business.invoke(invocation, op, false, false));
            assertEquals("PREPARED", business.view(f.caller, id, op).get("status"));
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT read_owner FROM agent_conversation_operation WHERE"
                                    + " operation_id=?",
                            String.class,
                            op));
        }
    }

    @Test
    void readonlyFailureCanRetrySameOperationWithoutBecomingUnknown() throws Exception {
        try (var f = new ConversationExtensionsTest.Fixture()) {
            var requests = new AtomicInteger();
            var upstream =
                    com.sun.net.httpserver.HttpServer.create(
                            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext(
                    "/invoke",
                    exchange -> {
                        requests.incrementAndGet();
                        exchange.getRequestBody().readAllBytes();
                        exchange.sendResponseHeaders(503, -1);
                        exchange.close();
                    });
            upstream.start();
            try (var business = f.business()) {
                f.connector(upstream.getAddress().getPort());
                String id =
                        f.publish(
                                "read-retry",
                                List.of("business_read", "business_receipt"),
                                new Conversations.Features(false, false, Set.of("tickets")));
                var prepared =
                        business.prepare(
                                f.caller,
                                id,
                                "read",
                                new BusinessOperations.Prepare(
                                        "tickets",
                                        "read",
                                        "ticket:42",
                                        ApiPlatformTest.JSON.readTree("{\"note\":\"hello\"}")));
                String op = (String) prepared.get("operation_id");
                var invocation = f.invocation(id);
                for (int attempt = 0; attempt < 2; attempt++) {
                    var failure =
                            assertThrows(
                                    org.streamagent.domain.tools.ToolFailure.class,
                                    () -> business.invoke(invocation, op, false, false));
                    assertEquals("upstream_unavailable", failure.code());
                    assertFalse(failure.uncertain());
                }
                assertEquals(2, requests.get());
                assertEquals("PREPARED", business.view(f.caller, id, op).get("status"));
            } finally {
                upstream.stop(0);
            }
        }
    }
}
