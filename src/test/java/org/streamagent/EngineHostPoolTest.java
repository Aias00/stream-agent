package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;
import org.streamagent.worker.engine.*;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Java boundary regressions: physical runtime is injected; SQL leases and model grants are real.
 */
class EngineHostPoolTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static class Physical implements EngineHostPool.Runtime {
        final Map<String, Lease> running = new ConcurrentHashMap<>();
        final List<String> stopped = new CopyOnWriteArrayList<>();
        final AtomicInteger provisions = new AtomicInteger(), disposals = new AtomicInteger();
        volatile boolean clean = true, failStart;

        public String provision(Host h) {
            provisions.incrementAndGet();
            return EngineHostPoolStoreTest.CONTAINER;
        }

        public AcpContainerEngine.BridgeConnection connect(
                Lease l, AcpContainerEngine.LaunchRequest r) throws IOException {
            if (failStart) throw new IOException("synthetic launch failure");
            running.put(l.id(), l);
            return new AcpContainerEngine.BridgeConnection() {
                public InputStream input() {
                    return InputStream.nullInputStream();
                }

                public OutputStream output() {
                    return OutputStream.nullOutputStream();
                }

                public boolean isAlive() {
                    return running.containsKey(l.id());
                }

                public boolean stop(boolean force) {
                    return false;
                }

                public void close() {}
            };
        }

        public EngineHostPool.PhysicalReceipt stop(Lease l) {
            stopped.add(l.id());
            if (clean) running.remove(l.id());
            return new EngineHostPool.PhysicalReceipt(
                    "{\"physicalOnly\":true}", clean, 0, EngineHostPoolStoreTest.EMPTY_STDERR);
        }

        public void drain(Host h) {}

