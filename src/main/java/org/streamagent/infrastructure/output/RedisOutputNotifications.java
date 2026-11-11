package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.*;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.*;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.bootstrap.deployment.DeploymentSettings;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** Advisory wakeups only: Stream/SQL sequence replay remains the source of message contents. */
@Component("redisDelivery")
public class RedisOutputNotifications implements SmartLifecycle, HealthIndicator, AutoCloseable {
    public static final class Unavailable extends ResponseStatusException {
        public Unavailable() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "realtime delivery temporarily unavailable");
        }
    }

    private final RedisOutputCache cache;
    private final boolean required, runtime;
    private final MeterRegistry meters;
    private final RedisMessageListenerContainer container;
    private final CopyOnWriteArrayList<BiConsumer<String, Long>> listeners =
            new CopyOnWriteArrayList<>();
    private final ExecutorService subscription =
            Executors.newSingleThreadExecutor(
                    Thread.ofVirtual().name("output-subscription-", 0).factory());
    private final ThreadPoolExecutor dispatch;
    private final AtomicBoolean starting = new AtomicBoolean();
    private volatile boolean running, subscribed, closed;
    private volatile long healthyUntil, lastProbeStarted, lastProbeSuccess;
    private volatile boolean probeFailed;
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(RedisOutputNotifications.class);

    public RedisOutputNotifications(
            RedisOutputCache cache,
            StringRedisTemplate redis,
            DeploymentSettings deployment,
            @Value("${agent.redis.required:false}") boolean required,
            MeterRegistry meters) {
        this.cache = cache;
        this.required = required;
        this.runtime = deployment.enabled("runtime");
        this.meters = meters;
        if (required && !cache.enabled())
            throw new IllegalArgumentException("required Redis delivery must be enabled");
        dispatch =
                new ThreadPoolExecutor(
                        2,
                        2,
                        0,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(1024),
                        Thread.ofVirtual().name("output-notification-", 0).factory(),
                        (task, executor) -> event("dropped"));
        container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redis.getConnectionFactory());
        container.setSubscriptionExecutor(subscription);
        container.setTaskExecutor(dispatch);
        container.setRecoveryInterval(1000);
        container.setMaxSubscriptionRegistrationWaitingTime(1000);
        container.setErrorHandler(
                error -> {
                    subscribed = false;
                    event("subscription_error");
                });
        container.addMessageListener(new Listener(), new ChannelTopic(cache.notificationChannel()));
        container.afterPropertiesSet();
        if (meters != null) {
            meters.gauge(
                    "agent.output.notifications.available",
                    this,
                    value -> value.notificationsActive() ? 1 : 0);
            meters.gauge(
                    "agent.output.notifications.probe.age.seconds",
                    this,
                    value ->
                            value.lastProbeSuccess == 0
                                    ? -1
                                    : Math.max(0, System.nanoTime() - value.lastProbeSuccess)
                                            / 1e9);
        }
    }

    public boolean required() {
        return required;
    }

    public boolean available() {
        return !required || transportAvailable();
    }

    private boolean transportAvailable() {
        return unavailableReason() == null;
    }

    private String unavailableReason() {
        if (!running || closed) return "stopped";
        if (!cache.enabled()) return "disabled";
        if (healthyUntil == 0) return probeFailed ? "probe_failed" : "not_probed";
        if (System.nanoTime() - healthyUntil >= 0) return "probe_expired";
        if (runtime && (!subscribed || !container.isListening())) return "subscription_inactive";
        return null;
    }

    public boolean notificationsActive() {
        return runtime && transportAvailable();
    }

    public void requireAvailable() {
        String reason = unavailableReason();
        if (required && reason != null) {
            LOG.debug(
                    "Required Redis delivery unavailable reason={} probe_age_ms={}",
                    reason,
                    lastProbeSuccess == 0
                            ? -1
                            : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastProbeSuccess));
            throw new Unavailable();
        }
    }

    public void unavailable() {
        healthyUntil = 0;
    }

    public AutoCloseable subscribe(BiConsumer<String, Long> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    @Override
    public Health health() {
        String reason = unavailableReason();
        return !required || reason == null
                ? Health.up().build()
                : Health.down().withDetail("reason", reason).build();
    }

    @Override
    public synchronized void start() {
        if (closed) throw new IllegalStateException("output notifications closed");
        if (running) return;
        running = true;
        probe();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 0;
    }

    // Probe cadence must not add a full idle second after a slow but successful PING.
    @Scheduled(fixedRate = 1000)
    public synchronized void probe() {
        if (!running || !cache.enabled()) return;
        long started = System.nanoTime();
        if (meters != null && lastProbeStarted != 0)
            meters.timer("agent.output.notifications.probe.interval")
                    .record(started - lastProbeStarted, TimeUnit.NANOSECONDS);
        lastProbeStarted = started;
        boolean success = false;
        try {
            cache.checkAvailable();
            lastProbeSuccess = System.nanoTime();
            healthyUntil = lastProbeSuccess + TimeUnit.SECONDS.toNanos(2);
            probeFailed = false;
            success = true;
        } catch (RuntimeException ex) {
            probeFailed = true;
            unavailable();
            LOG.debug("Redis delivery probe failed type={}", ex.getClass().getSimpleName());
        } finally {
            if (meters != null)
                meters.timer(
                                "agent.output.notifications.probe.duration",
                                "outcome",
                                success ? "success" : "error")
                        .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
        // An initial subscription failure can leave the container running but not listening.
        if (runtime
                && healthyUntil != 0
                && (!container.isRunning() || !container.isListening() || !subscribed)
                && starting.compareAndSet(false, true))
            try {
                container.stop();
                subscribed = false;
                container.start();
            } catch (RuntimeException ex) {
                subscribed = false;
                event("subscription_error");
            } finally {
                starting.set(false);
            }
    }

    private final class Listener implements MessageListener, SubscriptionListener {
        @Override
        public void onChannelSubscribed(byte[] channel, long count) {
            subscribed = true;
            event("subscribed");
        }

        @Override
        public void onChannelUnsubscribed(byte[] channel, long count) {
            subscribed = false;
        }

        @Override
        public void onMessage(Message message, byte[] pattern) {
            if (!running || message.getBody().length > 180) return;
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            int separator = body.lastIndexOf(':');
            if (separator < 1) return;
            String session = body.substring(0, separator);
            long seq;
            try {
                seq = Long.parseLong(body.substring(separator + 1));
            } catch (NumberFormatException ex) {
                return;
            }
            if (seq < 1 || !session.matches("[A-Za-z0-9_-]{1,128}")) return;
            event("received");
            for (var listener : listeners)
                try {
                    listener.accept(session, seq);
                } catch (RuntimeException ex) {
                    event("listener_error");
                }
        }
    }

    private void event(String outcome) {
        if (meters != null)
            meters.counter("agent.output.notifications", "outcome", outcome).increment();
    }

    @Override
    public synchronized void stop() {
        running = false;
        subscribed = false;
        unavailable();
        container.stop();
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        stop();
        listeners.clear();
        try {
            container.destroy();
        } catch (Exception ignored) {
        }
        subscription.shutdownNow();
        dispatch.shutdownNow();
    }
}
