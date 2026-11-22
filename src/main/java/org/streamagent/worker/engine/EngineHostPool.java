package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Engine-neutral two-level authority and physical runtime boundary. Never schedules business work.
 */
public final class EngineHostPool implements AcpContainerEngine.BridgeTransport, AutoCloseable {
    /**
     * Trusted runtime implementation must prove group absence and archive diagnostics before true.
     */
    public record PhysicalReceipt(String json, boolean clean, int stderrBytes, String stderrHash) {}

    public interface Runtime extends AutoCloseable {
        String provision(Host host) throws IOException;

        default void activate(Host host) throws IOException {}

        default String health(Host host) throws IOException {
            return "OPEN";
        }

        AcpContainerEngine.BridgeConnection connect(
                Lease lease, AcpContainerEngine.LaunchRequest request) throws IOException;

        PhysicalReceipt stop(Lease lease) throws IOException;

        void drain(Host host) throws IOException;

        /**
         * Exact owned-container removal after peers drain; return hash of independent absence
         * proof.
         */
        String dispose(Host host) throws IOException;

        default void close() {}
    }

    private final EngineHostPoolSettings settings;
    private final EngineHostPoolStore ledger;
    private final DurableStore store;
    private final ObjectMapper json;
    private final Runtime runtime;
    private final Map<String, Connection> active = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ScheduledExecutorService timer;

