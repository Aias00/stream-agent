package org.streamagent.worker.execution;

import jakarta.annotation.PreDestroy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ApiWorkflows;
import org.streamagent.infrastructure.execution.WorkflowNotifications;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Coalesced hints and periodic recovery; no executor slot is retained while children run. */
@Component
@EnabledRole("worker")
@ConditionalOnExpression(
        "${agent.api.enabled:false} && (${agent.api.workflows-enabled:false} ||"
                + " ${agent.api.executions-enabled:false})")
public final class WorkflowCoordinator implements SmartLifecycle, AutoCloseable {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(WorkflowCoordinator.class);
    private final ApiWorkflows workflows;
    private final WorkflowNotifications notifications;
    private final ThreadPoolExecutor dispatcher =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1),
                    Thread.ofVirtual().name("workflow-coordinator-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean pending = new AtomicBoolean(), scheduled = new AtomicBoolean();
    private volatile boolean running, closed;
    private AutoCloseable subscription;

    public WorkflowCoordinator(ApiWorkflows workflows, WorkflowNotifications notifications) {
        this.workflows = workflows;
        this.notifications = notifications;
    }

    @Scheduled(fixedDelay = 250)
    public void wake() {
        if (!running || closed) return;
        pending.set(true);
        dispatch();
    }

    private void dispatch() {
        if (!running || closed || !scheduled.compareAndSet(false, true)) return;
        try {
            dispatcher.execute(
                    () -> {
                        try {
                            if (pending.getAndSet(false) && running && !closed) workflows.scan();
                        } catch (RuntimeException failure) {
                            LOG.warn(
                                    "Workflow coordination deferred error_type={}",
                                    failure.getClass().getSimpleName());
                        } finally {
                            scheduled.set(false);
                            if (pending.get() && running && !closed) dispatch();
                        }
                    });
        } catch (RejectedExecutionException ignored) {
            scheduled.set(false);
        }
    }

    @Override
    public synchronized void start() {
        if (closed) throw new IllegalStateException("workflow coordinator closed");
        if (running) return;
        subscription = notifications.subscribe(this::wake);
        running = true;
        wake();
    }

    @Override
    public synchronized void stop() {
        running = false;
        pending.set(false);
        if (subscription != null)
            try {
                subscription.close();
            } catch (Exception ignored) {
            }
        subscription = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 100;
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        stop();
        dispatcher.shutdown();
    }
}
