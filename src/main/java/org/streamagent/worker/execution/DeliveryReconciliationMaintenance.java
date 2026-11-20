package org.streamagent.worker.execution;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.DeliveryReconciliations;

import java.util.UUID;

/**
 * Worker-only bounded read-only delivery reconciliation. Counters contain no tenant or payload
 * identifiers.
 */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class DeliveryReconciliationMaintenance {
    private final DeliveryReconciliations reconciliations;
    private final String workerId;
    private final Counter scanned, reconciled, deferred, held, exhausted, failed;

    public DeliveryReconciliationMaintenance(
            DeliveryReconciliations reconciliations,
            MeterRegistry meters,
            @Value("${agent.worker.id:}") String workerId) {
        this.reconciliations = reconciliations;
        this.workerId =
                workerId == null || workerId.isBlank() ? UUID.randomUUID().toString() : workerId;
        if (!this.workerId.matches("[A-Za-z0-9_-]{1,36}"))
            throw new IllegalArgumentException("invalid agent.worker.id");
        scanned = meters.counter("agent.delivery.reconciliation.scanned");
        reconciled = meters.counter("agent.delivery.reconciliation.reconciled");
        deferred = meters.counter("agent.delivery.reconciliation.deferred");
        held = meters.counter("agent.delivery.reconciliation.held");
        exhausted = meters.counter("agent.delivery.reconciliation.exhausted");
        failed = meters.counter("agent.delivery.reconciliation.failed");
    }

    @Scheduled(fixedDelayString = "${agent.delivery.reconciliation.delay-ms:30000}")
    public void sweep() {
        if (!reconciliations.enabled()) return;
        final DeliveryReconciliations.Result result;
        try {
            result = reconciliations.sweep(workerId);
        } catch (RuntimeException unavailable) {
            failed.increment();
            return;
        }
        scanned.increment(result.scanned());
        reconciled.increment(result.reconciled());
        deferred.increment(result.deferred());
        held.increment(result.held());
        exhausted.increment(result.exhausted());
        failed.increment(result.failed());
    }
}