    public EngineHostPool(
            EngineHostPoolSettings settings,
            EngineHostPoolStore ledger,
            DurableStore store,
            ObjectMapper json,
            Runtime runtime) {
        if (!settings.enabled()) throw new IllegalArgumentException("engine host pool is disabled");
        this.settings = settings;
        this.ledger = ledger;
        this.store = store;
        this.json = json;
        this.runtime = runtime;
        // Reconciliation only marks expired authority UNKNOWN. It never adopts/replays prior work.
        ledger.reconcileExpired();
        timer =
                Executors.newScheduledThreadPool(
                        2, Thread.ofPlatform().daemon().name("engine-host-pool-", 0).factory());
        long heartbeatMs = Math.max(100, Math.min(1000, ledger.configuration().leaseMs() / 3));
        // Physical stop/census can block. It must not starve a healthy peer's host authority.
        timer.scheduleWithFixedDelay(
                () -> {
                    if (closed.get()) return;
                    try {
                        for (var host : ledger.hosts())
                            if (host.controller().equals(ledger.configuration().controller()))
                                ledger.heartbeat(host);
                    } catch (RuntimeException unavailable) {
                        /* expiration remains fenced; never revive UNKNOWN */
                    }
                },
                heartbeatMs,
                heartbeatMs,
                TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(
                () -> {
                    try {
                        tick();
                    } catch (Exception unavailable) {
                        /* no success/cleanup inferred */
                    }
                },
                1000,
                1000,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public AcpContainerEngine.BridgeConnection open(AcpContainerEngine.LaunchRequest request)
            throws IOException {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException(
                    "physical pool execution requires committed lease authority outside an"
                            + " enclosing transaction");
        settings.requireSupported(request.profile());
        if (request.grant().protocol() != ProxyProtocol.OPENAI_CHAT)
            throw new IllegalArgumentException(
                    "Pi-first host pool requires OpenAI Chat model route");
        if (!request.allowedTools().isEmpty() && request.toolServer() == null)
            throw new IllegalArgumentException("allowed pool tools require a host tool server");
        request.context().checkActive();
        if (closed.get()) throw new EngineEvent.Failure(EngineEvent.Code.BACKPRESSURE);
        DurableStore.Run run = store.run(request.context().runId());
        if (run == null
                || run.epoch() != request.context().epoch()
                || !run.sessionId().equals(request.context().sessionId()))
            throw new CancellationException("engine pool context fenced");
        var input =
                new Admission(
                        request.profile().key(),
                        settings.image(),
                        ledger.configuration().hash(),
                        settings.resourceFingerprint(),
                        request.grant().partitionIdentity(),
                        request.allowedTools());
        var lease = ledger.acquire(run, input);
        AcpContainerEngine.BridgeConnection delegate = null;
        try {
            if (lease.host().state().equals("PROVISIONING")) {
                String container = runtime.provision(lease.host());
                if (!ledger.containerCreated(lease, run, container))
                    throw new CancellationException("engine container create completion fenced");
                runtime.activate(ledger.host(lease.host().index()));
                request.context().checkActive();
                if (!ledger.ready(lease, run, container))
                    throw new CancellationException("engine host provision completion fenced");
            }
            lease =
                    new Lease(
                            lease.id(),
                            ledger.host(lease.host().index()),
                            lease.slot(),
                            lease.generation(),
                            lease.partition(),
                            lease.runId(),
                            lease.sessionId(),
                            lease.epoch(),
                            lease.workerOwner(),
                            lease.createdAt());
            request.context().checkActive();
            if (!ledger.running(lease, run))
                throw new CancellationException("engine process start fenced");
            delegate = runtime.connect(lease, request);
            var connection = new Connection(lease, run, request, delegate);
            active.put(lease.id(), connection);
            request.context().checkActive();
            return connection;
        } catch (IOException | RuntimeException failure) {
            var registered = active.remove(lease.id());
            if (registered != null) registered.close();
            else if (delegate != null) delegate.close();
            ledger.quarantine(lease.host());
            throw failure;
        }
    }

    public void requireSupported(AcpEngineProfile profile) {
        settings.requireSupported(profile);
    }

    private final class Connection implements AcpContainerEngine.BridgeConnection {
        final Lease lease;
        final DurableStore.Run run;
        final AcpContainerEngine.LaunchRequest request;
        final AcpContainerEngine.BridgeConnection delegate;
        final AtomicBoolean closing = new AtomicBoolean();
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean clean;

        Connection(
                Lease lease,
                DurableStore.Run run,
                AcpContainerEngine.LaunchRequest request,
                AcpContainerEngine.BridgeConnection delegate) {
            this.lease = lease;
            this.run = run;
            this.request = request;
            this.delegate = delegate;
        }

        public InputStream input() {
            return delegate.input();
        }

        public OutputStream output() {
            return delegate.output();
        }

        public boolean isAlive() {
            return !clean;
        }

        public EngineEvent.Code exitFailure() {
            return delegate.exitFailure();
        }

        public String workingDirectory() {
            return delegate.workingDirectory();
        }

        public Map<String, String> modelEnvironment(Map<String, String> original) {
            return delegate.modelEnvironment(original);
        }

        public Map<String, Object> toolManifest(Map<String, Object> original) {
            return delegate.toolManifest(original);
        }

        public boolean authorizeSettlement(AcpSettlementVerifier.Evidence evidence) {
            if (closing.get()) return false;
            try {
                request.context().checkActive();
            } catch (CancellationException fenced) {
                return false;
            }
            var claimedVerdict = AcpSettlementVerifier.verify(evidence);
            // Caller-supplied diagnostics cannot replace the live, lease-bound host grant.
            evidence =
                    new AcpSettlementVerifier.Evidence(
                            evidence.receipt(),
                            evidence.observations(),
                            request.grant().diagnostics(),
                            request.grant().inFlight(),
                            request.toolServer() == null
                                    ? new AcpSettlementVerifier.ToolLedgerView(
                                            0, false, Set.of(), request.allowedTools())
                                    : request.toolServer().settlementView(request.allowedTools()));
            var verdict = AcpSettlementVerifier.verify(evidence);
            String outcome =
                    verdict instanceof AcpSettlementVerifier.Verdict.Accepted
                            ? "ACCEPTED"
                            : verdict instanceof AcpSettlementVerifier.Verdict.Aborted
                                    ? "ABORTED"
                                    : "REJECTED";
            try {
                return ledger.settle(
                                lease,
                                run,
                                outcome,
                                TextTerms.hash(json.writeValueAsString(evidence)))
                        && claimedVerdict.equals(verdict);
            } catch (IOException | RuntimeException failure) {
                return false;
            }
        }

        public boolean stop(boolean force) {
            close();
            try {
                done.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return clean;
        }

        public void close() {
            if (!closing.compareAndSet(false, true)) return;
            try {
                // Stop only this physical lease. Revocation/closing channels never means success.
                PhysicalReceipt proof = null;
                try {
                    proof = runtime.stop(lease);
                } catch (IOException | RuntimeException unavailable) {
                }
                boolean teardown = true;
                try {
                    request.grant().close();
                } catch (RuntimeException unavailable) {
                    teardown = false;
                }
                try {
                    if (request.toolServer() != null) request.toolServer().close();
                } catch (RuntimeException unavailable) {
                    teardown = false;
                }
                try {
                    delegate.close();
                } catch (RuntimeException unavailable) {
                    teardown = false;
                }
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (request.grant().inFlight() && System.nanoTime() < until) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        teardown = false;
                        break;
                    }
                }
                if (request.grant().inFlight()) teardown = false;
                if (request.toolServer() != null
                        && request.toolServer()
                                .settlementView(request.allowedTools())
                                .hasDanglingCalls()) teardown = false;
                if (proof != null && proof.clean() && teardown)
                    try {
                        clean =
                                ledger.release(
                                        lease,
                                        run,
                                        proof.json(),
                                        proof.stderrBytes(),
                                        proof.stderrHash());
                    } catch (CancellationException fenced) {
                    }
                if (!clean) ledger.quarantine(lease.host());
            } catch (RuntimeException uncertain) {
                try {
                    ledger.quarantine(lease.host());
                } catch (RuntimeException unavailable) {
                    /* retain active ledger for UNKNOWN reconciliation */
                }
            } finally {
                active.remove(lease.id(), this);
                done.countDown();
            }
        }
    }

    public void tick() throws IOException {
        if (closed.get()) return;
        ledger.reconcileExpired();
        ledger.retireExpired();
        for (var c : List.copyOf(active.values())) {
            boolean live = false;
            try {
                c.request.context().checkActive();
                live = ledger.owned(c.lease, c.run);
            } catch (CancellationException fenced) {
            }
            if (!live) c.close();
        }
        for (var h : ledger.hosts()) {
            if (!h.controller().equals(ledger.configuration().controller())) continue;
            if (h.state().equals("PROVISIONING")) {
                ledger.heartbeat(h);
                continue;
            }
            if (Set.of("READY", "DRAINING", "QUARANTINED").contains(h.state())) {
                String health;
                try {
                    health = runtime.health(h);
                } catch (IOException unavailable) {
                    ledger.quarantine(h);
                    continue;
                }
                if (health.equals("QUARANTINED")) ledger.quarantine(h);
                else if (health.equals("DRAINING")) ledger.drain(h);
                if (!ledger.heartbeat(h)) continue;
                h = ledger.host(h.index());
            }
            if (Set.of("DRAINING", "QUARANTINED").contains(h.state())) {
                runtime.drain(h);
                if (ledger.beginRemoval(h)) {
                    var removing = ledger.host(h.index());
                    try {
                        String proof = runtime.dispose(removing);
                        ledger.disposed(removing, removing.container(), proof);
                    } catch (IOException | RuntimeException unavailable) {
                        ledger.quarantine(removing);
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        timer.shutdownNow();
        // Application shutdown revokes its owned runs. Recycling/drain never stops healthy peers.
        for (var c : List.copyOf(active.values())) c.close();
        for (var h : ledger.hosts())
            if (h.controller().equals(ledger.configuration().controller())) ledger.drain(h);
        runtime.close();
    }
}
