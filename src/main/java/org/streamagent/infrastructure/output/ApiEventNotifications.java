package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.DeploymentSettings;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Advisory, coalesced wakeups. Only the committed SQL journal contains public event data. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiEventNotifications implements SmartLifecycle, AutoCloseable {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ApiEventNotifications.class);
    private static final int MAX_WATCHERS = 128, MAX_PENDING = 256;
    private final Map<String, Set<Watch>> watches = new HashMap<>();
    private int watchCount;
    private final LinkedHashMap<String, Long> pending = new LinkedHashMap<>();
    private boolean draining;
    private final StringRedisTemplate redis;
    private final String channel;
    private final MeterRegistry meters;
    private final RedisMessageListenerContainer container;
    private final ThreadPoolExecutor publisher, control, subscription, dispatch;
    private final AtomicBoolean starting = new AtomicBoolean();
    private final Object lifecycle = new Object();
    private final AtomicInteger publishing = new AtomicInteger();
    private volatile boolean running, closed, subscribed;

    /** Local-only construction also keeps direct domain fixtures free of Redis dependencies. */
    public ApiEventNotifications() {
        this(null, false, "local", false, null);
        start();
    }

    @Autowired
    public ApiEventNotifications(
            RedisOutputCache cache,
            StringRedisTemplate redis,
            DeploymentSettings deployment,
            MeterRegistry meters) {
        this(
                redis,
                cache.enabled(),
                cache.notificationChannel() + ":api-task",
                deployment.enabled("gateway"),
                meters);
    }

    public ApiEventNotifications(
            StringRedisTemplate redis,
            boolean enabled,
            String channel,
            boolean gateway,
            MeterRegistry meters) {
        this.redis = enabled ? Objects.requireNonNull(redis) : null;
        this.channel = channel;
        this.meters = meters;
        publisher = enabled ? executor("api-event-publish-", 1, 1) : null;
        if (enabled && gateway) {
            control = executor("api-event-control-", 1, 1);
            subscription = executor("api-event-subscription-", 1, 2);
            dispatch = executor("api-event-dispatch-", 2, 256);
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
        if (meters != null) {
            meters.gauge("agent.api.events.subscribers", this, ApiEventNotifications::subscribers);
            meters.gauge(
                    "agent.api.events.publish.pending",
                    this,
                    ApiEventNotifications::pendingPublications);
            meters.gauge("agent.api.events.publish.active", publishing, AtomicInteger::get);
            meters.gauge(
                    "agent.api.events.redis.subscribed",
                    this,
                    value -> value.redisSubscribed() ? 1 : 0);
        }
    }

    private ThreadPoolExecutor executor(String name, int threads, int capacity) {
        return new ThreadPoolExecutor(
                threads,
                threads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                Thread.ofVirtual().name(name, 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public synchronized int subscribers() {
        return watchCount;
    }

    public int pendingPublications() {
        synchronized (pending) {
            return pending.size();
        }
    }

    public boolean redisSubscribed() {
        return running && subscribed && container != null && container.isListening();
    }

    public synchronized Watch watch(String task) {
        if (closed) throw new IllegalStateException("API event notifications closed");
        if (watchCount >= MAX_WATCHERS) throw new IllegalStateException("API event observer limit");
        var watch = new Watch(task);
        watches.computeIfAbsent(task, ignored -> new HashSet<>()).add(watch);
        watchCount++;
        return watch;
    }

    private synchronized void remove(Watch watch) {
        var listeners = watches.get(watch.task);
        if (listeners != null && listeners.remove(watch)) {
            watchCount--;
            if (listeners.isEmpty()) watches.remove(watch.task);
        }
    }

    /**
     * Called after commit: no network I/O, blocking admission, or content queue on the commit
     * thread.
     */
    public void committed(String task, long sequence) {
        if (closed) return;
        signal(task);
        event("local", "received");
        if (redis == null || !running) return;
        synchronized (pending) {
            if (closed || !running) return;
            if (!pending.containsKey(task) && pending.size() >= MAX_PENDING) {
                event("redis", "dropped");
                return;
            }
            pending.merge(task, sequence, Math::max);
            if (draining) return;
            draining = true;
            try {
                publisher.execute(this::publishPending);
            } catch (RejectedExecutionException failure) {
                draining = false;
                pending.clear();
                event("redis", "dropped");
            }
        }
    }

    private void publishPending() {
        for (; ; ) {
            Map.Entry<String, Long> next;
            synchronized (pending) {
                if (closed || !running || pending.isEmpty()) {
                    pending.clear();
                    draining = false;
                    return;
                }
                var iterator = pending.entrySet().iterator();
                var entry = iterator.next();
                next = Map.entry(entry.getKey(), entry.getValue());
                iterator.remove();
            }
            publishing.incrementAndGet();
            try {
                redis.convertAndSend(channel, next.getKey() + ":" + next.getValue());
                event("redis", "published");
            } catch (RuntimeException failure) {
                event("redis", "publish_error");
            } finally {
                publishing.decrementAndGet();
            }
        }
    }

    private void signal(String task) {
        List<Watch> listeners;
        synchronized (this) {
            var found = watches.get(task);
            listeners = found == null ? List.of() : List.copyOf(found);
        }
        for (var watch : listeners) watch.signal();
    }

    public void read(String trigger) {
        if (meters != null) meters.counter("agent.api.events.read", "trigger", trigger).increment();
    }

    /** Server onNext only, not browser receipt. Historical replay has its own histogram. */
    public void previewDelivered(String task, long sequence, long ageNanos, boolean replay) {
        try {
            LOG.info(
                    "operation=first_output stage=sse_first_preview task_id={} event_seq={} mode={}"
                            + " observed_at={} elapsed_ms={}",
                    task,
                    sequence,
                    replay ? "replay" : "live",
                    System.currentTimeMillis(),
                    Math.max(0, ageNanos) / 1_000_000.0);
            if (meters != null)
                Timer.builder("agent.api.events.first.preview.delivery")
                        .description(
                                "Committed public event creation to first preview server onNext;"
                                        + " not client receipt")
                        .tag("mode", replay ? "replay" : "live")
                        .publishPercentileHistogram()
                        .maximumExpectedValue(Duration.ofSeconds(300))
                        .register(meters)
                        .record(Math.max(0, ageNanos), TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            /* Diagnostics must not interrupt an authorized event stream. */
        }
    }

    private void event(String source, String outcome) {
        if (meters != null)
            meters.counter("agent.api.events.wakeup", "source", source, "outcome", outcome)
                    .increment();
    }

    public final class Watch implements AutoCloseable {
        private final String task;
        private long version;
        private boolean stopped;
        private Sinks.One<Boolean> waiter;

        private Watch(String task) {
            this.task = task;
        }

        /**
         * Sample BEFORE reading SQL; a commit during the read must cause another immediate read.
         */
        public synchronized long version() {
            return version;
        }

        private void signal() {
            Sinks.One<Boolean> current;
            synchronized (this) {
                if (stopped) return;
                version++;
                current = waiter;
                waiter = null;
            }
            if (current != null) current.tryEmitValue(true);
        }

        /** At most one waiter and one version counter, even when the downstream has no demand. */
        public Mono<Boolean> awaitChange(long observed, Duration fallback) {
            return Mono.defer(
                    () -> {
                        final Sinks.One<Boolean> current;
                        synchronized (this) {
                            if (stopped)
                                return Mono.error(
                                        new IllegalStateException("API event observer closed"));
                            if (version != observed) return Mono.just(true);
                            if (waiter != null)
                                return Mono.error(
                                        new IllegalStateException("concurrent API event wait"));
                            current = Sinks.one();
                            waiter = current;
                        }
                        Runnable clear =
                                () -> {
                                    synchronized (this) {
                                        if (waiter == current) waiter = null;
                                    }
                                };
                        // Clear before downstream can synchronously start another read/wait cycle.
                        return current.asMono()
                                .timeout(fallback, Mono.just(false))
                                .doOnNext(ignored -> clear.run())
                                .doOnError(ignored -> clear.run())
                                .doFinally(ignored -> clear.run());
                    });
        }

        @Override
        public void close() {
            Sinks.One<Boolean> current;
            synchronized (this) {
                if (stopped) return;
                stopped = true;
                current = waiter;
                waiter = null;
            }
            remove(this);
            // Closing an SSE subscription is normal cancellation, not a failed notification.
            // An error here races Flux.using cleanup and can become onErrorDropped.
            if (current != null) current.tryEmitValue(false);
        }
    }

    private final class Listener implements MessageListener, SubscriptionListener {
        @Override
        public void onChannelSubscribed(byte[] ignored, long count) {
            subscribed = true;
            event("redis", "subscribed");
        }

        @Override
        public void onChannelUnsubscribed(byte[] ignored, long count) {
            subscribed = false;
        }

        @Override
        public void onMessage(Message message, byte[] pattern) {
            if (!running || closed || message.getBody().length > 100) return;
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            int colon = body.indexOf(':');
            if (colon != 36) return;
            String task = body.substring(0, colon);
            if (!task.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return;
            try {
                if (Long.parseLong(body.substring(colon + 1)) < 1) return;
            } catch (NumberFormatException ignored) {
                return;
            }
            event("redis", "received");
            signal(task);
        }
    }

    @Override
    public void start() {
        if (closed) throw new IllegalStateException("API event notifications closed");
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
        synchronized (pending) {
            pending.clear();
        }
        synchronized (lifecycle) {
            if (container != null) container.stop();
        }
    }

    @PreDestroy
    @Override
    public void close() {
        List<Watch> active;
        synchronized (this) {
            if (closed) return;
            closed = true;
            active = watches.values().stream().flatMap(Set::stream).toList();
        }
        active.forEach(Watch::close);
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
