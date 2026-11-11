package org.streamagent.gateway.security;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.output.*;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Shared DB read admission + coalesced SQL-journal wakeups, bounded by downstream demand. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public final class ConversationChannelStreams {
    private final ConversationChannels channels;
    private final DatabaseTasks database;
    private final OutputReadAdmission reads;
    private final ObjectProvider<ApiEventNotifications> notifications;
    private final int maxStreams, maxAccount;
    private int active;
    private final Map<String, Integer> accounts = new HashMap<>();

    public ConversationChannelStreams(
            ConversationChannels channels,
            DatabaseTasks database,
            OutputReadAdmission reads,
            ObjectProvider<ApiEventNotifications> notifications,
            @Value("${agent.account.channels.max-streams:128}") int maxStreams,
            @Value("${agent.account.channels.max-account-streams:16}") int maxAccount) {
        if (maxStreams < 1 || maxStreams > 10000 || maxAccount < 1 || maxAccount > maxStreams)
            throw new IllegalArgumentException("invalid native stream limits");
        this.channels = channels;
        this.database = database;
        this.reads = reads;
        this.notifications = notifications;
        this.maxStreams = maxStreams;
        this.maxAccount = maxAccount;
    }

    private synchronized boolean acquire(String key) {
        if (active >= maxStreams || accounts.getOrDefault(key, 0) >= maxAccount) return false;
        active++;
        accounts.merge(key, 1, Integer::sum);
        return true;
    }

    private synchronized void release(String key) {
        active--;
        int left = accounts.getOrDefault(key, 1) - 1;
        if (left == 0) accounts.remove(key);
        else accounts.put(key, left);
    }

    private static ServerSentEvent<Map<String, Object>> event(Map<String, Object> data) {
        var builder =
                ServerSentEvent.<Map<String, Object>>builder(data)
                        .event((String) data.getOrDefault("type", "event"));
        if (data.get("server_seq") instanceof Number seq && seq.longValue() > 0)
            builder.id(String.valueOf(seq.longValue()));
        return builder.build();
    }

    public Flux<ServerSentEvent<Map<String, Object>>> stream(
            ConversationChannels.Subscription sub, long cursor) {
        return Flux.defer(
                () -> {
                    String key = SessionSecurity.accountKey(sub.caller());
                    if (!acquire(key))
                        return Flux.just(
                                event(
                                        Map.of(
                                                "type",
                                                "channel.error",
                                                "code",
                                                "CHANNEL_LIMITED",
                                                "retryable",
                                                true)));
                    ApiEventNotifications.Watch watch = null;
                    var hints = notifications.getIfAvailable();
                    if (hints != null)
                        try {
                            watch = hints.watch(sub.session());
                        } catch (IllegalStateException full) {
                            /* SQL fallback is authoritative. */
                        }
                    var wake = watch;
                    var after = new AtomicLong(cursor);
                    var heartbeat = new AtomicLong(System.nanoTime());
                    Flux<ServerSentEvent<Map<String, Object>>> pages =
                            Flux.defer(
                                            () -> {
                                                long observed = wake == null ? 0 : wake.version();
                                                return database.call(
                                                                () ->
                                                                        reads.read(
                                                                                () ->
                                                                                        channels
                                                                                                .read(
                                                                                                        sub,
                                                                                                        after
                                                                                                                .get(),
                                                                                                        32)))
                                                        .flatMapMany(
                                                                page -> {
                                                                    after.set(
                                                                            ((Number)
                                                                                            page
                                                                                                    .get(
                                                                                                            "cursor"))
                                                                                    .longValue());
                                                                    var frames =
                                                                            new ArrayList<
                                                                                    ServerSentEvent<
                                                                                            Map<
                                                                                                    String,
                                                                                                    Object>>>();
                                                                    for (Object row :
                                                                            (List<?>)
                                                                                    page.get(
                                                                                            "events")) {
                                                                        @SuppressWarnings(
                                                                                "unchecked")
                                                                        var data =
                                                                                (Map<
                                                                                                String,
                                                                                                Object>)
                                                                                        row;
                                                                        frames.add(event(data));
                                                                    }
                                                                    if (frames.isEmpty()
                                                                            && System.nanoTime()
                                                                                            - heartbeat
                                                                                                    .get()
                                                                                    > Duration
                                                                                            .ofSeconds(
                                                                                                    15)
                                                                                            .toNanos()) {
                                                                        frames.add(
                                                                                ServerSentEvent
                                                                                        .<Map<
                                                                                                        String,
                                                                                                        Object>>
                                                                                                builder()
                                                                                        .comment(
                                                                                                "heartbeat")
                                                                                        .build());
                                                                        heartbeat.set(
                                                                                System.nanoTime());
                                                                    }
                                                                    Mono<?> delay =
                                                                            Boolean.TRUE.equals(
                                                                                            page
                                                                                                    .get(
                                                                                                            "has_more"))
                                                                                    ? Mono.empty()
                                                                                    : wake == null
                                                                                            ? Mono
                                                                                                    .delay(
                                                                                                            Duration
                                                                                                                    .ofMillis(
                                                                                                                            250))
                                                                                            : wake
                                                                                                    .awaitChange(
                                                                                                            observed,
                                                                                                            Duration
                                                                                                                    .ofMillis(
                                                                                                                            1000));
                                                                    return Flux.fromIterable(frames)
                                                                            .concatWith(
                                                                                    delay.thenMany(
                                                                                            Flux
                                                                                                    .empty()));
                                                                })
                                                        .onErrorResume(
                                                                OutputReadAdmission.Deferred.class,
                                                                deferred ->
                                                                        Mono.delay(
                                                                                        Duration
                                                                                                .ofMillis(
                                                                                                        deferred
                                                                                                                .retryMs()))
                                                                                .thenMany(
                                                                                        Flux
                                                                                                .empty()));
                                            })
                                    .repeat();
                    return Flux.concat(
                                    Flux.just(
                                            ServerSentEvent.<Map<String, Object>>builder()
                                                    .comment("connected")
                                                    .build()),
                                    pages)
                            .take(Duration.ofSeconds(300))
                            .onErrorResume(
                                    failure ->
                                            Flux.just(
                                                    event(
                                                            Map.of(
                                                                    "type",
                                                                    "channel.error",
                                                                    "code",
                                                                    failure
                                                                                    instanceof
                                                                                    org.streamagent
                                                                                            .infrastructure
                                                                                            .persistence
                                                                                            .DurableStore
                                                                                            .ProtocolException
                                                                            ? "CHANNEL_AUTHORIZATION_CHANGED"
                                                                            : "CHANNEL_UNAVAILABLE",
                                                                    "retryable",
                                                                    !(failure
                                                                            instanceof
                                                                            org.streamagent
                                                                                    .infrastructure
                                                                                    .persistence
                                                                                    .DurableStore
                                                                                    .ProtocolException)))))
                            .doFinally(
                                    signal -> {
                                        if (wake != null) wake.close();
                                        release(key);
                                    });
                });
    }
}
