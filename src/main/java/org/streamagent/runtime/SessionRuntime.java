package org.streamagent.runtime;

import io.grpc.Status;
import io.grpc.stub.*;

import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.rpc.IdentityFailure;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;

/** RPC owns a connection, not task execution. Durable events are always read in DB order. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase
        implements AutoCloseable {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(SessionRuntime.class);
    private final DurableStore store;
    private final org.streamagent.infrastructure.output.OutputLog log;
    private final org.streamagent.infrastructure.output.AudioStorage blobs;
    private final TransportSettings settings;
    private final org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;
    private final org.streamagent.domain.security.SessionSecurity security;
    private final Semaphore connections;
    private final ConnectionReleases releases;
    private final ScheduledThreadPoolExecutor timer =
            new ScheduledThreadPoolExecutor(
                    2, Thread.ofPlatform().name("runtime-timer-", 0).factory());
    private final ThreadFactory connectionThreads =
            Thread.ofVirtual().name("runtime-connection-", 0).factory();
    private final java.util.Set<Connection> attached = ConcurrentHashMap.newKeySet();
    // Connect, rotation and shutdown all hold the Runtime monitor.
    private final ArrayDeque<Connection> maintenanceOrder = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<Connection> heartbeatOrder = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<String, java.util.Set<Connection>> sessions =
            new ConcurrentHashMap<>();
    private final AutoCloseable outputSubscription;
    private final java.util.concurrent.atomic.AtomicBoolean maintenanceWakeScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final RuntimeMaintenanceSettings maintenance;
    private final GrpcFlowControlSettings flowControl;
    private final ExecutorService maintenanceThreads =
            Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("runtime-maintenance-", 0).factory());
    private final Semaphore maintenanceSlots;
    private final Semaphore heartbeatSlots = new Semaphore(1);
    private final Semaphore identityChecks;
    private volatile boolean stopped;

    public SessionRuntime(
            DurableStore store,
            org.streamagent.infrastructure.output.OutputLog log,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            TransportSettings settings,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry) {
        this(store, log, blobs, settings, telemetry, null);
    }

    public SessionRuntime(
            DurableStore store,
            org.streamagent.infrastructure.output.OutputLog log,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            TransportSettings settings,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,
            org.streamagent.domain.security.SessionSecurity security) {
        this(store, log, blobs, settings, telemetry, security, new RuntimeMaintenanceSettings());
    }

    public SessionRuntime(
            DurableStore store,
            org.streamagent.infrastructure.output.OutputLog log,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            TransportSettings settings,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,
            org.streamagent.domain.security.SessionSecurity security,
            RuntimeMaintenanceSettings maintenance) {
        this(
                store,
                log,
                blobs,
                settings,
                telemetry,
                security,
                maintenance,
                new GrpcFlowControlSettings());
    }

    public SessionRuntime(
            DurableStore store,
            org.streamagent.infrastructure.output.OutputLog log,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            TransportSettings settings,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,
            org.streamagent.domain.security.SessionSecurity security,
            RuntimeMaintenanceSettings maintenance,
            GrpcFlowControlSettings flowControl) {
        this.telemetry = telemetry;
        this.store = store;
        this.log = log;
        this.blobs = blobs;
        this.settings = settings;
        this.security = security;
        this.connections = new Semaphore(settings.maxConnections());
        this.flowControl = flowControl;
        outputSubscription = log.subscribe(this::outputAvailable);
        this.maintenance = maintenance;
        this.maintenanceSlots = new Semaphore(maintenance.concurrency());
        identityChecks = new Semaphore(maintenance.concurrency());
        timer.setRemoveOnCancelPolicy(true);
        releases =
                new ConnectionReleases(
                        store, telemetry, Math.min(settings.maxConnections(), 8192), 2);
        telemetry.gauge("agent.runtime.connections", v -> attached.size(), this);
        telemetry.gauge(
                "agent.runtime.connection.slots.inuse",
                v -> settings.maxConnections() - connections.availablePermits(),
                this);
        telemetry.gauge(
                "agent.runtime.maintenance.active",
                v -> maintenance.concurrency() - maintenanceSlots.availablePermits(),
                this);
        telemetry.gauge(
                "agent.runtime.heartbeat.maintenance.active",
                v -> 1 - heartbeatSlots.availablePermits(),
                this);
        telemetry.gauge(
                "agent.runtime.identity.check.active",
                v -> maintenance.concurrency() - identityChecks.availablePermits(),
                this);
        timer.scheduleWithFixedDelay(
                this::scheduleMaintenance,
                maintenance.intervalMs(),
                maintenance.intervalMs(),
                TimeUnit.MILLISECONDS);
    }

    private record PendingCheck(
            Connection connection, DurableStore.Binding binding, boolean renew, long notified) {}

    private void outputAvailable(String session, long seq) {
        var local = sessions.get(session);
        if (local == null || seq < 1) return;
        for (var connection : local) {
            connection.notified.incrementAndGet();
            connection.nextPollAt = 0;
        }
        wakeMaintenance();
    }

    private void wakeMaintenance() {
        // One shared wakeup per burst, not one database task per token or heartbeat.
        if (!stopped && maintenanceWakeScheduled.compareAndSet(false, true))
            try {
                timer.schedule(
                        () -> {
                            maintenanceWakeScheduled.set(false);
                            scheduleMaintenance();
                        },
                        5,
                        TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                maintenanceWakeScheduled.set(false);
            }
    }

    private synchronized void scheduleMaintenance() {
        if (stopped) return;
        if (attached.isEmpty()) {
            maintenanceOrder.clear();
            heartbeatOrder.clear();
            return;
        }
        scheduleHeartbeats();
        int remaining = maintenanceOrder.size();
        var deferredRenewals = new ArrayList<Connection>();
        try {
            while (remaining > 0 && !stopped) {
                if (!maintenanceSlots.tryAcquire()) return;
                var batch = new ArrayList<PendingCheck>();
                long at = System.nanoTime();
                while (remaining > 0 && batch.size() < maintenance.batchSize()) {
                    var connection = maintenanceOrder.poll();
                    remaining--;
                    if (connection == null) break;
                    if (connection.closed) continue;
                    var binding = connection.binding;
                    long renewMs = store.connectionRenewMs();
                    boolean renew =
                            binding != null
                                    && renewMs != Long.MAX_VALUE
                                    && at >= connection.renewalRetryAt
                                    && at - connection.connectionRenewedAt
                                            >= TimeUnit.MILLISECONDS.toNanos(renewMs);
                    if (!renew && at < connection.nextPollAt) {
                        maintenanceOrder.offer(connection);
                        continue;
                    }
                    if (!connection.drainPending.compareAndSet(false, true)) {
                        if (renew) deferredRenewals.add(connection);
                        else maintenanceOrder.offer(connection);
                        continue;
                    }
                    // Stable rotation survives admission/map resizing; busy due renewals retry
                    // first.
                    maintenanceOrder.offer(connection);
                    batch.add(
                            new PendingCheck(
                                    connection, binding, renew, connection.notified.get()));
                }
                if (batch.isEmpty()) {
                    maintenanceSlots.release();
                    continue;
                }
                try {
                    maintenanceThreads.execute(() -> maintain(batch, maintenanceSlots));
                } catch (RejectedExecutionException ex) {
                    maintenanceSlots.release();
                    batch.forEach(check -> check.connection().drainPending.set(false));
                }
            }
        } finally {
            for (int i = deferredRenewals.size() - 1; i >= 0; i--)
                if (!deferredRenewals.get(i).closed)
                    maintenanceOrder.offerFirst(deferredRenewals.get(i));
        }
    }

    private void scheduleHeartbeats() {
        if (!heartbeatSlots.tryAcquire()) return;
        var batch = new ArrayList<PendingCheck>();
        int remaining = heartbeatOrder.size();
        while (remaining-- > 0 && batch.size() < maintenance.batchSize()) {
            var connection = heartbeatOrder.poll();
            if (connection == null) break;
            if (connection.closed || !connection.heartbeatWaiting || connection.binding == null) {
                connection.heartbeatQueued.set(false);
                if (!connection.closed && connection.heartbeatWaiting)
                    connection.requestHeartbeatCheck();
                continue;
            }
            if (!connection.drainPending.compareAndSet(false, true)) {
                heartbeatOrder.offer(connection);
                continue;
            }
            connection.heartbeatQueued.set(false);
            // Read committed epoch/expiry without taking tenant or renewal locks.
            batch.add(
                    new PendingCheck(
                            connection, connection.binding, false, connection.notified.get()));
        }
        if (batch.isEmpty()) {
            heartbeatSlots.release();
            return;
        }
        try {
            maintenanceThreads.execute(() -> maintain(batch, heartbeatSlots));
        } catch (RejectedExecutionException ex) {
            heartbeatSlots.release();
            batch.forEach(check -> check.connection().drainPending.set(false));
        }
    }

    private void maintain(List<PendingCheck> batch, Semaphore slots) {
        long observedAt = System.nanoTime();
        try {
            var bindings =
                    batch.stream().map(PendingCheck::binding).filter(Objects::nonNull).toList();
            var renewing =
                    batch.stream().filter(PendingCheck::renew).map(PendingCheck::binding).toList();
            var checkpoints =
                    bindings.isEmpty()
                            ? Map.<DurableStore.Binding, DurableStore.ConnectionCheckpoint>of()
                            : store.connectionCheckpoints(bindings, renewing);
            if (!bindings.isEmpty()) telemetry.event("runtime.connection_checkpoint", "success");
            for (var check : batch) {
                var checkpoint = check.binding() == null ? null : checkpoints.get(check.binding());
                // Renewal/quota locks precede the metadata read and must not age unread data.
                long readAt =
                        checkpoint != null && checkpoint.readStartedAtNanos() != 0
                                ? checkpoint.readStartedAtNanos()
                                : observedAt;
                check.connection().maintenanceResult(check, checkpoint, readAt, false);
            }
        } catch (RuntimeException ex) {
            LOG.debug("Connection checkpoint failed", ex);
            telemetry.event("runtime.connection_checkpoint", "error");
            for (var check : batch)
                check.connection().maintenanceResult(check, null, observedAt, true);
        } finally {
            slots.release();
            // Refill a freed slot immediately. Waiting for the next timer tick would cap
            // coverage at concurrency * batchSize / interval (only 5120 sessions/s by default).
            scheduleMaintenance();
        }
    }

    @Override
    public synchronized StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var rpc = (ServerCallStreamObserver<ServerEvent>) response;
        try {
            log.requireDelivery();
        } catch (
                org.streamagent.infrastructure.output.RedisOutputNotifications.Unavailable
                        failure) {
            response.onError(
                    Status.UNAVAILABLE
                            .withDescription("realtime delivery unavailable")
                            .asRuntimeException());
            return new StreamObserver<>() {
                public void onNext(ClientEvent event) {}

                public void onError(Throwable error) {}

                public void onCompleted() {}
            };
        }
        if (stopped || !connections.tryAcquire()) {
            response.onError(
                    Status.RESOURCE_EXHAUSTED
                            .withDescription("connection limit")
                            .asRuntimeException());
            return new StreamObserver<>() {
                public void onNext(ClientEvent e) {}

                public void onError(Throwable t) {}

                public void onCompleted() {}
            };
        }
        final Connection state;
        try {
            rpc.disableAutoRequest();
            state = new Connection(response);
        } catch (RuntimeException | Error failure) {
            connections.release();
            throw failure;
        }
        attached.add(state);
        maintenanceOrder.offer(state);
        try {
            rpc.setOnCancelHandler(state::close);
            rpc.setOnReadyHandler(state::writeReady);
            if (!state.closed) rpc.request(1);
        } catch (RuntimeException | Error failure) {
            state.close();
            throw failure;
        }
        return new StreamObserver<>() {
            public void onNext(ClientEvent event) {
                state.submit(
                        event.getSerializedSize(),
                        () -> {
                            try {
                                state.handle(event);
                            } finally {
                                if (!state.closed) rpc.request(1);
                            }
                        });
            }

            public void onError(Throwable t) {
                state.close();
            }

            public void onCompleted() {
                synchronized (response) {
                    if (!state.closed) {
                        try {
                            response.onCompleted();
                        } finally {
                            state.close();
                        }
                    }
                }
            }
        };
    }

    @Override
    public synchronized void close() {
        stopped = true;
        attached.forEach(Connection::close);
        maintenanceOrder.clear();
        heartbeatOrder.clear();
        timer.shutdown();
        maintenanceThreads.shutdown();
        releases.close();
        if (outputSubscription != null)
            try {
                outputSubscription.close();
            } catch (Exception ignored) {
            }
    }

    private final class Connection {
        final StreamObserver<ServerEvent> out;
        final ThreadPoolExecutor loop =
                new ThreadPoolExecutor(
                        1,
                        1,
                        0,
                        TimeUnit.MILLISECONDS,
                        new LinkedBlockingQueue<>(settings.queueEvents()),
                        connectionThreads) {
                    @Override
                    protected void terminated() {
                        connections.release();
                    }
                };
        final java.util.concurrent.atomic.AtomicBoolean drainPending =
                new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean heartbeatQueued =
                new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicLong notified =
                new java.util.concurrent.atomic.AtomicLong();
        final ByteArrayOutputStream audio = new ByteArrayOutputStream();
        volatile DurableStore.Binding binding;
        org.streamagent.domain.security.SessionSecurity.Identity caller;

        final java.util.ArrayDeque<ServerEvent> pending = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<SentEvent> unacked = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<String> heartbeats = new java.util.ArrayDeque<>();
        int pendingBytes;
        int unackedBytes;
        long sentCursor;
        long snapshotCursor;
        ScheduledFuture<?> writeDeadline;
        long writeBlockedAt;
        boolean outputAuthorizationPending;
        final java.util.concurrent.atomic.AtomicInteger inboundBytes =
                new java.util.concurrent.atomic.AtomicInteger();
        final long openedAt = System.nanoTime();
        long lastInput = openedAt, ackProgress = lastInput, lastProbeAt = openedAt;
        long rateAt = lastInput;
        double tokens = settings.commandBurst();
        long cursor, received;
        long persistedAck;
        int pendingAckCount;
        ScheduledFuture<?> ackFlush;
        volatile long nextPollAt;
        volatile long connectionRenewedAt = openedAt, renewalRetryAt;
        long checkpointAt, checkpointValidUntil;
        int pollDelayMs = 100;
        boolean activeRun;
        boolean overrun, readySent;
        volatile boolean closed, heartbeatWaiting;

        Connection(StreamObserver<ServerEvent> out) {
            this.out = out;
        }

        void maintenanceResult(
                PendingCheck check,
                DurableStore.ConnectionCheckpoint checkpoint,
                long observedAt,
                boolean failed) {
            try {
                loop.execute(
                        () -> {
                            try {
                                safe(
                                        () -> {
                                            if (failed) {
                                                terminate(
                                                        "connection storage unavailable; reconnect"
                                                                + " to retry");
                                                return;
                                            }
                                            if (check.binding() != binding) {
                                                nextPollAt = 0;
                                                return;
                                            }
                                            if (binding != null && checkpoint == null) {
                                                terminateStale("stale or expired connection");
                                                return;
                                            }
                                            if (check.renew()) {
                                                if (checkpoint != null && checkpoint.renewed()) {
                                                    connectionRenewedAt = observedAt;
                                                    renewalRetryAt = 0;
                                                } else {
                                                    renewalRetryAt =
                                                            System.nanoTime()
                                                                    + TimeUnit.MILLISECONDS.toNanos(
                                                                            Math.max(
                                                                                            100,
                                                                                            maintenance
                                                                                                    .intervalMs())
                                                                                    + ThreadLocalRandom
                                                                                            .current()
                                                                                            .nextLong(
                                                                                                    25));
                                                    telemetry.event(
                                                            "runtime.connection_renewal",
                                                            "deferred");
                                                }
                                            }
                                            if (checkpoint != null) {
                                                if (fresh(checkpoint, observedAt)) {
                                                    checkpointAt = observedAt;
                                                    checkpointValidUntil = checkpoint.validUntil();
                                                } else
                                                    telemetry.event(
                                                            "runtime.connection_checkpoint",
                                                            "stale");
                                            }
                                            // Also pace unbound streams, exhausted ACK windows and
                                            // blocked consumers.
                                            nextPollAt =
                                                    Math.max(
                                                            nextPollAt,
                                                            System.nanoTime()
                                                                    + TimeUnit.MILLISECONDS.toNanos(
                                                                            maintenance
                                                                                    .intervalMs()));
                                            drain(checkpoint, observedAt);
                                            if (!closed && !heartbeats.isEmpty()) {
                                                if (recentCheckpoint()
                                                        && pending.isEmpty()
                                                        && ((ServerCallStreamObserver<ServerEvent>)
                                                                        out)
                                                                .isReady()) {
                                                    while (!closed && !heartbeats.isEmpty()) {
                                                        send(
                                                                ServerEvent.newBuilder()
                                                                        .setType("heartbeat.pong")
                                                                        .setRequestId(
                                                                                heartbeats.remove())
                                                                        .build());
                                                        telemetry.event(
                                                                "runtime.heartbeat",
                                                                "batched_reply");
                                                    }
                                                    heartbeatWaiting = !heartbeats.isEmpty();
                                                } else if (pending.isEmpty()
                                                        && ((ServerCallStreamObserver<ServerEvent>)
                                                                        out)
                                                                .isReady()) nextPollAt = 0;
                                            }
                                            // Preserve a wakeup that arrived while this checkpoint
                                            // was in flight.
                                            if (notified.get() != check.notified()
                                                    && cursor - received < 32
                                                    && pending.isEmpty()
                                                    && ((ServerCallStreamObserver<ServerEvent>) out)
                                                            .isReady()) nextPollAt = 0;
                                        });
                            } finally {
                                drainPending.set(false);
                            }
                        });
            } catch (RejectedExecutionException ex) {
                drainPending.set(false);
                if (!closed) terminate("connection queue full");
            }
        }

        void submit(int bytes, Runnable action) {
            if (closed) return;
            if (loop.getQueue().size() >= settings.queueEvents()
                    || inboundBytes.addAndGet(bytes) > settings.queueBytes()) {
                terminate("connection queue full");
                return;
            }
            try {
                loop.execute(
                        () -> {
                            try {
                                safe(action);
                            } finally {
                                inboundBytes.addAndGet(-bytes);
                            }
                        });
            } catch (RejectedExecutionException ex) {
                inboundBytes.addAndGet(-bytes);
                if (!closed) terminate("connection queue full");
            }
        }

        void safe(Runnable action) {
            if (closed) return;
            try {
                action.run();
            } catch (org.streamagent.domain.security.TenantGovernance.Limited ex) {
                if (binding == null) terminate("tenant connection quota exceeded");
                else
                    send(
                            ServerEvent.newBuilder()
                                    .setType("command.nack")
                                    .setText("tenant_quota_exceeded")
                                    .build());
            } catch (DurableStore.ProtocolException ex) {
                send(
                        ServerEvent.newBuilder()
                                .setType("command.nack")
                                .setText(ex.code)
                                .setExpectedClientSeq(ex.expected)
                                .build());
            } catch (Exception ex) {
                LOG.debug("Connection action failed", ex);
                terminate("output storage or payload unavailable; reconnect to retry");
            }
        }

        void handle(ClientEvent event) throws RuntimeException {
            if (!event.hasHeartbeat()) {
                nextPollAt = 0;
                pollDelayMs = 100;
            }
            lastInput = System.nanoTime();
            if (event.getSerializedSize() > settings.maxFrameBytes() + 1024) {
                terminate("message too large");
                return;
            }
            if (event.hasResume()) {
                if (binding != null)
                    throw new DurableStore.ProtocolException("already_attached", 0);
                var r = event.getResume();
                String proof = r.getIdentityToken();
                if (security != null) {
                    try {
                        caller =
                                security.currentCaller(
                                        r.getSessionId(),
                                        proof.startsWith("Bearer ") ? proof : "Bearer " + proof,
                                        "runs:read",
                                        true);
                    } catch (DurableStore.ProtocolException failure) {
                        if (security.enabled()) {
                            terminateIdentity();
                            return;
                        }
                        throw failure;
                    }
                    if (security.enabled())
                        store.refreshIdentity(
                                r.getSessionId(),
                                r.getResumeToken(),
                                r.getClientStreamId(),
                                caller);
                }
                binding =
                        store.attach(
                                r.getSessionId(),
                                r.getResumeToken(),
                                r.getClientStreamId(),
                                r.getLastServerSeq());
                cursor = r.getLastServerSeq();
                sessions.compute(
                        binding.sessionId(),
                        (id, local) -> {
                            if (local == null) local = ConcurrentHashMap.newKeySet();
                            local.add(this);
                            return local;
                        });
                connectionRenewedAt = System.nanoTime();
                activeRun = store.hasActiveRun(binding.sessionId());
                received = cursor;
                sentCursor = cursor;
                if (cursor < binding.floor()) {
                    var snapshot = store.snapshot(binding.sessionId());
                    cursor = ((Number) snapshot.get("server_seq")).longValue();
                    snapshotCursor = cursor;
                    send(
                            ServerEvent.newBuilder()
                                    .setType("recovery.gap")
                                    .setText(
                                            "Output retention window expired; restored a snapshot.")
                                    .setStateJson(store.json(snapshot))
                                    .build());
                }
                // Attach supplied a durable high-water mark. A caught-up resume has
                // nothing to read; later maintenance uses fresh checkpoints for new output.
                drain(null, 0, cursor >= binding.highWater());
                ready();
                return;
            }
            if (binding == null) throw new DurableStore.ProtocolException("resume_required", 0);
            // Heartbeats never compete with commands for per-connection authorization reads.
            // An expired checkpoint must be refreshed by the bounded batch maintenance path.
            if (event.hasHeartbeat()) {
                if (event.getHeartbeat().length() > 64) {
                    terminate("heartbeat ID too long");
                    return;
                }
                if (recentCheckpoint()
                        && pending.isEmpty()
                        && ((ServerCallStreamObserver<ServerEvent>) out).isReady()) {
                    telemetry.event("runtime.heartbeat", "checkpoint_hit");
                    send(
                            ServerEvent.newBuilder()
                                    .setType("heartbeat.pong")
                                    .setRequestId(event.getHeartbeat())
                                    .build());
                    return;
                }
                telemetry.event("runtime.heartbeat", "checkpoint_miss");
                if (heartbeats.size() >= 8) {
                    terminate("too many pending heartbeats");
                    return;
                }
                heartbeats.add(event.getHeartbeat());
                heartbeatWaiting = true;
                requestHeartbeatCheck();
                return;
            }
            if (!store.owns(binding) || !callerReadable()) {
                terminateStale("stale connection or current identity expired");
                return;
            }
            if (event.hasEventAck()) {
                long ack = event.getEventAck().getServerSeq();
                if (ack < 0 || ack > sentCursor)
                    throw new DurableStore.ProtocolException("invalid_event_ack", 0);
                telemetry.event("runtime.ack", "received");
                if (ack < received || ack <= persistedAck) return;
                if (ack > received) ackProgress = System.nanoTime();
                received = ack;
                pendingAckCount++;
                synchronized (out) {
                    while (!unacked.isEmpty() && unacked.peek().seq() <= ack)
                        unackedBytes -= unacked.remove().bytes();
                }
                nextPollAt = 0;
                wakeMaintenance();
                if (pendingAckCount >= 16) flushAck();
                else if (ackFlush == null)
                    ackFlush =
                            timer.schedule(
                                    () -> submit(0, this::flushAck), 25, TimeUnit.MILLISECONDS);
                return;
            }
            flushAck();
            if (event.hasPlaybackAck()) {
                if (event.getPlaybackAck().getDiscarded())
                    store.discarded(binding, event.getPlaybackAck().getGenerationId());
                else
                    store.played(
                            binding,
                            event.getPlaybackAck().getGenerationId(),
                            event.getPlaybackAck().getOutputSeq());
                return;
            }
            if (event.hasAudioStart()) {
                requireCaller("runs:execute");
                audio.reset();
                overrun = false;
                return;
            }
            if (event.hasAudio()) {
                requireCaller("runs:execute");
                int count = event.getAudio().size();
                if (count == 0 || count > 6400 || count % 2 != 0) {
                    send(
                            ServerEvent.newBuilder()
                                    .setType("error")
                                    .setText("invalid PCM16 chunk")
                                    .build());
                    return;
                }
                if (overrun) return;
                if (audio.size() + count > 960000) {
                    audio.reset();
                    overrun = true;
                    send(
                            ServerEvent.newBuilder()
                                    .setType("error")
                                    .setText("audio.overrun")
                                    .build());
                    return;
                }
                audio.writeBytes(event.getAudio().toByteArray());
                return;
            }
            long at = System.nanoTime();
            tokens =
                    Math.min(
                            settings.commandBurst(),
                            tokens
                                    + (at - rateAt)
                                            / 1_000_000_000.0
                                            * settings.commandsPerSecond());
            rateAt = at;
            if (event.hasText() || event.hasAudioEnd() || event.hasRetryRun())
                log.requireDelivery();
            if (tokens < 1) {
                terminate("command rate exceeded");
                return;
            }
            tokens--;
            String type =
                    event.hasText()
                            ? "text.submit"
                            : event.hasInterruptGeneration()
                                    ? "interrupt"
                                    : event.hasRetryRun() ? "run.retry" : "audio.end";
            if (event.hasAudioEnd() && overrun) {
                overrun = false;
                audio.reset();
                throw new DurableStore.ProtocolException("audio_discarded", 0);
            }
            byte[] pcm = event.hasAudioEnd() ? audio.toByteArray() : null;
            try (var span =
                    telemetry.open(
                            "agent.runtime.command",
                            event.getTraceParent(),
                            java.util.Map.of(
                                    "session.id", binding.sessionId(), "command.type", type))) {
                try {
                    var command =
                            new DurableStore.Command(
                                    event.getCommandId(),
                                    event.getClientSeq(),
                                    type,
                                    event.getText(),
                                    event.hasRetryRun()
                                            ? event.getRetryRun()
                                            : event.getInterruptGeneration(),
                                    pcm,
                                    span.parent());
                    DurableStore.Accepted result;
                    try {
                        requireCaller(type.equals("interrupt") ? "runs:cancel" : "runs:execute");
                        result = store.accept(binding, command, caller);
                    } catch (org.streamagent.domain.security.TenantGovernance.Limited ex) {
                        span.error("command_rejected");
                        reject(command, "tenant_quota_exceeded", 0);
                        return;
                    } catch (DurableStore.ProtocolException ex) {
                        span.error("command_rejected");
                        reject(command, ex.code, ex.expected);
                        return;
                    }
                    span.tag("run.id", result.runId());
                    span.tag("duplicate", String.valueOf(result.duplicate()));
                    if (event.hasAudioEnd() || event.hasText()) {
                        audio.reset();
                        overrun = false;
                    }
                    drain();
                    send(
                            ServerEvent.newBuilder()
                                    .setType("command.ack")
                                    .setCommandId(event.getCommandId())
                                    .setGenerationId(result.runId())
                                    .setExpectedClientSeq(result.expected())
                                    .setText(result.duplicate() ? "duplicate" : "accepted")
                                    .build());
                } catch (RuntimeException ex) {
                    span.error("command_rejected");
                    throw ex;
                }
            }
        }

        void requireCaller(String permission) {
            if (security != null)
                security.requireCaller(binding.sessionId(), caller, permission, false);
        }

        boolean callerReadable() {
            try {
                requireCaller("runs:read");
                return true;
            } catch (DurableStore.ProtocolException ex) {
                return false;
            }
        }

        void reject(DurableStore.Command command, String code, long expected) {
            boolean notAccepted = false;
            if (java.util.Set.of(
                            "empty_input",
                            "input_too_large",
                            "run_not_retryable",
                            "invalid_command_type",
                            "invalid_command",
                            "unauthorized",
                            "tenant_quota_exceeded",
                            "agent_disabled")
                    .contains(code)) {
                long confirmed = store.unacceptedSequence(binding, command);
                if (confirmed > 0) {
                    expected = confirmed;
                    notAccepted = true;
                }
            }
            send(
                    ServerEvent.newBuilder()
                            .setType("command.nack")
                            .setCommandId(command.id())
                            .setText(code)
                            .setExpectedClientSeq(expected)
                            .setStateJson(store.json(java.util.Map.of("not_accepted", notAccepted)))
                            .build());
        }

        void requestHeartbeatCheck() {
            if (closed || stopped) return;
            if (heartbeatQueued.compareAndSet(false, true)) heartbeatOrder.offer(this);
            if (stopped) {
                heartbeatOrder.clear();
                return;
            }
            nextPollAt = 0;
            wakeMaintenance();
        }

        boolean recentCheckpoint() {
            long age = System.nanoTime() - checkpointAt;
            return checkpointAt != 0
                    && age >= 0
                    && age <= TimeUnit.MILLISECONDS.toNanos(maintenance.maxCheckpointAgeMs())
                    && System.currentTimeMillis() < checkpointValidUntil;
        }

        void drain() {
            drain(null, 0);
        }

        boolean fresh(DurableStore.ConnectionCheckpoint checkpoint, long observedAt) {
            long age = System.nanoTime() - observedAt;
            return checkpoint == null
                    || age >= 0
                            && age
                                    <= TimeUnit.MILLISECONDS.toNanos(
                                            maintenance.maxCheckpointAgeMs())
                            && System.currentTimeMillis() < checkpoint.validUntil();
        }

        void drain(DurableStore.ConnectionCheckpoint checkpoint, long observedAt) {
            drain(checkpoint, observedAt, false);
        }

        void drain(
                DurableStore.ConnectionCheckpoint checkpoint,
                long observedAt,
                boolean caughtUpResume) {
            if (closed) return;
            if (!fresh(checkpoint, observedAt)) {
                nextPollAt = 0;
                return;
            }
            long at = System.nanoTime();
            if (at - (binding == null ? openedAt : lastInput)
                    > TimeUnit.MILLISECONDS.toNanos(
                            binding == null
                                    ? settings.connectTimeoutMs()
                                    : settings.heartbeatTimeoutMs())) {
                terminate("connection idle timeout");
                return;
            }
            if (sentCursor > received
                    && at - ackProgress > TimeUnit.MILLISECONDS.toNanos(settings.ackTimeoutMs())) {
                terminate("event ACK timeout");
                return;
            }
            if (checkpoint == null
                    && binding != null
                    && store.connectionRenewMs() != Long.MAX_VALUE
                    && at - connectionRenewedAt
                            >= TimeUnit.MILLISECONDS.toNanos(store.connectionRenewMs())) {
                if (!store.renewConnection(binding)) {
                    terminateStale("connection lease expired");
                    return;
                }
                connectionRenewedAt = at;
            }
            if (checkpoint == null
                    && binding != null
                    && (!store.owns(binding) || !callerReadable())) {
                terminateStale("stale or expired session or current identity");
                return;
            }
            // Background browser timers may be throttled beyond the input timeout.
            if (readySent
                    && at - lastProbeAt
                            >= TimeUnit.MILLISECONDS.toNanos(settings.heartbeatIntervalMs())) {
                lastProbeAt = at;
                send(
                        ServerEvent.newBuilder()
                                .setType("heartbeat.ping")
                                .setRequestId(java.util.UUID.randomUUID().toString())
                                .build());
            }
            long outputObservedAt = checkpoint == null ? System.nanoTime() : observedAt;
            synchronized (out) {
                outputAuthorizationPending = false;
                flush();
            }
            if (binding == null || !pending.isEmpty()) return;
            if (checkpoint == null && !store.owns(binding)) {
                terminateStale("stale connection");
                return;
            }
            for (int batch = 0; batch < 8; batch++) {
                // The final event of a page may already be queued behind readiness/ACK credit.
                // Do not fetch another page (even an empty tail) until that pending event is sent.
                if (!pending.isEmpty()) return;
                if (caughtUpResume || checkpoint != null && checkpoint.highWater() <= cursor) {
                    caughtUp();
                    return;
                }
                if (!((ServerCallStreamObserver<ServerEvent>) out).isReady()) {
                    writeBlocked();
                    return;
                }
                long available = 32 - (cursor - received);
                if (available <= 0) return;
                List<ServerEvent> events;
                try {
                    events =
                            checkpoint == null
                                    ? log.read(
                                            binding.sessionId(),
                                            cursor,
                                            (int) Math.min(32, available))
                                    : log.read(
                                            binding.sessionId(),
                                            cursor,
                                            (int) Math.min(32, available),
                                            checkpoint.highWater());
                } catch (
                        org.streamagent.infrastructure.output.OutputReadAdmission.Deferred
                                deferred) {
                    nextPollAt =
                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deferred.retryMs());
                    return;
                }
                if (events.isEmpty()) {
                    caughtUp();
                    return;
                }
                pollDelayMs = 100;
                nextPollAt = 0;
                for (var event : events) {
                    if (!((ServerCallStreamObserver<ServerEvent>) out).isReady()) {
                        writeBlocked();
                        return;
                    }
                    if (!pending.isEmpty()) return;
                    if (event.getServerSeq() != cursor + 1) {
                        terminate("event sequence gap");
                        return;
                    }
                    switch (event.getType()) {
                        case "run.created", "generation.started" -> activeRun = true;
                        case "generation.completed",
                                "generation.failed",
                                "generation.cancelled",
                                "run.recovery_required" ->
                                activeRun = false;
                        default -> {}
                    }
                    var hydrated = blobs.hydrate(event);
                    if (!fresh(checkpoint, observedAt)
                            || System.nanoTime() - outputObservedAt
                                    > TimeUnit.MILLISECONDS.toNanos(
                                            maintenance.maxCheckpointAgeMs())) {
                        // A remote object may take longer than the authorization checkpoint.
                        // Reuse the bounded response queue, but do not flush until a fresh
                        // checkpoint (or an explicitly authorized command) permits delivery.
                        enqueue(hydrated, false);
                        cursor = event.getServerSeq();
                        nextPollAt = 0;
                        return;
                    }
                    send(hydrated);
                    cursor = event.getServerSeq();
                    if (closed) return;
                }
                ready();
            }
        }

        void caughtUp() {
            boolean signalled = log.notificationsActive();
            ready();
            nextPollAt =
                    System.nanoTime()
                            + TimeUnit.MILLISECONDS.toNanos(
                                    signalled
                                            ? Math.min(1000, maintenance.maxCheckpointAgeMs())
                                            : activeRun ? 100 : pollDelayMs);
            pollDelayMs = activeRun && !signalled ? 100 : Math.min(1000, pollDelayMs * 2);
        }

        void flushAck() {
            if (ackFlush != null) {
                ackFlush.cancel(false);
                ackFlush = null;
            }
            if (pendingAckCount == 0 || received <= persistedAck) return;
            // Persist under the current binding fence; memory only grants local flow-control
            // credit.
            requireCaller("runs:read");
            store.acknowledge(binding, received, sentCursor);
            persistedAck = received;
            pendingAckCount = 0;
            telemetry.event("runtime.ack", "persisted");
        }

        void ready() {
            if (!readySent && binding != null && cursor >= binding.highWater()) {
                readySent = true;
                send(
                        ServerEvent.newBuilder()
                                .setType("session.ready")
                                .setExpectedClientSeq(binding.expected())
                                .build());
            }
        }

        void send(ServerEvent event) {
            enqueue(event, true);
        }

        void enqueue(ServerEvent event, boolean flushNow) {
            synchronized (out) {
                if (closed) return;
                if (security != null
                        && security.enabled()
                        && caller != null
                        && caller.expiresAt() <= System.currentTimeMillis()) {
                    terminateIdentity();
                    return;
                }
                var built =
                        event.toBuilder()
                                .setSessionId(binding == null ? "" : binding.sessionId())
                                .setConnectionEpoch(binding == null ? 0 : binding.epoch())
                                .build();
                if (built.getServerSeq() > 0
                        && built.getSerializedSize() > flowControl.maxUnackedBytes()) {
                    telemetry.event("runtime.grpc_backpressure", "event_too_large");
                    terminate("response event exceeds ACK byte window");
                    return;
                }
                if (pending.size() >= settings.queueEvents()
                        || (long) pendingBytes + built.getSerializedSize()
                                > settings.queueBytes()) {
                    terminate("response queue full");
                    return;
                }
                if (!flushNow) outputAuthorizationPending = true;
                pending.add(built);
                pendingBytes += built.getSerializedSize();
                if (flushNow) flush();
            }
        }

        void flush() {
            synchronized (out) {
                if (outputAuthorizationPending) return;
                try {
                    while (!closed && !pending.isEmpty()) {
                        if (!((ServerCallStreamObserver<ServerEvent>) out).isReady()) {
                            writeBlocked();
                            return;
                        }
                        clearWriteDeadline();
                        var first = pending.peek();
                        if (first.getServerSeq() > 0
                                && (long) unackedBytes + first.getSerializedSize()
                                        > flowControl.maxUnackedBytes()) return;
                        if (security != null
                                && security.enabled()
                                && caller != null
                                && caller.expiresAt() <= System.currentTimeMillis()) {
                            terminateIdentity();
                            return;
                        }
                        var event = pending.remove();
                        pendingBytes -= event.getSerializedSize();
                        if (event.getServerSeq() > 0) {
                            if (sentCursor <= received) ackProgress = System.nanoTime();
                            unacked.add(
                                    new SentEvent(event.getServerSeq(), event.getSerializedSize()));
                            unackedBytes += event.getSerializedSize();
                            sentCursor = event.getServerSeq();
                        }
                        // The client ACKs the snapshot high-water carried by recovery.gap;
                        // grant that sequence only when the control is actually handed off.
                        if (event.getType().equals("recovery.gap")) {
                            if (sentCursor <= received) ackProgress = System.nanoTime();
                            sentCursor = Math.max(sentCursor, snapshotCursor);
                        }
                        out.onNext(event);
                    }
                    if (!closed) {
                        if (((ServerCallStreamObserver<ServerEvent>) out).isReady())
                            clearWriteDeadline();
                        else if (!unacked.isEmpty()) writeBlocked();
                    }
                } catch (RuntimeException ex) {
                    close();
                }
            }
        }

        // Callback is advisory: wake the existing bounded checkpoint path, never do JDBC
        // or flush authorized output directly from gRPC's callback thread.
        void writeReady() {
            synchronized (out) {
                if (closed || !((ServerCallStreamObserver<ServerEvent>) out).isReady()) return;
                if (writeDeadline == null) return;
                clearWriteDeadline();
            }
            notified.incrementAndGet();
            nextPollAt = 0;
            wakeMaintenance();
        }

        void writeBlocked() {
            synchronized (out) {
                if (closed || writeDeadline != null) return;
                writeBlockedAt = System.nanoTime();
                long expected = writeBlockedAt;
                try {
                    writeDeadline =
                            timer.schedule(
                                    () -> {
                                        synchronized (out) {
                                            if (closed || writeBlockedAt != expected) return;
                                            if (((ServerCallStreamObserver<ServerEvent>) out)
                                                    .isReady()) {
                                                writeReady();
                                                return;
                                            }
                                            telemetry.event(
                                                    "runtime.grpc_backpressure", "ready_timeout");
                                            terminate("RPC response readiness timeout");
                                        }
                                    },
                                    flowControl.writeStallMs(),
                                    TimeUnit.MILLISECONDS);
                    // isReady may have changed immediately before registration, with its
                    // advisory callback already consumed. Recheck to preserve that wakeup.
                    if (((ServerCallStreamObserver<ServerEvent>) out).isReady()) writeReady();
                } catch (RejectedExecutionException ignored) {
                    if (!stopped) terminate("RPC scheduler unavailable");
                }
            }
        }

        void clearWriteDeadline() {
            if (writeDeadline != null) {
                writeDeadline.cancel(false);
                writeDeadline = null;
            }
            writeBlockedAt = 0;
        }

        void terminateStale(String reason) {
            if (security == null || !security.enabled() || caller == null) {
                terminate(reason);
                return;
            }
            if (!identityChecks.tryAcquire()) {
                telemetry.event("runtime.identity_check", "deferred");
                terminate(reason);
                return;
            }
            try {
                if (!callerReadable()) terminateIdentity();
                else terminate(reason);
            } finally {
                identityChecks.release();
            }
        }

        void terminateIdentity() {
            end(IdentityFailure.rejected());
        }

        void terminate(String reason) {
            LOG.debug("Closing RPC: {}", reason);
            end(Status.FAILED_PRECONDITION.withDescription(reason).asRuntimeException());
        }

        void end(RuntimeException failure) {
            synchronized (out) {
                if (closed) return;
                try {
                    out.onError(failure);
                } finally {
                    close();
                }
            }
        }

        // Do not interrupt an in-flight JDBC operation when a transport disconnects.
        void close() {
            synchronized (out) {
                if (closed) return;
                closed = true;
                if (ackFlush != null) ackFlush.cancel(false);
                clearWriteDeadline();
                pending.clear();
                pendingBytes = 0;
                unacked.clear();
                unackedBytes = 0;
                attached.remove(this);
                // Serialize lease release after any in-flight attach, without JDBC on a Netty
                // callback.
                loop.getQueue().clear();
                try {
                    loop.execute(
                            () -> {
                                if (binding != null) {
                                    sessions.computeIfPresent(
                                            binding.sessionId(),
                                            (id, local) -> {
                                                local.remove(this);
                                                return local.isEmpty() ? null : local;
                                            });
                                    releases.release(binding);
                                }
                            });
                } catch (RejectedExecutionException ignored) {
                }
                loop.shutdown();
            }
        }
    }

    private record SentEvent(long seq, int bytes) {}
}
