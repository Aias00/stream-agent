package org.streamagent.infrastructure.execution;

import io.micrometer.core.instrument.MeterRegistry;

import jakarta.annotation.PreDestroy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.infrastructure.output.RedisOutputCache;

/** Separate bounded wakeup channel; SQL workflow/node rows remain the dispatch authority. */
@Component
@ConditionalOnExpression(
        "${agent.api.enabled:false} && (${agent.api.workflows-enabled:false} ||"
                + " ${agent.api.executions-enabled:false})")
public final class WorkflowNotifications implements SmartLifecycle, AutoCloseable {
    private final WorkerNotifications delegate;

    public WorkflowNotifications(
            RedisOutputCache cache,
            StringRedisTemplate redis,
            DeploymentSettings deployment,
            MeterRegistry meters) {
        delegate =
                new WorkerNotifications(
                        redis,
                        cache.enabled(),
                        cache.notificationChannel() + ":workflow-ready",
                        deployment.enabled("worker"),
                        meters);
    }

    public AutoCloseable subscribe(Runnable listener) {
        return delegate.subscribe(listener);
    }

    public void committed() {
        delegate.committed();
    }

    @Scheduled(fixedDelay = 1000)
    public void reconnect() {
        delegate.subscribeRedis();
    }

    @Override
    public void start() {
        delegate.start();
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    @Override
    public boolean isRunning() {
        return delegate.isRunning();
    }

    @Override
    public int getPhase() {
        return 0;
    }

    @PreDestroy
    @Override
    public void close() {
        delegate.close();
    }
}
