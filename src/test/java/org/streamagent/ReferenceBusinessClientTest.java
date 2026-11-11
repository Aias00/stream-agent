package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.tools.*;
import org.streamagent.worker.tools.examples.*;

import java.util.concurrent.TimeUnit;

@Tag("business-reference")
class ReferenceBusinessClientTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static ToolRegistry.Invocation caller(String tenant, String user, String call) {
        return new ToolRegistry.Invocation(
                null, call, System.nanoTime() + TimeUnit.SECONDS.toNanos(10), "", tenant, user);
    }

    @Test
    @Tag("authorization")
    void forwardsTrustedIdentityAndBusinessEnforcesResourceAcl() throws Exception {
        try (var backend = new ReferenceBusinessFixture();
                var client =
                        new ReferenceBusinessClient(
                                backend.base, ReferenceBusinessFixture.TOKEN, JSON)) {
            var query = JSON.readTree("{\"query\":\"help\"}");
            assertEquals(
                    "tenant-b/faq",
                    client.call(
                                    caller("tenant-b", "alice", "faq"),
                                    "/knowledge/search",
                                    query,
                                    false)
                            .path("source")
                            .asText());
            var ticket = JSON.readTree("{\"ticket_id\":\"ticket-a\"}");
            assertEquals(
                    "open",
                    client.call(caller("tenant-a", "alice", "read"), "/tickets/get", ticket, false)
                            .path("status")
                            .asText());
            for (var identity : new String[][] {{"tenant-b", "alice"}, {"tenant-a", "bob"}}) {
                var failure =
                        assertThrows(
                                ToolFailure.class,
                                () ->
                                        client.call(
                                                caller(identity[0], identity[1], "denied"),
                                                "/tickets/get",
                                                ticket,
                                                false));
                assertFalse(failure.uncertain());
                assertEquals("business_request_rejected", failure.code());
            }
            int before = backend.state().path("requests").size();
            assertThrows(
                    ToolFailure.class,
                    () ->
                            client.call(
                                    caller("", "alice", "missing"), "/tickets/get", ticket, false));
            assertEquals(before, backend.state().path("requests").size());
        }
    }

    @Test
    @Tag("recovery")
    @Tag("idempotency")
    void businessOperationDeduplicatesAcrossDifferentToolCallsAndBackendRestarts()
            throws Exception {
        try (var backend = new ReferenceBusinessFixture();
                var client =
                        new ReferenceBusinessClient(
                                backend.base, ReferenceBusinessFixture.TOKEN, JSON)) {
            assertEquals(
                    200,
                    backend.prepare(
                                    "tenant-a",
                                    "alice",
                                    "stable-operation",
                                    "ticket-a",
                                    "Please investigate")
                            .statusCode());
            var first =
                    client.applyTicketOperation(
                            caller("tenant-a", "alice", "first-run-call"), "stable-operation");
            assertEquals("APPLIED", first.path("outcome").asText());
            backend.restart();
            var after =
                    client.applyTicketOperation(
                            caller("tenant-a", "alice", "different-run-call"), "stable-operation");
            assertEquals(first, after);
            assertEquals(1, backend.state().path("notes").asInt());
            assertEquals(
                    409,
                    backend.prepare(
                                    "tenant-a",
                                    "alice",
                                    "stable-operation",
                                    "ticket-a",
                                    "Different payload")
                            .statusCode());
            assertEquals(
                    first,
                    JSON.readTree(
                            backend.prepare(
                                            "tenant-a",
                                            "alice",
                                            "stable-operation",
                                            "ticket-a",
                                            "Please investigate")
                                    .body()));
        }
    }

    @Test
    @Tag("concurrency")
    @Tag("idempotency")
    void concurrentCallsCommitOnlyOneBusinessEffectAndReceipt() throws Exception {
        try (var backend = new ReferenceBusinessFixture();
                var client =
                        new ReferenceBusinessClient(
                                backend.base, ReferenceBusinessFixture.TOKEN, JSON);
                var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            assertEquals(
                    200,
                    backend.prepare(
                                    "tenant-a",
                                    "alice",
                                    "concurrent-operation",
                                    "ticket-a",
                                    "Concurrent note")
                            .statusCode());
            var gate = new java.util.concurrent.CountDownLatch(1);
            var futures =
                    new java.util.ArrayList<
                            java.util.concurrent.Future<com.fasterxml.jackson.databind.JsonNode>>();
            for (int i = 0; i < 8; i++) {
                String call = "call-" + i;
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    return client.applyTicketOperation(
                                            caller("tenant-a", "alice", call),
                                            "concurrent-operation");
                                }));
            }
            gate.countDown();
            var expected = futures.getFirst().get(10, TimeUnit.SECONDS);
            for (var future : futures) assertEquals(expected, future.get(10, TimeUnit.SECONDS));
            assertEquals("APPLIED", expected.path("outcome").asText());
            assertEquals(1, backend.state().path("notes").asInt());
        }
    }

    @Test
    @Tag("authorization")
    @Tag("boundary")
    void arbitraryOperationIdsCannotCreateWritesOrReadAnotherUsersReceipts() throws Exception {
        try (var backend = new ReferenceBusinessFixture();
                var client =
                        new ReferenceBusinessClient(
                                backend.base, ReferenceBusinessFixture.TOKEN, JSON)) {
            assertThrows(
                    ToolFailure.class,
                    () ->
                            client.applyTicketOperation(
                                    caller("tenant-a", "alice", "invented"), "model-invented"));
            assertEquals(
                    200,
                    backend.prepare(
                                    "tenant-a",
                                    "alice",
                                    "private-operation",
                                    "ticket-a",
                                    "Private note")
                            .statusCode());
            var body = JSON.readTree("{\"operation_id\":\"private-operation\"}");
            for (var identity : new String[][] {{"tenant-b", "alice"}, {"tenant-a", "bob"}}) {
                assertThrows(
                        ToolFailure.class,
                        () ->
                                client.call(
                                        caller(identity[0], identity[1], "read"),
                                        "/operations/get",
                                        body,
                                        false));
                assertThrows(
                        ToolFailure.class,
                        () ->
                                client.applyTicketOperation(
                                        caller(identity[0], identity[1], "write"),
                                        "private-operation"));
            }
            assertEquals(0, backend.state().path("notes").asInt());
        }
    }

    @Test
    @Tag("boundary")
    void rejectsUnsafeEndpointAndMalformedCredentials() throws Exception {
        for (String url :
                new String[] {
                    "http://example.com",
                    "https://user:password@example.com",
                    "https://example.com/?token=secret",
                    "https://example.com/#fragment",
                    "https://example.com/path"
                })
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ReferenceBusinessClient(url, ReferenceBusinessFixture.TOKEN, JSON));
        for (String token : new String[] {"", "bad\nheader", "token with space", "令牌"})
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ReferenceBusinessClient("http://127.0.0.1:18090", token, JSON));
    }
}
