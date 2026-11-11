package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;
import org.streamagent.worker.tools.examples.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@Tag("business-reference")
@Tag("cancellation")
@Tag("authorization")
class BusinessWriteGuardTest {
    @ParameterizedTest
    @ValueSource(strings = {"cancel", "revoke", "permission", "lease"})
    void checksExecutionAndAuthorizationAgainAfterPreflight(String change) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writes = new AtomicInteger();
        var permitted = new AtomicBoolean(true);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var httpThreads = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(httpThreads);
            server.createContext(
                    "/",
                    exchange -> {
                        try {
                            boolean read =
                                    exchange.getRequestURI().getPath().equals("/operations/get");
                            if (read) {
                                entered.countDown();
                                if (!release.await(5, TimeUnit.SECONDS))
                                    throw new IllegalStateException("preflight not released");
                            } else writes.incrementAndGet();
                            String body =
                                    "{\"schema_version\":1,\"operation_id\":\"guard-operation\",\"resource_type\":\"ticket\",\"resource_id\":\"ticket-a\",\"request_hash\":\""
                                            + "a".repeat(64)
                                            + "\",\"outcome\":\""
                                            + (read ? "PREPARED" : "APPLIED")
                                            + "\",\"receipt_id\":\""
                                            + (read ? "" : "note-guard")
                                            + "\"}";
                            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
            try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32);
                    var threads = Executors.newVirtualThreadPerTaskExecutor();
                    var client =
                            new ReferenceBusinessClient(
                                    "http://127.0.0.1:" + server.getAddress().getPort(),
                                    "guard-test-token",
                                    new ObjectMapper())) {
                var identity =
                        new SessionSecurity.Identity(
                                "tenant-a",
                                "alice",
                                Set.of(
                                        "runs:read",
                                        "runs:execute",
                                        "runs:cancel",
                                        "tools:write",
                                        "tool:example_ticket_add_note"),
                                Map.of(),
                                System.currentTimeMillis() + 60000);
                var credentials = n.f.store.create(UUID.randomUUID().toString(), identity);
                var binding =
                        n.f.store.attach(
                                credentials.session_id(),
                                credentials.resume_token(),
                                credentials.client_stream_id(),
                                0);
                var accepted = n.f.store.accept(binding, DurableStoreTest.command(1, "fixture"));
                var run = n.f.store.claim(accepted.runId(), "guard-worker", 60000);
                var settings =
                        new ToolSettings(
                                true,
                                true,
                                List.of("example_ticket_add_note"),
                                8,
                                3,
                                20000,
                                8000,
                                24000,
                                "");
                var registry =
                        new ToolRegistry(
                                settings,
                                n.f.store,
                                mock(KnowledgeService.class),
                                mock(MemoryService.class),
                                new ObjectMapper());
                new TicketBusinessTools(registry, client, new ObjectMapper());
                var engine = new ToolEngine(n.ledger, n.f.store, settings, n.telemetry, n.first);
                var security = mock(SessionSecurity.class);
                when(security.identity(anyString())).thenReturn(identity);
                doAnswer(
                                call -> {
                                    if (!permitted.get())
                                        throw new DurableStore.ProtocolException("unauthorized", 0);
                                    return null;
                                })
                        .when(security)
                        .requireTool(anyString(), anyString(), anyBoolean());
                ReflectionTestUtils.setField(engine, "security", security);
                var call =
                        new Models.ToolCall(
                                "provider-call",
                                "function",
                                new Models.FunctionCall(
                                        "example_ticket_add_note",
                                        "{\"operation_id\":\"guard-operation\"}"));
                var future =
                        threads.submit(
                                () ->
                                        engine.execute(
                                                run,
                                                call,
                                                1,
                                                registry.snapshot(),
                                                System.nanoTime() + TimeUnit.SECONDS.toNanos(20),
                                                ""));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    switch (change) {
                        case "cancel" ->
                                n.f.store.accept(
                                        binding,
                                        new DurableStore.Command(
                                                UUID.randomUUID().toString(),
                                                2,
                                                "interrupt",
                                                "",
                                                run.id(),
                                                null));
                        case "revoke" -> n.f.store.revoke(run.sessionId());
                        case "permission" -> permitted.set(false);
                        case "lease" ->
                                n.f.db.update(
                                        "UPDATE agent_run SET lease_until=0 WHERE run_id=?",
                                        run.id());
                    }
                    release.countDown();
                    assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
                    assertEquals(
                            0,
                            writes.get(),
                            "must not send a write after "
                                    + change
                                    + " during the read-only preflight");
                } finally {
                    release.countDown();
                }
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }
}
