package org.streamagent.worker.execution;

import static org.streamagent.infrastructure.observability.WorkerObservations.Stage.*;
import static org.streamagent.infrastructure.observability.WorkerObservations.measure;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelPipeline;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class RunWorker implements org.springframework.context.SmartLifecycle {
    @org.springframework.beans.factory.annotation.Value(
            "${agent.worker.native-generation-seconds:90}")
    private int nativeGenerationSeconds = 90;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RunWorker.class);
    private final ModelBudget modelBudget;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StructuredResultRepair resultRepair;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.WorkerObservations observations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.FirstOutputTelemetry firstOutputTelemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry taskTelemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.output.RedisOutputNotifications notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.execution.WorkerNotifications workerNotifications;

    private AutoCloseable workSubscription;
    private final DurableStore store;
    private final Models models;
    private final org.streamagent.infrastructure.output.AudioStorage blobs;
    private final org.streamagent.domain.context.ContextService context;
    private final org.streamagent.domain.execution.AgentRuntime runtime;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.execution.ExecutionEngines executionEngines;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.worker.engine.WorkerEngineTools engineTools;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExternalEngineExecutor externalEngineExecutor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.execution.ExecutionProcessors processors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.access.ApiAccess publishedCapabilities;

    private final long lease;
    private final org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;
    private final String owner;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService renewalTimer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("worker-renew-timer-", 0).factory());
    private volatile ThreadPoolExecutor renewalThreads;

    @Value("${agent.worker.renew-concurrency:4}")
    private int renewConcurrency = 4;

    @Value("${agent.worker.renew-ms:2000}")
    private long renewMs = 2000;

    private final Map<String, Work> running = new ConcurrentHashMap<>();
    private volatile boolean closed, draining, started;
    private final Object lifecycle = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean polling =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean pollRequested =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean pollScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final ThreadPoolExecutor pollDispatcher =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1),
                    Thread.ofVirtual().name("worker-claim-dispatch-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
    private final java.util.concurrent.atomic.AtomicBoolean recovering =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean stopping =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final long drainMs;
    private final int maxActive;
    // Accessed only by the serialized claim scanner. Successful checks are never cached.
    private boolean modelConfigurationUnavailable;
    private long nextModelConfigurationCheck;

    private static final class Work {
        final DurableStore.Run run;
        final long dispatchedAt = System.nanoTime();
        final java.util.concurrent.atomic.AtomicBoolean renewing =
                new java.util.concurrent.atomic.AtomicBoolean();
        volatile long lastRenewed = dispatchedAt;
        final Map<String, org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope>
                spans = new HashMap<>();
        String traceParent;
        TaskTelemetry.Link link;
        TaskTelemetry.Observation outputObservation;
        TaskTelemetry.OutputPosition firstOutputPosition;
        long outputAttempts, outputCommits, outputFailures, outputDatabaseNanos;
        boolean persistenceRejected;
        boolean capacityWaitSafe;
        long generationDeadlineAt;
        org.streamagent.infrastructure.observability.FirstOutputTelemetry.Tracker firstOutput;
        final Queue<String[]> steps = new ConcurrentLinkedQueue<>();
        final ExecutionCancellation cancellation = new ExecutionCancellation();
        volatile boolean cancelled;
        volatile Stream<ServerEvent> stream;
        volatile FutureTask<Void> task;

        Work(DurableStore.Run run) {
            this.run = run;
        }

        void cancel() {
            // Interrupting a thread inside H2 FileChannel I/O can close the shared database
            // channel.
            // Fence writes in the store and cancel the upstream stream without interrupting JDBC.
            cancelled = true;
            cancellation.cancel();
            var s = stream;
            if (s != null) s.close();
        }
    }

    /** Preserve existing embedders while Spring selects the explicit runtime boundary. */
    public RunWorker(
            DurableStore store,
            Models models,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            long lease,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,
            String workerId,
            long drainMs,
            int maxActive,
            org.streamagent.domain.context.ContextService context,
            org.streamagent.worker.tools.AgentTools agentTools,
            ModelBudget modelBudget) {
        this(
                store,
                models,
                blobs,
                lease,
                telemetry,
                workerId,
                drainMs,
                maxActive,
                context,
                new NativeAgentRuntime(agentTools, store),
                modelBudget);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RunWorker(
            DurableStore store,
            Models models,
            org.streamagent.infrastructure.output.AudioStorage blobs,
            @Value("${agent.worker.lease-ms:10000}") long lease,
            org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,
            @Value("${agent.worker.id:}") String workerId,
            @Value("${agent.worker.drain-ms:10000}") long drainMs,
            @Value("${agent.worker.max-active:16}") int maxActive,
            org.streamagent.domain.context.ContextService context,
            org.streamagent.domain.execution.AgentRuntime runtime,
            ModelBudget modelBudget) {
        this.modelBudget = modelBudget;
        this.runtime = runtime;
        this.context = context;
        if (drainMs < 0 || drainMs > 90000 || maxActive < 1 || maxActive > 256)
            throw new IllegalArgumentException("invalid worker drain or concurrency limits");
        this.drainMs = drainMs;
        this.maxActive = maxActive;
        this.owner = workerId.isBlank() ? UUID.randomUUID().toString() : workerId;
        if (!owner.matches("[A-Za-z0-9_-]{1,36}"))
            throw new IllegalArgumentException("invalid agent.worker.id");
        this.store = store;
        this.models = models;
        this.blobs = blobs;
        this.lease = lease;
        this.telemetry = telemetry;
        telemetry.gauge("agent.worker.active", v -> running.size(), this);
    }

    @Scheduled(fixedDelayString = "${agent.worker.poll-ms:100}")
    public void poll() {
        if (closed || draining || !started) return;
        pollRequested.set(true);
        pollPending();
    }

    /**
     * Notification and completion threads only set a bit and enqueue at most one dispatcher turn.
     */
    public void wake() {
        if (closed || draining || !started || running.size() >= maxActive) return;
        pollRequested.set(true);
        schedulePoll();
    }

    private void schedulePoll() {
        if (closed || draining || !started || !pollScheduled.compareAndSet(false, true)) return;
        try {
            pollDispatcher.execute(
                    () -> {
                        // A signal arriving during this scan may enqueue one successor. The pending
                        // bit coalesces all others.
                        pollScheduled.set(false);
                        try {
                            pollPending();
                        } catch (RuntimeException failure) {
                            LOG.warn(
                                    "Worker wakeup scan failed error_detail={}",
                                    org.streamagent.infrastructure.observability.FailureDiagnostics
                                            .describe(failure));
                        }
                    });
        } catch (RejectedExecutionException ignored) {
            pollScheduled.set(false);
        }
    }

    private void pollPending() {
        if (closed || draining || !started || !polling.compareAndSet(false, true)) return;
        try {
            while (!closed && !draining && pollRequested.getAndSet(false)) {
                boolean progressed = scanCandidates();
                if (running.size() >= maxActive) return;
                // Fair selection returns one candidate per tenant and has a page limit.
                // Keep filling free slots while claims succeed; rejected-only pages must not spin.
                if (progressed) pollRequested.set(true);
            }
        } finally {
            polling.set(false);
            // Handshake with callers that observed polling=true: never lose their last wakeup at
            // the exit boundary.
            if (pollRequested.get() && !closed && !draining && running.size() < maxActive)
                schedulePoll();
        }
    }

    private boolean scanCandidates() {
        if (closed || draining) return false;
        if (notifications != null && !notifications.available()) return false;
        reconcile();
        if (closed || draining || running.size() >= maxActive) return false;
        // Once paused, prove recovery before advancing the store's candidate cursor.
        // Healthy idle workers do not query the shared model gate on every empty poll.
        if (modelConfigurationUnavailable && !modelConfigurationReady()) return false;
        boolean progressed = false;
        for (String id : store.candidates()) {
            if (closed || draining) return progressed;
            if (notifications != null && !notifications.available()) break;
            if (running.size() >= maxActive) break;
            // A fenced old execution may still be unwinding after its lease was recovered.
            // Keep its slot and cancellation handle until done(), then claim the new epoch.
            if (running.containsKey(id)) continue;
            // HTTP readiness does not stop this autonomous database consumer. Do not
            // consume a run's lease/epoch when this worker cannot use the shared model policy.
            if (!modelConfigurationReady()) return progressed;
            var run = measure(observations, CLAIM, () -> store.claim(id, owner, lease));
            if (run == null) continue;
            var work = new Work(run);
            work.task =
                    new FutureTask<>(
                            () -> {
                                execute(work);
                                return null;
                            }) {
                        @Override
                        protected void done() {
                            try {
                                get();
                            } catch (ExecutionException failure) {
                                telemetry.event("worker.dispatch", "error");
                                LOG.warn(
                                        "Worker task escaped execution boundary run_id={}"
                                                + " error_detail={}",
                                        run.id(),
                                        org.streamagent.infrastructure.observability
                                                .FailureDiagnostics.describe(failure.getCause()));
                            } catch (CancellationException ignored) {
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            } finally {
                                if (running.remove(run.id(), work)) {
                                    wake();
                                    // Tenant capacity may now be usable on another idle Worker as
                                    // well.
                                    // Publishing is coalesced and asynchronous; failure cannot
                                    // retain this local slot.
                                    if (workerNotifications != null)
                                        try {
                                            workerNotifications.committed();
                                        } catch (RuntimeException ignored) {
                                        }
                                }
                            }
                        }
                    };
            synchronized (lifecycle) {
                if (closed || draining) {
                    telemetry.event("worker.claim", "abandoned");
                    // The claim already committed. Do not start a model; leave fenced lease
                    // recovery to the store.
                    return progressed;
                }
                running.put(id, work);
                threads.execute(work.task);
                progressed = true;
            }
        }
        return progressed;
    }

    private boolean modelConfigurationReady() {
        if (modelConfigurationUnavailable && System.nanoTime() - nextModelConfigurationCheck < 0)
            return false;
        try {
            modelBudget.requireModelConfiguration();
            if (modelConfigurationUnavailable) {
                LOG.info("Worker model configuration recovered; task claims resumed");
                admissionObservation("model_policy_recovered");
            }
            modelConfigurationUnavailable = false;
            return true;
        } catch (RuntimeException failure) {
            if (!modelConfigurationUnavailable) {
                LOG.warn(
                        "Worker task claims paused because shared model policy is unavailable or"
                                + " mismatched error_type={}",
                        failure.getClass().getSimpleName());
                admissionObservation("model_policy_unavailable");
            }
            modelConfigurationUnavailable = true;
            nextModelConfigurationCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            return false;
        }
    }

    private void admissionObservation(String outcome) {
        try {
            telemetry.event("worker.admission", outcome);
        } catch (RuntimeException ignored) {
            /* An observation cannot alter claim eligibility. */
        }
    }

    public void renew() {
        var executor = renewalThreads;
        if (closed || executor == null) return;
        var ordered = new ArrayList<>(running.values());
        ordered.sort(Comparator.comparingLong(work -> work.lastRenewed));
        for (var work : ordered) {
            if (closed) return;
            if (!work.renewing.compareAndSet(false, true)) continue;
            try {
                executor.execute(
                        () -> {
                            try {
                                if (closed || running.get(work.run.id()) != work) return;
                                if (!store.renew(work.run, lease)) cancel(work);
                                else work.lastRenewed = System.nanoTime();
                            } catch (RuntimeException failure) {
                                report("worker.renew", work.run, failure);
                            } finally {
                                work.renewing.set(false);
                            }
                        });
            } catch (RejectedExecutionException full) {
                work.renewing.set(false);
            }
        }
    }

    @Scheduled(fixedDelayString = "${agent.worker.recovery-ms:1000}")
    public void recover() {
        if (closed || draining || !started || !recovering.compareAndSet(false, true)) return;
        org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope scan = null;
        try {
            scan = telemetry.open("worker.recovery.scan", "", Map.of());
            // This maintenance must run even when a node cannot claim the configured model route.
            int capacityExpired = store.expireModelCapacityWaits(recoveryBatch);
            int recovered =
                    store.recoverExpired(recoveryBatch, recoveryBudgetMs, recoveryMaxRestarts);
            if (recovered > 0) wake();
            if (scan != null) {
                scan.tag("recovery.processed", String.valueOf(recovered));
                scan.tag("capacity_wait.expired", String.valueOf(capacityExpired));
            }
        } catch (RuntimeException failure) {
            if (scan != null) scan.error("recovery_failed", failure);
            throw failure;
        } finally {
            try {
                if (scan != null) scan.close();
            } finally {
                recovering.set(false);
            }
        }
    }

    @Value("${agent.worker.recovery.max-restarts:2}")
    private int recoveryMaxRestarts = 2;

    @Value("${agent.worker.recovery-batch:32}")
    private int recoveryBatch = 32;

    @Value("${agent.worker.recovery-budget-ms:250}")
    private long recoveryBudgetMs = 250;

    @jakarta.annotation.PostConstruct
    void validateRecovery() {
        if (recoveryBatch < 1
                || recoveryBatch > 256
                || recoveryBudgetMs < 1
                || recoveryBudgetMs > 5000
                || recoveryMaxRestarts < 0
                || recoveryMaxRestarts > 10)
            throw new IllegalArgumentException("invalid worker recovery limits");
    }

    public void reconcile() {
        for (var work : running.values()) {
            if (closed || draining) return;
            try {
                if (!store.active(work.run)) cancel(work);
            } catch (RuntimeException failure) {
                report("worker.reconcile", work.run, failure);
            }
        }
    }

    private void cancel(Work work) {
        try {
            work.cancel();
        } catch (RuntimeException failure) {
            report("worker.cancel", work.run, failure);
        }
    }

    private void report(String operation, DurableStore.Run run, Throwable failure) {
        LOG.warn(
                "operation={} run_id={} error_detail={}",
                operation,
                run.id(),
                org.streamagent.infrastructure.observability.FailureDiagnostics.describe(failure));
        try {
            telemetry.event(operation, "error");
        } catch (RuntimeException ignored) {
        }
    }

    private void execute(Work work) {
        var run = work.run;
        org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope execution = null;
        ExecutionTelemetry.MetadataScope metadata = null;
        try {
            if (observations != null)
                observations.record(DISPATCH, System.nanoTime() - work.dispatchedAt);
            var loaded = measure(observations, TRACE_CONTEXT, () -> loadLink(run));
            var attributes = new HashMap<>(loaded.attributes());
            attributes.put("run.id", run.id());
            attributes.put("session.id", run.sessionId());
            attributes.put("execution.epoch", Long.toString(run.epoch()));
            attributes.put(
                    "langfuse.observation.metadata.execution_epoch", Long.toString(run.epoch()));
            work.link =
                    new TaskTelemetry.Link(
                            loaded.parent(),
                            Map.copyOf(attributes),
                            loaded.createdAt(),
                            loaded.queuedAt());
            try {
                metadata = ExecutionTelemetry.withCorrelation(work.link.attributes());
            } catch (RuntimeException ignored) {
            }
            // A replaced attempt may already have a new CREATED transition. Never attribute
            // its queue time to this older claim or advertise its epoch on our spans.
            if (taskTelemetry != null
                    && Long.toString(run.epoch())
                            .equals(loaded.attributes().get("execution.epoch")))
                try {
                    taskTelemetry.interval(
                            "agent.task.queue",
                            work.link,
                            Map.of(),
                            work.link.queuedAt(),
                            run.startedAt());
                } catch (RuntimeException ignored) {
                }
            execution =
                    telemetry.open(
                            "agent.run",
                            work.link.parent(),
                            Map.of(
                                    "run.id",
                                    run.id(),
                                    "session.id",
                                    run.sessionId(),
                                    "execution.epoch",
                                    String.valueOf(run.epoch()),
                                    "langfuse.observation.type",
                                    "agent"));
            if (taskTelemetry != null) taskTelemetry.input(execution, work.link);
            work.traceParent = execution.parent();
            work.link =
                    new TaskTelemetry.Link(
                            work.traceParent,
                            work.link.attributes(),
                            work.link.createdAt(),
                            work.link.queuedAt());
            if (firstOutputTelemetry != null)
                work.firstOutput =
                        firstOutputTelemetry.track(
                                run.id(), run.sessionId(), run.epoch(), work.traceParent);
            executeBody(work, execution);
        } catch (Exception ex) {
            // executeBody has already closed streams, processor scopes and budgets. Never
            // publish a new attempt while the previous one still owns execution resources.
            if (deferCapacity(work, execution, ex)) return;
            if (!closed && !work.cancelled && !(ex instanceof CancellationException))
                report("worker.execution", run, ex);
            if (execution != null)
                try {
                    if (closed || work.cancelled || ex instanceof CancellationException)
                        execution.cancelled();
                    else {
                        var engine = org.streamagent.domain.execution.EngineEvent.Failure.find(ex);
                        if (engine != null)
                            execution.tag("engine.failure.code", engine.publicCode());
                        execution.error("execution_failed", ex);
                    }
                } catch (RuntimeException observationFailure) {
                    report("worker.telemetry", run, observationFailure);
                }
            if (!closed && !work.cancelled && !Thread.currentThread().isInterrupted())
                try {
                    persist(work, "agent.task.fail", () -> store.fail(run, ex));
                } catch (RuntimeException persistenceFailure) {
                    report("worker.failure_persistence", run, persistenceFailure);
                }
        } finally {
            closeOutput(work);
            for (var stage : work.spans.values()) closeScope(work, stage, true);
            work.spans.clear();
            if (execution != null && taskTelemetry != null)
                taskTelemetry.output(execution, run.id(), run.epoch());
            try {
                if (execution != null)
                    closeScope(
                            work, execution, closed || work.cancelled || work.persistenceRejected);
            } finally {
                if (metadata != null)
                    try {
                        metadata.close();
                    } catch (RuntimeException ignored) {
                    }
            }
        }
    }

    private boolean deferCapacity(
            Work work, ExecutionTelemetry.Scope execution, Exception failure) {
        if (!(failure instanceof org.streamagent.worker.model.ModelCapacity.Limited limited)
                || !limited.temporary()
                || !work.capacityWaitSafe
                || work.generationDeadlineAt <= 0
                || failure.getSuppressed().length > 0
                || closed
                || work.cancelled
                || Thread.currentThread().isInterrupted()) return false;
        var observation = observe(work, "agent.task.capacity_wait");
        try {
            var result =
                    store.deferModelCapacity(
                            work.run, limited.retryAt(), work.generationDeadlineAt, limited);
            observationTag(
                    observation, "capacity_wait.outcome", result.name().toLowerCase(Locale.ROOT));
            try {
                telemetry.event("agent.model.wait", result.name().toLowerCase(Locale.ROOT));
            } catch (RuntimeException ignored) {
            }
            if (result == DurableStore.CapacityWaitResult.UNSAFE) return false;
            if (result == DurableStore.CapacityWaitResult.FENCED) {
                work.persistenceRejected = true;
                if (observation != null)
                    try {
                        observation.cancelled();
                    } catch (RuntimeException ignored) {
                    }
            }
            if (execution != null)
                try {
                    if (result == DurableStore.CapacityWaitResult.DEFERRED)
                        execution.tag("capacity_wait.outcome", "deferred");
                    else if (result == DurableStore.CapacityWaitResult.EXPIRED)
                        execution.error("model_capacity_wait_expired");
                    else execution.cancelled();
                } catch (RuntimeException ignored) {
                }
            return true;
        } catch (RuntimeException persistenceFailure) {
            observationError(observation, persistenceFailure);
            report("worker.capacity_wait_persistence", work.run, persistenceFailure);
            return false;
        } finally {
            observationClose(observation);
        }
    }

    private TaskTelemetry.Link loadLink(DurableStore.Run run) {
        if (taskTelemetry == null)
            return new TaskTelemetry.Link(
                    store.traceParent(run.id()), Map.of(), run.createdAt(), run.createdAt());
        try {
            var link = taskTelemetry.loadRun(run.id());
            if (link != null) return link;
        } catch (RuntimeException ignored) {
        }
        return new TaskTelemetry.Link("", Map.of(), 0, 0);
    }

    private TaskTelemetry.Observation observe(Work work, String operation) {
        if (taskTelemetry == null || work.link == null) return null;
        try {
            return taskTelemetry.start(operation, work.link);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void observationError(TaskTelemetry.Observation observation, Throwable failure) {
        if (observation != null)
            try {
                if (failure instanceof CancellationException) observation.cancelled();
                else observation.error(failure);
            } catch (RuntimeException ignored) {
            }
    }

    private static void observationTag(
            TaskTelemetry.Observation observation, String name, String value) {
        if (observation != null)
            try {
                observation.tag(name, value);
            } catch (RuntimeException ignored) {
            }
    }

    private static void observationClose(TaskTelemetry.Observation observation) {
        if (observation != null)
            try {
                observation.close();
            } catch (RuntimeException ignored) {
            }
    }

    /**
     * Trace persistence attempts, while leaving success/fencing and transactions to DurableStore.
     */
    private TaskTelemetry.CompletionState persist(Work work, String operation, Runnable action) {
        var observation = observe(work, operation);
        try {
            action.run();
            TaskTelemetry.CompletionState state = null;
            if (taskTelemetry != null)
                try {
                    state = taskTelemetry.completionState(work.run.id(), work.run.epoch());
                } catch (RuntimeException ignored) {
                }
            if (state == null) observationTag(observation, "task.persistence.applied", "unknown");
            else {
                observationTag(observation, "task.run_status", state.runStatus());
                observationTag(
                        observation,
                        "execution.epoch_matches",
                        Boolean.toString(state.epochMatches()));
                boolean applied =
                        state.epochMatches()
                                && Objects.equals(
                                        state.runStatus(),
                                        operation.equals("agent.task.complete")
                                                ? "COMPLETED"
                                                : "FAILED");
                observationTag(observation, "task.persistence.applied", Boolean.toString(applied));
                if (state.resultValidation() != null && !state.resultValidation().isEmpty())
                    observationTag(observation, "result.validation", state.resultValidation());
                if (!applied) {
                    work.persistenceRejected = true;
                    if (observation != null)
                        try {
                            observation.cancelled();
                        } catch (RuntimeException ignored) {
                        }
                } else if ("INVALID".equals(state.resultValidation()))
                    observationError(
                            observation, new IllegalStateException("result validation failed"));
            }
            return state;
        } catch (RuntimeException | Error failure) {
            observationError(observation, failure);
            throw failure;
        } finally {
            observationClose(observation);
        }
    }

    private TaskTelemetry.OutputPosition outputPosition(Work work) {
        if (taskTelemetry == null) return null;
        try {
            return taskTelemetry.outputPosition(work.run.id(), work.run.epoch());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean output(Work work, ServerEvent event) {
        // Blob storage is outside the DB-duration measure. Existing OUTPUT metrics still
        // cover both through their caller; this span reports its active database time separately.
        var stored = blobs.externalize(event);
        if (work.outputAttempts == 0) work.outputObservation = observe(work, "agent.task.output");
        work.outputAttempts++;
        boolean committed;
        long startedAt = System.nanoTime();
        try {
            committed = store.output(work.run, stored);
        } catch (RuntimeException | Error failure) {
            work.outputFailures++;
            observationError(work.outputObservation, failure);
            throw failure;
        } finally {
            work.outputDatabaseNanos += Math.max(0, System.nanoTime() - startedAt);
        }
        if (committed) {
            if (++work.outputCommits == 1) work.firstOutputPosition = outputPosition(work);
        } else {
            work.persistenceRejected = true;
            if (work.outputObservation != null)
                try {
                    work.outputObservation.cancelled();
                } catch (RuntimeException ignored) {
                }
        }
        return committed;
    }

    private void closeOutput(Work work) {
        var observation = work.outputObservation;
        if (observation == null) return;
        try {
            observationTag(
                    observation, "output.write_attempts", Long.toString(work.outputAttempts));
            observationTag(
                    observation, "output.committed_writes", Long.toString(work.outputCommits));
            observationTag(observation, "output.failed_writes", Long.toString(work.outputFailures));
            observationTag(
                    observation,
                    "output.database_duration_ms",
                    Double.toString(work.outputDatabaseNanos / 1_000_000.0));
            if (work.firstOutputPosition != null)
                observationTag(
                        observation,
                        "output.first_sequence",
                        Long.toString(work.firstOutputPosition.sequence()));
            var last = work.outputCommits > 0 ? outputPosition(work) : null;
            if (last != null)
                observationTag(observation, "output.last_sequence", Long.toString(last.sequence()));
            if (closed || work.cancelled)
                try {
                    observation.cancelled();
                } catch (RuntimeException ignored) {
                }
        } finally {
            observationClose(observation);
            work.outputObservation = null;
        }
    }

    private void closeScope(
            Work work,
            org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope scope,
            boolean cancelled) {
        try {
            if (cancelled) scope.cancelled();
        } catch (RuntimeException failure) {
            report("worker.telemetry", work.run, failure);
        } finally {
            try {
                scope.close();
            } catch (RuntimeException failure) {
                report("worker.telemetry", work.run, failure);
            }
        }
    }

    private void executeBody(
            Work work,
            org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope execution) {
        var run = work.run;
        // Persist the conservative recovery gate before Skills.open, policy preparation
        // or any other execution callback can produce an unrecorded external effect.
        if (work.cancelled || closed) return;
        if (!store.beginExecution(run)) {
            work.persistenceRejected = true;
            return;
        }
        try (var budget = measure(observations, POLICY, () -> modelBudget.open(run))) {
            var agentPolicy = org.streamagent.domain.admin.AgentConfiguration.current();
            var processorPlan = agentPolicy == null ? null : agentPolicy.processors();
            var published =
                    publishedCapabilities == null
                            ? null
                            : publishedCapabilities.published(run.sessionId());
            requireRuntime(processorPlan, published);
            work.capacityWaitSafe =
                    !external(published)
                            && runtime instanceof NativeAgentRuntime nativeRuntime
                            && nativeRuntime.replaySafeBeforeModelAdmission()
                            && context.replaySafeBeforeModelAdmission()
                            && modelBudget.replaySafeBeforeModelAdmission()
                            && org.streamagent.domain.execution.ExecutionProcessors
                                    .replaySafeBeforeModelAdmission(processorPlan)
                            && run.text() != null
                            && !run.text().isBlank()
                            && (run.audio() == null || run.audio().length == 0);
            if (work.capacityWaitSafe && !store.allowAutomaticReplay(run)) {
                work.persistenceRejected = true;
                return;
            }
            if (external(published)
                    && context.replaySafeBeforeModelAdmission()
                    && modelBudget.replaySafeBeforeModelAdmission()
                    && org.streamagent.domain.execution.ExecutionProcessors
                            .replaySafeBeforeModelAdmission(processorPlan)
                    && run.text() != null
                    && !run.text().isBlank()
                    && (run.audio() == null || run.audio().length == 0)) {
                var engine =
                        executionEngines.require(
                                published.engine(),
                                processorPlan,
                                published.agentTaskPolicy() == null
                                        ? java.util.Set.of()
                                        : java.util.Set.copyOf(
                                                published.agentTaskPolicy().toolNames()));
                if (engine.supportsModelOnlyReplay() && !store.allowModelOnlyReplay(run)) {
                    work.persistenceRejected = true;
                    return;
                }
            }
            if (agentPolicy != null) {
                execution.tag("agent.id", agentPolicy.id());
                execution.tag("agent.revision", String.valueOf(agentPolicy.revision()));
            }
            if (work.cancelled || closed) return;
            String text = run.text();
            if (text.isEmpty()) {
                store.step(run, "ASR", "RUNNING");
                try (var asr =
                        telemetry.detached(
                                "agent.stage.asr",
                                execution.parent(),
                                Map.of("run.id", run.id(), "session.id", run.sessionId()))) {
                    try {
                        text =
                                work.cancellation.await(
                                        () ->
                                                (org.streamagent.domain.conversation.SpeechPolicy
                                                                                .current()
                                                                        == null
                                                                ? models
                                                                : models.forSpeech(
                                                                        org.streamagent.domain
                                                                                .conversation
                                                                                .SpeechPolicy
                                                                                .current()))
                                                        .transcribe(run.audio())
                                                        .contextWrite(
                                                                c ->
                                                                        c.put(
                                                                                org.streamagent
                                                                                        .worker
                                                                                        .model
                                                                                        .ModelObservations
                                                                                        .Context
                                                                                        .class,
                                                                                org.streamagent
                                                                                        .worker
                                                                                        .model
                                                                                        .ModelObservations
                                                                                        .context(
                                                                                                run,
                                                                                                execution
                                                                                                        .parent()))),
                                        Duration.ofSeconds(
                                                org.streamagent.domain.conversation.SpeechPolicy
                                                                        .current()
                                                                == null
                                                        ? 25
                                                        : org.streamagent.domain.conversation
                                                                .SpeechPolicy.current()
                                                                .totalSeconds()));
                    } catch (RuntimeException ex) {
                        if (work.cancellation.getAsBoolean()) asr.cancelled();
                        else asr.error("model_failed");
                        throw ex;
                    }
                }
                if (text == null || text.isBlank())
                    throw new IllegalStateException("empty transcription");
                store.transcript(run, text);
                store.step(run, "ASR", "COMPLETED");
            }
            if (work.cancelled || closed || !store.active(run)) return;
            var selection = org.streamagent.domain.model.ExecutionSelection.current();
            var executionProfile = selection == null ? null : selection.profile();
            if (nativeGenerationSeconds < 1 || nativeGenerationSeconds > 3600)
                throw new IllegalStateException("invalid native generation deadline");
            int generationSeconds =
                    executionProfile == null
                            ? (published == null ? nativeGenerationSeconds : 90)
                            : executionProfile.generationSeconds();
            long at = store.now(), waitingDeadline = store.modelCapacityDeadline(run.id());
            work.generationDeadlineAt = at + TimeUnit.SECONDS.toMillis(generationSeconds);
            if (waitingDeadline > 0)
                work.generationDeadlineAt = Math.min(work.generationDeadlineAt, waitingDeadline);
            long generationDeadline =
                    System.nanoTime()
                            + TimeUnit.MILLISECONDS.toNanos(
                                    Math.max(0, work.generationDeadlineAt - at));
            var executionContext =
                    new org.streamagent.domain.execution.ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            execution.parent(),
                            work.cancellation,
                            generationDeadline,
                            () -> {
                                if (work.cancelled || closed || !store.active(run))
                                    throw new CancellationException("execution fenced");
                                if (agentAcl != null) agentAcl.requireAllReads(run.id());
                            });
            try (var resultContract =
                            org.streamagent.domain.model.ResultOutput.open(
                                    published == null
                                            ? null
                                            : published.capability().resultSchema());
                    var processorScope =
                            processors == null
                                    ? null
                                    : processors.open(executionContext, processorPlan)) {
                executionContext.checkActive();
                String preparedText = text;
                var messages = prepareContext(work, preparedText, execution.parent());
                generationRemaining(generationDeadline);
                requireRuntime(processorPlan, published);
                executionContext.checkActive();
                String finalCandidate;
                if (external(published)) {
                    var names =
                            published.agentTaskPolicy() == null
                                    ? java.util.Set.<String>of()
                                    : java.util.Set.copyOf(published.agentTaskPolicy().toolNames());
                    var engine = executionEngines.require(published.engine(), processorPlan, names);
                    if (!names.isEmpty() && engineTools == null)
                        throw new org.streamagent.domain.execution.ExecutionCapabilities
                                .Unavailable();
                    try (var toolSession =
                            names.isEmpty()
                                    ? null
                                    : engineTools.open(run, names, executionContext)) {
                        execution.tag("engine.id", published.engine().id());
                        execution.tag("engine.version", published.engine().version());
                        store.step(run, "LLM", "RUNNING");
                        finalCandidate =
                                externalEngineExecutor.execute(
                                        engine,
                                        new org.streamagent.domain.execution.ExecutionEngine
                                                .StartSpec(
                                                published.engine(),
                                                published.modelBinding(),
                                                messages,
                                                names,
                                                toolSession),
                                        executionContext,
                                        OutputBatching.preview(
                                                delta -> {
                                                    executionContext.checkActive();
                                                    if (work.firstOutput != null)
                                                        work.firstOutput.text();
                                                    var event =
                                                            org.streamagent.proto.ServerEvent
                                                                    .newBuilder()
                                                                    .setType("text.delta")
                                                                    .setText(delta)
                                                                    .build();
                                                    if (!output(work, event))
                                                        throw new java.util.concurrent
                                                                .CancellationException(
                                                                "execution fenced");
                                                    if (work.firstOutput != null)
                                                        work.firstOutput.committed();
                                                }),
                                        event ->
                                                budget.engineEvent(
                                                        event, published.modelBinding()));
                        store.step(run, "LLM", "COMPLETED");
                        // Apply the same bounded published-result repair as native execution.
                        // Only a successfully settled engine reaches here. Failed RPC/provider
                        // execution never becomes a formatting candidate or a successful task.
                        if (resultRepair != null)
                            finalCandidate =
                                    resultRepair.repair(
                                            run,
                                            executionContext,
                                            published,
                                            finalCandidate,
                                            budget,
                                            toolSession == null
                                                    ? messages
                                                    : toolSession.resultContext(messages));
                    }
                } else {
                    var conversation = runtime.open(executionContext, messages);
                    var pipeline = new ModelPipeline(models);
                    StringBuilder answer = new StringBuilder();
                    boolean more;
                    do {
                        if (work.cancelled || closed || !store.active(run)) return;
                        // v2 result is the final, no-tool-call turn. Earlier text remains a
                        // preview,
                        // never JSON input.
                        if (conversation.finalTextMode()
                                == org.streamagent.domain.execution.AgentRuntime.FinalTextMode
                                        .LAST_TURN) answer.setLength(0);
                        generationRemaining(generationDeadline);
                        int turnRetry = 0;
                        while (true) {
                            var emitted = new java.util.concurrent.atomic.AtomicBoolean();
                            var calls =
                                    new java.util.concurrent.atomic.AtomicReference<
                                            List<Models.ToolCall>>();
                            var turnOutput =
                                    (turnRetry == 0
                                                    ? conversation.next()
                                                    : conversation.retryNext())
                                            .<String>handle(
                                                    (chunk, sink) -> {
                                                        if (!chunk.content().isEmpty()
                                                                || !chunk.calls().isEmpty())
                                                            emitted.set(true);
                                                        if (!chunk.calls().isEmpty()) {
                                                            if (!calls.compareAndSet(
                                                                    null,
                                                                    List.copyOf(chunk.calls())))
                                                                throw new IllegalStateException(
                                                                        "duplicate tool-call"
                                                                                + " completion");
                                                        }
                                                        if (!chunk.content().isEmpty()) {
                                                            if (work.firstOutput != null)
                                                                work.firstOutput.text();
                                                            sink.next(chunk.content());
                                                        }
                                                    });
                            store.step(run, "LLM", "RUNNING");
                            work.steps.add(
                                    new String[] {
                                        "LLM", "RUNNING", String.valueOf(System.currentTimeMillis())
                                    });
                            var output =
                                    work.cancellation
                                            .guard(
                                                    OutputBatching.apply(
                                                            pipeline.output(
                                                                    turnOutput,
                                                                    (step, state) ->
                                                                            work.steps.add(
                                                                                    new String[] {
                                                                                        step,
                                                                                        state,
                                                                                        String
                                                                                                .valueOf(
                                                                                                        System
                                                                                                                .currentTimeMillis())
                                                                                    })),
                                                            outcome ->
                                                                    telemetry.event(
                                                                            "worker.text_fragment",
                                                                            outcome)))
                                            // First-response and idle clocks belong to the model's
                                            // SSE
                                            // transport. Text output omits heartbeat/role/tool
                                            // frames,
                                            // and also passes through TTS and batching; timing it
                                            // here
                                            // would incorrectly shorten those independently
                                            // configured
                                            // budgets. The whole pipeline still has this run
                                            // deadline.
                                            .takeUntilOther(
                                                    reactor.core.publisher.Mono.delay(
                                                                    Duration.ofNanos(
                                                                            generationRemaining(
                                                                                    generationDeadline)))
                                                            .flatMap(
                                                                    t ->
                                                                            reactor.core.publisher
                                                                                    .Mono.error(
                                                                                    new org
                                                                                            .streamagent
                                                                                            .domain
                                                                                            .model
                                                                                            .ModelFailure(
                                                                                            org
                                                                                                    .streamagent
                                                                                                    .domain
                                                                                                    .model
                                                                                                    .ModelFailure
                                                                                                    .Kind
                                                                                                    .MODEL_GENERATION_TIMEOUT))))
                                            .contextWrite(
                                                    c ->
                                                            c.put(
                                                                    org.streamagent.worker.model
                                                                            .ModelObservations
                                                                            .Context.class,
                                                                    org.streamagent.worker.model
                                                                            .ModelObservations
                                                                            .context(
                                                                                    run,
                                                                                    execution
                                                                                            .parent(),
                                                                                    work.firstOutput)));
                            var turnText = new StringBuilder();
                            // Resource order closes the upstream before JDBC cleanup and preserves
                            // a stream failure as the primary exception if permit cleanup also
                            // fails.
                            try (var turn = budget.turn();
                                    Stream<ServerEvent> stream = output.toStream(1)) {
                                work.stream = stream;
                                if (work.cancelled || closed) return;
                                var iterator = stream.iterator();
                                while (iterator.hasNext()) {
                                    ServerEvent event = iterator.next();
                                    flushSteps(work);
                                    // Text has no external blob side effects. Its output
                                    // transaction
                                    // checks live authorization, owner, epoch and lease under lock.
                                    // Audio still needs preflight checks before pacing/blob
                                    // storage.
                                    boolean plainText =
                                            event.getType().equals("text.delta")
                                                    && event.getAudio().isEmpty();
                                    if (work.cancelled
                                            || closed
                                            || Thread.currentThread().isInterrupted()
                                            || (!plainText && !store.active(run))) return;
                                    if (event.getType().equals("text.delta")) {
                                        if ((long) answer.length() + event.getText().length()
                                                        > 65536
                                                || (long) turnText.length()
                                                                + event.getText().length()
                                                        > 65536)
                                            throw new IllegalStateException(
                                                    "model final candidate exceeds limit");
                                        answer.append(event.getText());
                                        turnText.append(event.getText());
                                    }
                                    if (!event.getAudio().isEmpty())
                                        Thread.sleep(
                                                Math.max(
                                                        1,
                                                        event.getAudio().size() * 1000L / 48000));
                                    if (work.cancelled
                                            || closed
                                            || Thread.currentThread().isInterrupted()
                                            || (!plainText && !store.active(run))) return;
                                    if (!measure(observations, OUTPUT, () -> output(work, event)))
                                        return;
                                    if (event.getType().equals("text.delta")
                                            && work.firstOutput != null)
                                        work.firstOutput.committed();
                                    if (event.getType().equals("text.delta"))
                                        telemetry.event("worker.text_fragment", "persisted");
                                }
                            } catch (RuntimeException failure) {
                                if (!emitted.get()
                                        && calls.get() == null
                                        && conversation.recoverFinalAnswer(failure)) {
                                    executionContext.checkActive();
                                    generationRemaining(generationDeadline);
                                    telemetry.event(
                                            "agent.model.turn.retry", "final_answer_correction");
                                    turnRetry++;
                                    continue;
                                }
                                if (runtime instanceof NativeAgentRuntime
                                        && (published == null || published.protocolVersion() == 2)
                                        && !emitted.get()
                                        && calls.get() == null
                                        && turnRetry < modelTurnRetries
                                        && retryableModelTurn(failure)) {
                                    executionContext.checkActive();
                                    generationRemaining(generationDeadline);
                                    long delay =
                                            org.streamagent.domain.model.ModelRecovery.delayMillis(
                                                    failure,
                                                    turnRetry,
                                                    modelRetryBaseMs,
                                                    modelRetryMaxWaitMs,
                                                    java.util.concurrent.TimeUnit.NANOSECONDS
                                                            .toMillis(
                                                                    generationRemaining(
                                                                            generationDeadline)),
                                                    java.util.concurrent.ThreadLocalRandom.current()
                                                            .nextDouble());
                                    if (delay < 0) throw failure;
                                    telemetry.event("agent.model.turn.retry", "transient_upstream");
                                    turnRetry++;
                                    try (var waiting =
                                            telemetry.detached(
                                                    "agent.model.retry_wait",
                                                    work.traceParent,
                                                    Map.of(
                                                            "run.id",
                                                            run.id(),
                                                            "retry.attempt",
                                                            String.valueOf(turnRetry),
                                                            "retry.delay_ms",
                                                            String.valueOf(delay),
                                                            "error.model_code",
                                                            org.streamagent.domain.model
                                                                    .ModelFailure.find(failure)
                                                                    .code()))) {
                                        try {
                                            long until =
                                                    System.nanoTime()
                                                            + java.util.concurrent.TimeUnit
                                                                    .MILLISECONDS
                                                                    .toNanos(delay);
                                            while (System.nanoTime() < until) {
                                                executionContext.checkActive();
                                                generationRemaining(generationDeadline);
                                                Thread.sleep(
                                                        Math.max(
                                                                1,
                                                                Math.min(
                                                                        100,
                                                                        java.util.concurrent
                                                                                .TimeUnit
                                                                                .NANOSECONDS
                                                                                .toMillis(
                                                                                        until
                                                                                                - System
                                                                                                        .nanoTime()))));
                                            }
                                        } catch (java.util.concurrent.CancellationException
                                                | InterruptedException stopped) {
                                            waiting.cancelled();
                                            throw stopped;
                                        } catch (RuntimeException stopped) {
                                            waiting.error("retry_wait_stopped", stopped);
                                            throw stopped;
                                        }
                                    }
                                    executionContext.checkActive();
                                    continue;
                                }
                                throw failure;
                            }
                            flushSteps(work);
                            generationRemaining(generationDeadline);
                            more =
                                    conversation.continueWith(
                                            turnText.toString(),
                                            calls.get() == null ? List.of() : calls.get());
                            generationRemaining(generationDeadline);
                            break;
                        }
                    } while (more);
                    if (answer.isEmpty()) throw new IllegalStateException("empty answer");
                    finalCandidate = answer.toString();
                    if (resultRepair != null && runtime instanceof NativeAgentRuntime)
                        finalCandidate =
                                resultRepair.repair(
                                        run,
                                        executionContext,
                                        published,
                                        finalCandidate,
                                        budget,
                                        conversation.resultContext());
                }
                final String finalAnswer = finalCandidate;
                if (processorScope != null) processorScope.accept(finalAnswer);
                executionContext.checkActive();
                budget.finish();
                measure(
                        observations,
                        COMPLETE,
                        () -> {
                            var state =
                                    persist(
                                            work,
                                            "agent.task.complete",
                                            () -> store.complete(run, finalAnswer));
                            if (state != null
                                    && state.epochMatches()
                                    && "INVALID".equals(state.resultValidation()))
                                try {
                                    execution.error("result_validation_failed");
                                } catch (RuntimeException ignored) {
                                }
                            return null;
                        });
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("worker interrupted");
        }
    }

    private static boolean external(org.streamagent.domain.access.ApiAccess.Definition definition) {
        return definition != null && definition.engine() != null && definition.engine().external();
    }

    private void requireRuntime(
            org.streamagent.domain.execution.ProcessorPlan plan,
            org.streamagent.domain.access.ApiAccess.Definition published) {
        if (external(published)) {
            if (executionEngines == null
                    || externalEngineExecutor == null
                    || plan != null && (processors == null || !processors.supports(plan)))
                throw new org.streamagent.domain.execution.ExecutionCapabilities.Unavailable();
            executionEngines.require(
                    published.engine(),
                    plan,
                    published.agentTaskPolicy() == null
                            ? java.util.Set.of()
                            : java.util.Set.copyOf(published.agentTaskPolicy().toolNames()));
            return;
        }
        if (plan != null && (processors == null || !processors.supports(plan))
                || !org.streamagent.domain.execution.AgentRuntime.supportsProcessorPlan(
                        runtime, plan)
                || published != null
                        && !org.streamagent.domain.execution.AgentRuntime.supportsNativeProtocol(
                                runtime,
                                published.agentTaskPolicy() != null
                                        && !published.agentTaskPolicy().tools().isEmpty()))
            throw new org.streamagent.domain.execution.ExecutionCapabilities.Unavailable();
    }

    private List<Models.Message> prepareContext(Work work, String text, String parent) {
        var observation = observe(work, "agent.stage.context");
        try {
            return measure(
                    observations,
                    CONTEXT,
                    () ->
                            context.prepare(
                                    work.run,
                                    text,
                                    observation == null ? parent : observation.parent()));
        } catch (RuntimeException | Error failure) {
            observationError(observation, failure);
            throw failure;
        } finally {
            observationClose(observation);
        }
    }

    @org.springframework.beans.factory.annotation.Value("${agent.worker.model-turn-retries:2}")
    private int modelTurnRetries = 2;

    @org.springframework.beans.factory.annotation.Value("${agent.worker.model-retry-base-ms:1000}")
    private long modelRetryBaseMs = 1000;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.worker.model-retry-max-wait-ms:10000}")
    private long modelRetryMaxWaitMs = 10000;

    @jakarta.annotation.PostConstruct
    void validateModelTurnRetries() {
        if (modelTurnRetries < 0
                || modelTurnRetries > 3
                || modelRetryBaseMs < 1
                || modelRetryMaxWaitMs < modelRetryBaseMs
                || modelRetryMaxWaitMs > 60000)
            throw new IllegalArgumentException("invalid model turn retry policy");
    }

    private static boolean retryableModelTurn(Throwable error) {
        return org.streamagent.domain.model.ModelRecovery.retryable(error);
    }

    private static long generationRemaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0)
            throw new org.streamagent.domain.model.ModelFailure(
                    org.streamagent.domain.model.ModelFailure.Kind.MODEL_GENERATION_TIMEOUT);
        return remaining;
    }

    private void flushSteps(Work work) {
        // Reactor cancellation may interrupt scheduler threads. Keep all JDBC on the cooperative
        // worker.
        String[] step;
        while (!closed && !work.cancelled && (step = work.steps.poll()) != null) {
            String key = step[0];
            if (step[1].equals("RUNNING")) {
                var previous = work.spans.remove(key);
                if (previous != null) {
                    previous.cancelled();
                    previous.close();
                }
                work.spans.put(
                        key,
                        telemetry.detachedAt(
                                "agent.stage." + key.toLowerCase(Locale.ROOT),
                                work.traceParent,
                                Map.of("run.id", work.run.id(), "session.id", work.run.sessionId()),
                                Long.parseLong(step[2])));
            } else {
                var stage = work.spans.remove(key);
                if (stage != null) stage.close();
            }
            store.step(work.run, key, step[1]);
        }
    }

    @Override
    public void start() {
        synchronized (lifecycle) {
            if (started || closed || draining) return;
            if (renewConcurrency < 1 || renewConcurrency > 32 || renewMs < 10 || renewMs >= lease)
                throw new IllegalArgumentException("invalid worker renewal limits");
            renewalThreads =
                    new ThreadPoolExecutor(
                            renewConcurrency,
                            renewConcurrency,
                            0,
                            TimeUnit.MILLISECONDS,
                            new ArrayBlockingQueue<>(maxActive),
                            Thread.ofVirtual().name("worker-renew-", 0).factory(),
                            new ThreadPoolExecutor.AbortPolicy());
            started = true;
            if (workerNotifications != null)
                workSubscription = workerNotifications.subscribe(this::wake);
            threads.execute(
                    () -> {
                        try {
                            recover();
                        } catch (RuntimeException failure) {
                            LOG.warn(
                                    "Worker startup recovery failed; scheduled scan will retry"
                                            + " error_detail={}",
                                    org.streamagent.infrastructure.observability.FailureDiagnostics
                                            .describe(failure));
                        }
                    });
            renewalTimer.scheduleWithFixedDelay(
                    () -> {
                        try {
                            renew();
                        } catch (RuntimeException failure) {
                            LOG.warn(
                                    "Worker renewal dispatch failed error_detail={}",
                                    org.streamagent.infrastructure.observability.FailureDiagnostics
                                            .describe(failure));
                        }
                    },
                    renewMs,
                    renewMs,
                    TimeUnit.MILLISECONDS);
            wake();
        }
    }

    @Override
    public boolean isRunning() {
        return started && !closed;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void stop() {
        close();
    }

    @Override
    public void stop(Runnable callback) {
        try {
            close();
        } finally {
            callback.run();
        }
    }

    @PreDestroy
    public void close() {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainMs), renewAt = 0;
        if (!stopping.compareAndSet(false, true)) return;
        synchronized (lifecycle) {
            draining = true;
        }
        if (workSubscription != null)
            try {
                workSubscription.close();
            } catch (Exception ignored) {
            }
        pollRequested.set(false);
        pollDispatcher.getQueue().clear();
        pollDispatcher.shutdown();
        if (closed) return;
        try {
            while ((!running.isEmpty() || polling.get()) && System.nanoTime() < end) {
                if (System.nanoTime() >= renewAt) {
                    renew();
                    renewAt =
                            System.nanoTime()
                                    + TimeUnit.MILLISECONDS.toNanos(Math.max(100, lease / 3));
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            synchronized (lifecycle) {
                closed = true;
            }
            renewalTimer.shutdown();
            var renewals = renewalThreads;
            if (renewals != null) {
                renewals.getQueue().clear();
                renewals.shutdown();
            }
            try {
                running.values().forEach(this::cancel);
            } finally {
                threads.shutdown();
            }
            try {
                threads.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        // Leave RUNNING rows intact. Lease expiry enables recovery after a crash or restart.
    }
}