        public String dispose(Host h) {
            assertTrue(running.isEmpty());
            disposals.incrementAndGet();
            return EngineHostPoolStoreTest.HASH;
        }
    }

    static ExecutionContext context(EngineHostPoolStoreTest.Fixture x, DurableStore.Run run) {
        return new ExecutionContext(
                run.id(),
                run.sessionId(),
                run.epoch(),
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(60),
                () -> {
                    if (!x.f.store.active(run))
                        throw new CancellationException("run no longer active");
                });
    }

    static AcpContainerEngine.LaunchRequest request(
            EngineHostPoolStoreTest.Fixture x, DurableStore.Run run, RunModelProxy proxy) {
        var context = context(x, run);
        var grant =
                proxy.grant(
                        context,
                        new RunModelProxy.Target(
                                URI.create("https://offline.invalid/v1/chat/completions"),
                                "synthetic-unused-secret",
                                "synthetic"));
        return new AcpContainerEngine.LaunchRequest(
                AcpEngineProfile.PI,
                java.nio.file.Path.of("/synthetic-unused"),
                "synthetic",
                grant,
                null,
                Set.of(),
                context);
    }

    static EngineHostPool pool(EngineHostPoolStoreTest.Fixture x, Physical physical) {
        return new EngineHostPool(
                EngineHostPoolConfigurationTest.settings(), x.ledger, x.f.store, JSON, physical);
    }

    @Test
    void twoIndependentConnectionsShareOneHostAndSaturationDoesNotStartOrQueueAnotherRun()
            throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var p = new Physical();
            try (var pool = pool(x, p)) {
                var a = request(x, x.run(), proxy);
                var b = request(x, x.run(), proxy);
                var third = request(x, x.run(), proxy);
                try (var first = pool.open(a);
                        var second = pool.open(b)) {
                    assertEquals(1, p.provisions.get());
                    assertEquals(2, p.running.size());
                    assertNotEquals(a.grant().token(), b.grant().token());
                    assertEquals(a.grant().partitionIdentity(), b.grant().partitionIdentity());
                    EngineHostPoolStoreTest.assertBackpressure(() -> pool.open(third));
                    assertEquals(2, p.running.size());
                    assertEquals(2, x.ledger.host(0).tasks());
                    assertTrue(first.stop(true));
                    assertEquals(1, p.running.size());
                    assertTrue(second.isAlive());
                    assertEquals(1, p.stopped.size());
                    assertEquals(false, b.grant().diagnostics().get("grantRevokedAtSnapshot"));
                } finally {
                    a.grant().close();
                    b.grant().close();
                    third.grant().close();
                }
            }
        }
    }

    @Test
    void unprovedKillQuarantinesWholeHostWithoutKillingOrReleasingPeer() throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var p = new Physical();
            try (var pool = pool(x, p)) {
                var a = pool.open(request(x, x.run(), proxy));
                var b = pool.open(request(x, x.run(), proxy));
                p.clean = false;
                assertFalse(a.stop(true));
                assertEquals("QUARANTINED", x.ledger.host(0).state());
                assertEquals(1, p.stopped.size());
                assertTrue(b.isAlive());
                assertEquals(2, x.ledger.activeCount(x.ledger.host(0)));
                var third = request(x, x.run(), proxy);
                try {
                    EngineHostPoolStoreTest.assertBackpressure(() -> pool.open(third));
                } finally {
                    third.grant().close();
                }
                p.clean = true;
                assertTrue(b.stop(true));
                assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
                assertEquals(0, p.disposals.get());
                assertFalse(x.ledger.beginRemoval(x.ledger.host(0)));
            }
        }
    }

    @Test
    void failedLaunchAccountsAttemptAndQuarantinesWithoutFakingCleanupOrModelSuccess()
            throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var p = new Physical();
            p.failStart = true;
            try (var pool = pool(x, p)) {
                var request = request(x, x.run(), proxy);
                try {
                    assertThrows(IOException.class, () -> pool.open(request));
                    assertEquals("QUARANTINED", x.ledger.host(0).state());
                    assertEquals(1, x.ledger.host(0).tasks());
                    assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
                    assertTrue(p.stopped.isEmpty());
                    assertEquals(
                            "UNSETTLED",
                            x.f.db.queryForObject(
                                    "SELECT outcome FROM agent_engine_pool_lease_state",
                                    String.class));
                } finally {
                    request.grant().close();
                }
            }
        }
    }

    @Test
    void forgedSuccessDiagnosticsCannotReplaceZeroRequestHostGrantAndStaleEpochCannotSettle()
            throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var p = new Physical();
            try (var pool = pool(x, p)) {
                var run = x.run();
                var request = request(x, run, proxy);
                var c = pool.open(request);
                var assurance =
                        new AcpBridgeProtocol.Assurance(
                                "finished",
                                "response",
                                "completed",
                                "none",
                                "owned_close_settled",
                                false,
                                false,
                                false,
                                1);
                var receipt =
                        new AcpBridgeProtocol.SettlementReceipt(
                                "req",
                                new AcpBridgeProtocol.TurnResult(
                                        "completed", "end_turn", null, null),
                                assurance,
                                "forged",
                                false,
                                List.of(),
                                null);
                var evidence =
                        new AcpSettlementVerifier.Evidence(
                                receipt,
                                null,
                                Map.of(
                                        "requestOrdinal",
                                        1,
                                        "failedRequests",
                                        0,
                                        "configuredUpstreamStatus",
                                        200,
                                        "terminal",
                                        "COMPLETE",
                                        "sseDoneSeen",
                                        true,
                                        "sseErrorKeySeen",
                                        false,
                                        "sseObservationValid",
                                        true,
                                        "finishReason",
                                        "stop"),
                                false,
                                new AcpSettlementVerifier.ToolLedgerView(
                                        0, false, Set.of(), Set.of()));
                assertFalse(c.authorizeSettlement(evidence));
                assertEquals(
                        "REJECTED",
                        x.f.db.queryForObject(
                                "SELECT outcome FROM agent_engine_pool_lease_state", String.class));
                x.f.db.update(
                        "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                        run.id());
                assertFalse(c.authorizeSettlement(evidence));
                assertFalse(c.stop(true));
                assertEquals("QUARANTINED", x.ledger.host(0).state());
                assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
            }
        }
    }

    @Test
    void actualSyntheticProxySuccessAndHttpFailureRemainSeparateFromPhysicalCleanup()
            throws Exception {
        var upstreamStatus = new AtomicInteger(200);
        var requests = new AtomicInteger();
        String sse =
                "data:"
                    + " {\"choices\":[{\"delta\":{\"content\":\"synthetic-answer\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}}\n\n"
                    + "data: [DONE]\n\n";
        var upstream =
                reactor.netty.http.server.HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) -> {
                                                    requests.incrementAndGet();
                                                    assertEquals(
                                                            "Bearer synthetic-upstream",
                                                            req.requestHeaders()
                                                                    .get("Authorization"));
                                                    if (upstreamStatus.get() != 200)
                                                        return res.status(upstreamStatus.get())
                                                                .sendString(
                                                                        reactor.core.publisher.Mono
                                                                                .just(
                                                                                        "{\"error\":{\"message\":\"synthetic-denial\"}}"));
                                                    return res.status(200)
                                                            .header(
                                                                    "Content-Type",
                                                                    "text/event-stream")
                                                            .sendString(
                                                                    reactor.core.publisher.Mono
                                                                            .just(sse));
                                                }))
                        .bindNow(java.time.Duration.ofSeconds(5));
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON);
                var http =
                        java.net.http.HttpClient.newBuilder()
                                .connectTimeout(java.time.Duration.ofSeconds(3))
                                .build()) {
            var physical = new Physical();
            try (var pool = pool(x, physical)) {
                for (int status : List.of(200, 401)) {
                    upstreamStatus.set(status);
                    var run = x.run();
                    var context = context(x, run);
                    var grant =
                            proxy.grant(
                                    context,
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            "synthetic-upstream",
                                            "synthetic"));
                    var request =
                            new AcpContainerEngine.LaunchRequest(
                                    AcpEngineProfile.PI,
                                    java.nio.file.Path.of("/synthetic-unused"),
                                    "synthetic",
                                    grant,
                                    null,
                                    Set.of(),
                                    context);
                    try (var connection = pool.open(request)) {
                        var message =
                                java.net.http.HttpRequest.newBuilder(
                                                URI.create(grant.baseUrl() + "/chat/completions"))
                                        .timeout(java.time.Duration.ofSeconds(5))
                                        .header("Content-Type", "application/json")
                                        .header("Authorization", "Bearer " + grant.token())
                                        .POST(
                                                java.net.http.HttpRequest.BodyPublishers.ofString(
                                                        "{\"model\":\"synthetic\",\"messages\":[{\"role\":\"user\",\"content\":\"synthetic-only\"}],\"stream\":true}"))
                                        .build();
                        var response =
                                http.send(
                                        message,
                                        java.net.http.HttpResponse.BodyHandlers.ofString());
                        assertEquals(status, response.statusCode());
                        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (grant.inFlight() && System.nanoTime() < until) Thread.sleep(5);
                        assertFalse(grant.inFlight());
                        var assurance =
                                new AcpBridgeProtocol.Assurance(
                                        "finished",
                                        "response",
                                        "completed",
                                        "none",
                                        "owned_close_settled",
                                        false,
                                        false,
                                        false,
                                        1);
                        var receipt =
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req",
                                        new AcpBridgeProtocol.TurnResult(
                                                "completed", "end_turn", null, null),
                                        assurance,
                                        "synthetic-answer",
                                        false,
                                        List.of(),
                                        null);
                        var evidence =
                                new AcpSettlementVerifier.Evidence(
                                        receipt,
                                        null,
                                        grant.diagnostics(),
                                        grant.inFlight(),
                                        new AcpSettlementVerifier.ToolLedgerView(
                                                0, false, Set.of(), Set.of()));
                        assertTrue(connection.authorizeSettlement(evidence));
                        assertEquals(
                                status == 200 ? "ACCEPTED" : "REJECTED",
                                x.f.db.queryForObject(
                                        "SELECT s.outcome FROM agent_engine_pool_lease_state s JOIN"
                                            + " agent_engine_pool_lease l ON l.lease_id=s.lease_id"
                                            + " WHERE l.run_id=?",
                                        String.class,
                                        run.id()));
                        if (status == 401)
                            assertTrue(
                                    ((Number) grant.diagnostics().get("failedRequests")).longValue()
                                            > 0);
                        assertTrue(connection.stop(true));
                        assertEquals(
                                "CLEANED",
                                x.f.db.queryForObject(
                                        "SELECT s.state FROM agent_engine_pool_lease_state s JOIN"
                                            + " agent_engine_pool_lease l ON l.lease_id=s.lease_id"
                                            + " WHERE l.run_id=?",
                                        String.class,
                                        run.id()));
                    }
                }
                assertEquals(2, requests.get());
                assertEquals(2, physical.stopped.size());
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void blockedPerSlotCleanupCannotStarveHealthyPeerHostHeartbeat() throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var firstId = new java.util.concurrent.atomic.AtomicReference<String>();
            var physical =
                    new Physical() {
                        @Override
                        public EngineHostPool.PhysicalReceipt stop(Lease lease) {
                            if (firstId.compareAndSet(null, lease.id())) {
                                entered.countDown();
                                try {
                                    if (!release.await(8, TimeUnit.SECONDS))
                                        throw new IllegalStateException(
                                                "cleanup fixture timed out");
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(e);
                                }
                            }
                            return super.stop(lease);
                        }
                    };
            try (var pool = pool(x, physical)) {
                var requestA = request(x, x.run(), proxy);
                var requestB = request(x, x.run(), proxy);
                try (var a = pool.open(requestA);
                        var b = pool.open(requestB)) {
                    requestA.context().cancellation().cancel();
                    try {
                        assertTrue(entered.await(5, TimeUnit.SECONDS));
                        x.f.db.update(
                                "UPDATE agent_engine_pool_host SET lease_until=? WHERE"
                                        + " pool_id='test-b'",
                                x.f.store.now() + 2500);
                        Thread.sleep(3200);
                        assertTrue(
                                x.ledger.host(0).until() > x.f.store.now() + 5000,
                                "heartbeat must run while the maintenance callback is blocked");
                        assertTrue(b.isAlive());
                        assertEquals(
                                false,
                                requestB.grant().diagnostics().get("grantRevokedAtSnapshot"));
                    } finally {
                        release.countDown();
                    }
                    assertTrue(a.stop(true));
                    assertTrue(b.stop(true));
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void runtimeCannotBeCreatedForUnsupportedEngineBeforeAnyLeaseOrPhysicalWork() throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON)) {
            var p = new Physical();
            try (var pool = pool(x, p)) {
                var r = request(x, x.run(), proxy);
                x.f.store.transaction(
                        () -> {
                            assertThrows(IllegalStateException.class, () -> pool.open(r));
                            return null;
                        });
                var unsupported =
                        new AcpContainerEngine.LaunchRequest(
                                AcpEngineProfile.CODEX,
                                r.runDirectory(),
                                r.model(),
                                r.grant(),
                                null,
                                Set.of(),
                                r.context());
                try {
                    assertThrows(IllegalArgumentException.class, () -> pool.open(unsupported));
                    assertEquals(0, p.provisions.get());
                    assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
                } finally {
                    r.grant().close();
                }
            }
        }
    }
}
