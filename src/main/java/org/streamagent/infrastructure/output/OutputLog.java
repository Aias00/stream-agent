package org.streamagent.infrastructure.output;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.List;

@Component
public class OutputLog {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OutputLog.class);
    private final DurableStore store;
    private final RedisOutputCache cache;
    private final long retention;
    private boolean projector = true;
    private final int sessionBatch, eventBatch;
    private final Object projectionLock = new Object(), cleanupLock = new Object();
    private final OutputMaintenance maintenance;
    private final OutputReadAdmission reads;
    private final ProjectionRate rate;
    private final ActiveProjection active;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisOutputNotifications notifications;

    private static final String CLEANUP_SCOPE = "0".repeat(64);

    @org.springframework.beans.factory.annotation.Autowired
    public OutputLog(
            DurableStore store,
            RedisOutputCache cache,
            @Value("${agent.output.retention-ms:0}") long retention,
            org.streamagent.bootstrap.deployment.DeploymentSettings deployment,
            @Value("${agent.output.maintenance-session-batch:64}") int sessionBatch,
            @Value("${agent.output.projection-event-batch:128}") int eventBatch,
            OutputMaintenance maintenance,
            OutputReadAdmission reads,
            ProjectionRate rate,
            ActiveProjection active) {
        this(store, cache, retention, sessionBatch, eventBatch, maintenance, reads, rate, active);
        projector = deployment.enabled("worker");
    }

    public OutputLog(
            DurableStore store,
            RedisOutputCache cache,
            long retention,
            OutputMaintenance maintenance,
            ActiveProjection active) {
        this(store, cache, retention, 64, 128, maintenance, active);
    }

    public OutputLog(
            DurableStore store,
            RedisOutputCache cache,
            long retention,
            int sessionBatch,
            int eventBatch,
            OutputMaintenance maintenance,
            ActiveProjection active) {
        this(
                store,
                cache,
                retention,
                sessionBatch,
                eventBatch,
                maintenance,
                new OutputReadAdmission(new OutputResilienceSettings()),
                active);
    }

    public OutputLog(
            DurableStore store,
            RedisOutputCache cache,
            long retention,
            int sessionBatch,
            int eventBatch,
            OutputMaintenance maintenance,
            OutputReadAdmission reads,
            ActiveProjection active) {
        this(
                store,
                cache,
                retention,
                sessionBatch,
                eventBatch,
                maintenance,
                reads,
                new ProjectionRate(new ProjectionRateSettings()),
                active);
    }

    public OutputLog(
            DurableStore store,
            RedisOutputCache cache,
            long retention,
            int sessionBatch,
            int eventBatch,
            OutputMaintenance maintenance,
            OutputReadAdmission reads,
            ProjectionRate rate,
            ActiveProjection active) {
        if (retention < 0
                || sessionBatch < 1
                || sessionBatch > 1024
                || eventBatch < 1
                || eventBatch > 1024)
            throw new IllegalArgumentException("invalid output maintenance limits");
        this.store = store;
        this.cache = cache;
        this.retention = retention;
        this.sessionBatch = sessionBatch;
        this.eventBatch = eventBatch;
        this.maintenance = java.util.Objects.requireNonNull(maintenance);
        this.reads = java.util.Objects.requireNonNull(reads);
        this.rate = java.util.Objects.requireNonNull(rate);
        this.active = java.util.Objects.requireNonNull(active);
    }

    public List<ServerEvent> read(String session, long after, int count) {
        requireDelivery();
        List<ServerEvent> cached = null;
        if (cache.enabled())
            try {
                cached = cache.read(session, after, count);
                if (count > 0 && cached.size() == count) return cached;
            } catch (RuntimeException failure) {
                cacheFailure(failure);
            }
        final var result = cached;
        return reads.read(
                () -> {
                    if (result != null) {
                        long target =
                                Math.min(count, Math.max(0, store.highWater(session) - after));
                        if (result.size() == target) return result;
                    }
                    return store.events(session, after, count);
                });
    }

    /**
     * A fresh database checkpoint already supplied the high-water mark; do not look it up per
     * connection.
     */
    public List<ServerEvent> read(String session, long after, int count, long highWater) {
        requireDelivery();
        int wanted = (int) Math.min(Math.max(0, count), Math.max(0, highWater - after));
        if (wanted == 0) return List.of();
        if (cache.enabled())
            try {
                var result = cache.read(session, after, wanted);
                if (result.size() == wanted) return result;
            } catch (RuntimeException failure) {
                cacheFailure(failure);
            }
        return reads.read(() -> store.events(session, after, wanted));
    }

    public void requireDelivery() {
        if (notifications != null) notifications.requireAvailable();
    }

    public boolean notificationsActive() {
        return notifications != null && notifications.notificationsActive();
    }

    public AutoCloseable subscribe(java.util.function.BiConsumer<String, Long> listener) {
        return notifications == null ? () -> {} : notifications.subscribe(listener);
    }

    private void cacheFailure(RuntimeException failure) {
        LOG.debug("Output cache read failed", failure);
        if (notifications != null && notifications.required()) {
            // Data-read latency must not invalidate process-wide notification health.
            // Independent PING/subscription checks still gate required Redis delivery.
            throw reads.deferred();
        }
    }

    @Scheduled(fixedDelayString = "${agent.output.projection-delay-ms:100}")
    public void project() {
        synchronized (projectionLock) {
            projectBatch();
        }
    }

    private void projectBatch() {
        if (!projector || !cache.enabled() || cache.projectionPaused()) return;
        try (var grant = rate.reserve(eventBatch)) {
            if (grant.remaining() == 0) return;
            String scope = cache.maintenanceScope();
            active.register(scope);
            if (active.repairDue()) maintain(scope, false, grant);
            else projectActive(scope, grant);
        }
    }

    private void projectActive(String scope, ProjectionRate.Grant grant) {
        var lease = active.claim(scope);
        if (lease == null) return;
        long projected = 0;
        boolean failed = false;
        try {
            if (!active.hasBudget(lease)) return;
            projected = cache.last(lease.session());
            for (var event :
                    store.events(
                            lease.session(), projected, Math.min(eventBatch, grant.remaining()))) {
                if (!active.hasBudget(lease)) break;
                grant.attempt();
                cache.put(event);
                projected = event.getServerSeq();
            }
        } catch (RuntimeException ex) {
            failed = true;
            LOG.debug("Active output projection deferred", ex);
        } finally {
            active.finish(lease, projected, failed);
        }
    }

    @Scheduled(fixedDelayString = "${agent.output.cleanup-delay-ms:60000}")
    public void cleanup() {
        synchronized (cleanupLock) {
            if (projector && retention > 0) maintain(CLEANUP_SCOPE, true, null);
        }
    }

    private void maintain(String scope, boolean cleanup, ProjectionRate.Grant grant) {
        var lease = maintenance.claim(scope, cleanup ? "cleanup" : "projection");
        if (lease == null) return;
        String cursor = lease.cursor();
        boolean wrapped = false, failed = false;
        try {
            var sessions = store.sessionPage(lease.shard(), cursor, sessionBatch);
            int processed = 0;
            for (String session : sessions) {
                if (!maintenance.hasBudget(lease) || !cleanup && grant.remaining() == 0) break;
                // A failing Session yields to the next one when this shard is retried.
                cursor = session;
                processed++;
                if (cleanup) store.trim(session, retention);
                else
                    for (var event :
                            store.events(
                                    session,
                                    cache.last(session),
                                    Math.min(eventBatch, grant.remaining()))) {
                        if (!maintenance.hasBudget(lease)) break;
                        grant.attempt();
                        cache.put(event);
                    }
            }
            wrapped = processed == sessions.size() && sessions.size() < sessionBatch;
        } catch (RuntimeException ex) {
            failed = true;
            LOG.debug("Output maintenance deferred", ex);
        } finally {
            maintenance.finish(lease, cursor, wrapped, failed);
        }
    }
}
