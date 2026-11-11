package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.TaskTelemetry;

import reactor.core.publisher.*;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.*;

/** Demand-driven, bounded database pages. A disconnected observer never cancels a Run. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiEventStreams {
    private final ApiTaskEvents events;
    private final DatabaseTasks database;
    private final Duration duration, renewal, fallback;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry telemetry;

    private int active;
    private final Map<String, Integer> clients = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ApiEventStreams(ApiTaskEvents events, DatabaseTasks database) {
        this(events, database, Duration.ofSeconds(300), Duration.ofSeconds(10));
    }

    public ApiEventStreams(
            ApiTaskEvents events, DatabaseTasks database, Duration duration, Duration renewal) {
        this(events, database, duration, renewal, Duration.ofMillis(250));
    }

    public ApiEventStreams(
            ApiTaskEvents events,
            DatabaseTasks database,
            Duration duration,
            Duration renewal,
            Duration fallback) {
        this.events = events;
        this.database = database;
        this.duration = duration;
        this.renewal = renewal;
        this.fallback = fallback;
    }

    private synchronized boolean admit(String client) {
        int count = clients.getOrDefault(client, 0);
        if (active >= 128 || count >= 8) return false;
        active++;
        clients.put(client, count + 1);
        return true;
    }

    private synchronized void release(String client) {
        active--;
        int count = clients.getOrDefault(client, 1) - 1;
        if (count == 0) clients.remove(client);
        else clients.put(client, count);
    }

    private ServerSentEvent<Map<String, Object>> error(Throwable failure) {
        String code = "STREAM_UNAVAILABLE";
        boolean retryable = true;
        if (failure instanceof ApiProblem problem) {
            code = problem.code;
            retryable = Set.of(409, 429, 503).contains(problem.status);
        }
        return error(code, retryable);
    }

    private ServerSentEvent<Map<String, Object>> error(String code, boolean retryable) {
        return ServerSentEvent.<Map<String, Object>>builder(
                        Map.of("code", code, "retryable", retryable))
                .event("stream.error")
                .build();
    }

    /**
     * Open without cancelling JDBC; a discarded HTTP response must not strand its unconsumed body
     * lease.
     */
    public Mono<ResponseEntity<Flux<ServerSentEvent<Map<String, Object>>>>> response(
            TaskEventSource source, Callable<ApiTaskEvents.Subscription> admission) {
        return Mono.defer(
                () -> {
                    var acquired = new AtomicReference<ApiTaskEvents.Subscription>();
                    var bodyStarted = new AtomicBoolean();
                    var released = new AtomicBoolean();
                    java.util.function.Consumer<ApiTaskEvents.Subscription> discard =
                            sub -> {
                                if (sub != null && released.compareAndSet(false, true))
                                    close(source, sub).subscribe();
                            };
                    return database.call(admission)
                            .doOnDiscard(ApiTaskEvents.Subscription.class, discard)
                            .map(
                                    sub -> {
                                        acquired.set(sub);
                                        var body =
                                                Flux.defer(
                                                                () -> {
                                                                    bodyStarted.set(true);
                                                                    return stream(source, sub);
                                                                })
                                                        .doFinally(
                                                                signal -> {
                                                                    if (signal == SignalType.CANCEL)
                                                                        discard.accept(sub);
                                                                });
                                        return ResponseEntity.ok()
                                                .contentType(MediaType.TEXT_EVENT_STREAM)
                                                .header("X-Accel-Buffering", "no")
                                                .body(body);
                                    })
                            .doOnDiscard(
                                    ResponseEntity.class,
                                    ignored -> {
                                        if (!bodyStarted.get()) discard.accept(acquired.get());
                                    })
                            .doFinally(
                                    signal -> {
                                        if (signal == SignalType.CANCEL && !bodyStarted.get())
                                            discard.accept(acquired.get());
                                    });
                });
    }

    public Flux<ServerSentEvent<Map<String, Object>>> stream(
            ApiTaskEvents.Subscription subscription) {
        return stream(events, subscription);
    }

    public Flux<ServerSentEvent<Map<String, Object>>> stream(
            TaskEventSource source, ApiTaskEvents.Subscription subscription) {
        return stream(source, subscription, "sse");
    }

    public Flux<ServerSentEvent<Map<String, Object>>> stream(
            TaskEventSource source, ApiTaskEvents.Subscription subscription, String transport) {
        if (!Set.of("sse", "websocket").contains(transport))
            throw new IllegalArgumentException("invalid event delivery transport");
        return Flux.defer(
                () -> {
                    var delivery = new DeliveryTrace(subscription, transport);
                    if (!admit(subscription.caller().clientId())) {
                        delivery.reason.set("admission_rejected");
                        return close(source, subscription)
                                .thenMany(Flux.just(error("STREAM_LIMITED", true)))
                                .doFinally(delivery::finish);
                    }
                    return Flux.usingWhen(
                                    Mono.just(subscription)
                                            .doOnDiscard(
                                                    ApiTaskEvents.Subscription.class,
                                                    sub -> close(source, sub).subscribe()),
                                    sub ->
                                            Flux.using(
                                                    () ->
                                                            source.notifications()
                                                                    .watch(sub.taskId()),
                                                    wake -> {
                                                        var after = new AtomicLong(sub.cursor());
                                                        var terminal = new AtomicBoolean();
                                                        var snapshotSent = new AtomicBoolean();
                                                        var heartbeat =
                                                                new AtomicLong(System.nanoTime());
                                                        var trigger =
                                                                new AtomicReference<>("initial");
                                                        var firstPreview =
                                                                new AtomicReference<
                                                                        ApiTaskEvents.Event>();
                                                        var firstPreviewDelivered =
                                                                new AtomicBoolean();
                                                        var opening =
                                                                ServerSentEvent
                                                                        .<Map<String, Object>>
                                                                                builder()
                                                                        .comment("connected")
                                                                        .retry(
                                                                                Duration.ofSeconds(
                                                                                        1))
                                                                        .build();
                                                        var pages =
                                                                Flux.defer(
                                                                                () -> {
                                                                                    long
                                                                                            previous =
                                                                                                    after
                                                                                                            .get(),
                                                                                            observed =
                                                                                                    wake
                                                                                                            .version();
                                                                                    source.notifications()
                                                                                            .read(
                                                                                                    trigger
                                                                                                            .get());
                                                                                    return database.call(
                                                                                                    () ->
                                                                                                            source
                                                                                                                    .read(
                                                                                                                            sub,
                                                                                                                            previous))
                                                                                            .flatMapMany(
                                                                                                    batch -> {
                                                                                                        after
                                                                                                                .set(
                                                                                                                        batch
                                                                                                                                .cursor());
                                                                                                        terminal
                                                                                                                .set(
                                                                                                                        batch
                                                                                                                                .terminal());
                                                                                                        var
                                                                                                                frames =
                                                                                                                        new ArrayList<
                                                                                                                                ServerSentEvent<
                                                                                                                                        Map<
                                                                                                                                                String,
                                                                                                                                                Object>>>();
                                                                                                        for (var
                                                                                                                event :
                                                                                                                        batch
                                                                                                                                .events()) {
                                                                                                            if (event.type()
                                                                                                                    .equals(
                                                                                                                            "task.preview"))
                                                                                                                firstPreview
                                                                                                                        .compareAndSet(
                                                                                                                                null,
                                                                                                                                event);
                                                                                                            frames
                                                                                                                    .add(
                                                                                                                            ServerSentEvent
                                                                                                                                    .<Map<
                                                                                                                                                    String,
                                                                                                                                                    Object>>
                                                                                                                                            builder(
                                                                                                                                                    event
                                                                                                                                                            .data())
                                                                                                                                    .event(
                                                                                                                                            event
                                                                                                                                                    .type())
                                                                                                                                    .id(
                                                                                                                                            sub
                                                                                                                                                            .taskId()
                                                                                                                                                    + ":"
                                                                                                                                                    + event
                                                                                                                                                            .sequence())
                                                                                                                                    .build());
                                                                                                        }
                                                                                                        if (batch
                                                                                                                                .snapshot()
                                                                                                                        != null
                                                                                                                && (batch
                                                                                                                                .terminal()
                                                                                                                        || snapshotSent
                                                                                                                                .compareAndSet(
                                                                                                                                        false,
                                                                                                                                        true)))
                                                                                                            frames
                                                                                                                    .add(
                                                                                                                            ServerSentEvent
                                                                                                                                    .<Map<
                                                                                                                                                    String,
                                                                                                                                                    Object>>
                                                                                                                                            builder(
                                                                                                                                                    batch
                                                                                                                                                            .snapshot())
                                                                                                                                    .event(
                                                                                                                                            java
                                                                                                                                                    .util
                                                                                                                                                    .Objects
                                                                                                                                                    .requireNonNullElse(
                                                                                                                                                            source
                                                                                                                                                                    .snapshotEvent(),
                                                                                                                                                            "task.snapshot"))
                                                                                                                                    .build());
                                                                                                        if (!frames
                                                                                                                .isEmpty())
                                                                                                            heartbeat
                                                                                                                    .set(
                                                                                                                            System
                                                                                                                                    .nanoTime());
                                                                                                        else if (System
                                                                                                                                .nanoTime()
                                                                                                                        - heartbeat
                                                                                                                                .get()
                                                                                                                >= Duration
                                                                                                                        .ofSeconds(
                                                                                                                                15)
                                                                                                                        .toNanos()) {
                                                                                                            frames
                                                                                                                    .add(
                                                                                                                            ServerSentEvent
                                                                                                                                    .<Map<
                                                                                                                                                    String,
                                                                                                                                                    Object>>
                                                                                                                                            builder()
                                                                                                                                    .comment(
                                                                                                                                            "heartbeat")
                                                                                                                                    .build());
                                                                                                            heartbeat
                                                                                                                    .set(
                                                                                                                            System
                                                                                                                                    .nanoTime());
                                                                                                        }
                                                                                                        boolean
                                                                                                                more =
                                                                                                                        batch
                                                                                                                                        .hasMore()
                                                                                                                                || batch
                                                                                                                                                        .cursor()
                                                                                                                                                - previous
                                                                                                                                        >= 64;
                                                                                                        if (more)
                                                                                                            trigger
                                                                                                                    .set(
                                                                                                                            "page");
                                                                                                        Flux<
                                                                                                                        ServerSentEvent<
                                                                                                                                Map<
                                                                                                                                        String,
                                                                                                                                        Object>>>
                                                                                                                delay =
                                                                                                                        batch
                                                                                                                                                .terminal()
                                                                                                                                        || more
                                                                                                                                ? Flux
                                                                                                                                        .empty()
                                                                                                                                : wake.awaitChange(
                                                                                                                                                observed,
                                                                                                                                                fallback)
                                                                                                                                        .doOnNext(
                                                                                                                                                notified ->
                                                                                                                                                        trigger
                                                                                                                                                                .set(
                                                                                                                                                                        notified
                                                                                                                                                                                ? "wakeup"
                                                                                                                                                                                : "fallback"))
                                                                                                                                        .thenMany(
                                                                                                                                                Flux
                                                                                                                                                        .empty());
                                                                                                        return Flux
                                                                                                                .fromIterable(
                                                                                                                        frames)
                                                                                                                .concatWith(
                                                                                                                        delay);
                                                                                                    });
                                                                                })
                                                                        .repeat(
                                                                                () ->
                                                                                        !terminal
                                                                                                .get());
                                                        var keepLease =
                                                                Flux.interval(renewal)
                                                                        .concatMap(
                                                                                tick ->
                                                                                        database
                                                                                                .call(
                                                                                                        () -> {
                                                                                                            source
                                                                                                                    .renew(
                                                                                                                            sub);
                                                                                                            return true;
                                                                                                        }),
                                                                                1)
                                                                        .then();
                                                        return Flux.concat(
                                                                        Flux.just(opening), pages)
                                                                .takeUntilOther(
                                                                        Mono.delay(duration)
                                                                                .doOnNext(
                                                                                        ignored ->
                                                                                                delivery
                                                                                                        .reason
                                                                                                        .compareAndSet(
                                                                                                                "completed",
                                                                                                                "duration")))
                                                                .takeUntilOther(keepLease)
                                                                .doOnNext(
                                                                        frame -> {
                                                                            delivery.event(frame);
                                                                            if ("task.preview"
                                                                                            .equals(
                                                                                                    frame
                                                                                                            .event())
                                                                                    && firstPreviewDelivered
                                                                                            .compareAndSet(
                                                                                                    false,
                                                                                                    true)) {
                                                                                var event =
                                                                                        firstPreview
                                                                                                .get();
                                                                                source.notifications()
                                                                                        .previewDelivered(
                                                                                                sub
                                                                                                        .taskId(),
                                                                                                event
                                                                                                        .sequence(),
                                                                                                event
                                                                                                                .ageAtReadNanos()
                                                                                                        + Math
                                                                                                                .max(
                                                                                                                        0,
                                                                                                                        System
                                                                                                                                        .nanoTime()
                                                                                                                                - event
                                                                                                                                        .readAtNanos()),
                                                                                                event
                                                                                                                .sequence()
                                                                                                        <= sub
                                                                                                                .highWaterAtOpen());
                                                                            }
                                                                        });
                                                    },
                                                    org.streamagent.infrastructure.output
                                                                    .ApiEventNotifications.Watch
                                                            ::close),
                                    sub -> close(source, sub),
                                    (sub, failure) -> close(source, sub),
                                    sub -> close(source, sub))
                            .onErrorResume(
                                    failure -> {
                                        delivery.error();
                                        return Flux.just(error(failure))
                                                .timeout(Duration.ofSeconds(5), Flux.empty());
                                    })
                            .doFinally(
                                    signal -> {
                                        try {
                                            release(subscription.caller().clientId());
                                        } finally {
                                            delivery.finish(signal);
                                        }
                                    });
                });
    }

    /**
     * One span per subscription. These counters stop at publisher handoff, never at socket receipt
     * or business ACK.
     */
    private final class DeliveryTrace {
        private final TaskTelemetry.Observation observation;
        private final long started = System.nanoTime(), highWater;
        private final AtomicLong count = new AtomicLong(),
                replayed = new AtomicLong(),
                first = new AtomicLong(),
                last = new AtomicLong(),
                firstMillis = new AtomicLong();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final AtomicReference<String> reason = new AtomicReference<>("completed");

        DeliveryTrace(ApiTaskEvents.Subscription subscription, String transport) {
            highWater = subscription.highWaterAtOpen();
            TaskTelemetry.Observation created = null;
            try {
                if (telemetry != null)
                    created =
                            telemetry.start(
                                    "agent.api.events",
                                    subscription.trace() == null
                                            ? new TaskTelemetry.Link("", Map.of(), 0, 0)
                                            : subscription.trace());
            } catch (RuntimeException ignored) {
            }
            observation = created;
            tag("delivery_boundary", "publisher");
            tag("delivery.transport", transport);
            tag("events.cursor.start", Long.toString(subscription.cursor()));
            tag("events.high_water.start", Long.toString(highWater));
            tag("events.consumer_mode", Boolean.toString(subscription.consumerId() != null));
        }

        void event(ServerSentEvent<Map<String, Object>> frame) {
            if (frame.id() == null)
                return; // Heartbeats, transport errors and snapshots have no durable sequence.
            try {
                long sequence =
                        Long.parseLong(frame.id().substring(frame.id().lastIndexOf(':') + 1));
                if (first.compareAndSet(0, sequence))
                    firstMillis.set(
                            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                    Math.max(0, System.nanoTime() - started)));
                last.set(sequence);
                count.incrementAndGet();
                if (sequence <= highWater) replayed.incrementAndGet();
            } catch (RuntimeException ignored) {
            }
        }

        void error() {
            reason.set("error");
            try {
                if (observation != null)
                    observation.error(new IllegalStateException("EVENT_DELIVERY_FAILED"));
            } catch (RuntimeException ignored) {
            }
        }

        void tag(String name, String value) {
            try {
                if (observation != null) observation.tag(name, value);
            } catch (RuntimeException ignored) {
            }
        }

        void finish(SignalType signal) {
            if (!ended.compareAndSet(false, true)) return;
            if (signal == SignalType.CANCEL) {
                reason.set("cancelled");
                try {
                    if (observation != null) observation.cancelled();
                } catch (RuntimeException ignored) {
                }
            }
            tag("events.count", Long.toString(count.get()));
            tag("events.replayed", Long.toString(replayed.get()));
            if (first.get() > 0) {
                tag("events.sequence.first", Long.toString(first.get()));
                tag("events.sequence.last", Long.toString(last.get()));
                tag("events.first_event_ms", Long.toString(firstMillis.get()));
            }
            tag("events.close_reason", reason.get());
            try {
                if (observation != null) observation.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private Mono<Void> close(TaskEventSource source, ApiTaskEvents.Subscription subscription) {
        return database.call(
                        () -> {
                            source.close(subscription);
                            return true;
                        })
                .retryWhen(
                        Retry.fixedDelay(2, Duration.ofMillis(50))
                                .filter(DatabaseTasks.Rejected.class::isInstance))
                .onErrorResume(failure -> Mono.empty())
                .then();
    }
}
