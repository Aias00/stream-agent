package org.streamagent.infrastructure.execution;

import io.micrometer.core.instrument.MeterRegistry;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.infrastructure.output.RedisOutputCache;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * A bounded hint to scan the authoritative, fairly ordered SQL queue; contains no task or user
 * data.
 */
@Component
public class WorkerNotifications implements SmartLifecycle, AutoCloseable {
    private static final String READY = "ready";
    private final AtomicReference<Runnable> listener = new AtomicReference<>();
    private final AtomicBoolean pending = new AtomicBoolean(),
            publishing = new AtomicBoolean(),
            starting = new AtomicBoolean();
    private final StringRedisTemplate redis;
    private final String channel;
    private final MeterRegistry meters;
    private final RedisMessageListenerContainer container;
    private final ThreadPoolExecutor publisher, control, subscription, dispatch;
    private final Object lifecycle = new Object();
    private volatile boolean running, closed, subscribed;

    public WorkerNotifications() {
        this(null, false, "local", false, null);
        start();
    }

    @Autowired
    public WorkerNotifications(
            RedisOutputCache cache,
            StringRedisTemplate redis,
            DeploymentSettings deployment,
            MeterRegistry meters) {
        this(
                redis,
                cache.enabled(),
                cache.notificationChannel() + ":worker-ready",
                deployment.enabled("worker"),
                meters);
    }

    public WorkerNotifications(
            StringRedisTemplate redis,
            boolean enabled,
            String channel,
            boolean worker,
            MeterRegistry meters) {
        this.redis = enabled ? Objects.requireNonNull(redis) : null;
        this.channel = channel;
        this.meters = meters;
        publisher = enabled ? executor("worker-ready-publish-", 1, 1) : null;
        if (enabled && worker) {
            control = executor("worker-ready-control-", 1, 1);
            subscription = executor("worker-ready-subscription-", 1, 2);
            dispatch = executor("worker-ready-dispatch-", 1, 16);
            container = new RedisMessageListenerContainer();
            container.setConnectionFactory(Objects.requireNonNull(redis.getConnectionFactory()));
            container.setSubscriptionExecutor(subscription);
            container.setTaskExecutor(dispatch);
            container.setRecoveryInterval(1000);
            container.setMaxSubscriptionRegistrationWaitingTime(1000);
            container.setErrorHandler(
                    error -> {
                        subscribed = false;
                        event("redis", "subscription_error");
                    });
            container.addMessageListener(new Listener(), new ChannelTopic(channel));
            container.afterPropertiesSet();
        } else {
            container = null;
            control = null;
            subscription = null;
            dispatch = null;
        }
    }

    private static ThreadPoolExecutor executor(String name, int threads, int capacity) {
        return new ThreadPoolExecutor(
                threads,
                threads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                Thread.ofVirtual().name(name, 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * The listener must only signal its own dispatcher; it must never perform I/O on the calling
     * thread.
     */
    public AutoCloseable subscribe(Runnable wake) {
        Objects.requireNonNull(wake);
        if (closed || !listener.compareAndSet(null, wake))
            throw new IllegalStateException("worker notification listener unavailable");
        if (closed) {
            listener.compareAndSet(wake, null);
            throw new IllegalStateException("worker notifications closed");
        }
        return () -> listener.compareAndSet(wake, null);
    }

    private void signal() {
        var wake = listener.get();
        if (running && !closed && wake != null)
            try {
                wake.run();
            } catch (RuntimeException ignored) {
                event("local", "signal_error");
            }
    }

    /** afterCommit: no JDBC, Redis I/O, waiting for capacity or per-task queue allocation. */
    public void committed() {
        if (closed || !running) return;
        signal();
        event("local", "received");
        if (redis == null || !running) return;
        pending.set(true);
        schedulePublication();
    }

    private void schedulePublication() {
        if (closed || !running || !publishing.compareAndSet(false, true)) return;
        try {
            publisher.execute(
                    () -> {
                        try {
                            while (!closed && running && pending.getAndSet(false))
                                try {
                                    redis.convertAndSend(channel, READY);
                                    event("redis", "published");
                                } catch (RuntimeException failure) {
                                    event("redis", "publish_error");
                                }
                        } finally {
                            publishing.set(false);
                            if (pending.get() && !closed && running) schedulePublication();
                        }
                    });
        } catch (RejectedExecutionException ignored) {
            publishing.set(false);
            event("redis", "dropped");
        }
    }

    public boolean pendingPublication() {
        return pending.get();
    }

    public boolean redisSubscribed() {
        return running && subscribed && container != null && container.isListening();
    }

    private void event(String source, String outcome) {
        if (meters != null)
            meters.counter("agent.worker.wakeup", "source", source, "outcome", outcome).increment();
    }

    private final class Listener implements MessageListener, SubscriptionListener {
        @Override
        public void onChannelSubscribed(byte[] channel, long count) {
            subscribed = true;
            signal();
            event("redis", "subscribed");
        }

        @Override
        public void onChannelUnsubscribed(byte[] channel, long count) {
            subscribed = false;
        }

        @Override
        public void onMessage(Message message, byte[] pattern) {
            if (!running
                    || closed
                    || !Arrays.equals(message.getBody(), READY.getBytes(StandardCharsets.UTF_8)))
                return;
            event("redis", "received");
            signal();
        }
    }

    @Override
    public void start() {
        if (closed) throw new IllegalStateException("worker notifications closed");
        running = true;
        subscribeRedis();
    }

    @Scheduled(fixedDelay = 1000)
    public void subscribeRedis() {
        if (!running
                || closed
                || container == null
                || redisSubscribed()
                || !starting.compareAndSet(false, true)) return;
        try {
            control.execute(
                    () -> {
                        try {
                            synchronized (lifecycle) {
                                if (!running || closed) return;
                                if (container.isRunning()) container.stop();
                                subscribed = false;
                                container.start();
                            }
                        } catch (RuntimeException failure) {
                            event("redis", "subscription_error");
                        } finally {
                            starting.set(false);
                        }
                    });
        } catch (RejectedExecutionException failure) {
            starting.set(false);
            event("redis", "subscription_error");
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 0;
    }

    @Override
    public void stop() {
        running = false;
        subscribed = false;
        pending.set(false);
        synchronized (lifecycle) {
            if (container != null) container.stop();
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        listener.set(null);
        stop();
        if (container != null)
            try {
                container.destroy();
            } catch (Exception ignored) {
            }
        for (var executor : Arrays.asList(publisher, control, subscription, dispatch))
            if (executor != null) executor.shutdownNow();
    }
}
