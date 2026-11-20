package org.streamagent.worker.execution;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.persistence.DurableStore;

/** Worker maintenance for explicitly abandoned outbox deliveries, bounded to 1000 per run. */
@Component
@EnabledRole("worker")
public final class OutboxMaintenance {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxMaintenance.class);
    private final DurableStore store;
    private final Counter discarded;

    public OutboxMaintenance(DurableStore store, MeterRegistry meters) {
        this.store = store;
        discarded = meters.counter("agent.outbox.discarded");
        Gauge.builder("agent.outbox.enabled", store, s -> s.outboxEnabled() ? 1 : 0)
                .register(meters);
    }

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean preserveImportedHistory;

    @Scheduled(fixedDelay = 60000)
    public void cleanup() {
        if(preserveImportedHistory)return;
        int count = store.discardUnpublishedOutbox();
        if (count > 0) {
            discarded.increment(count);
            LOG.info("Discarded {} unpublished outbox rows while outbox is disabled", count);
        }
    }
}
