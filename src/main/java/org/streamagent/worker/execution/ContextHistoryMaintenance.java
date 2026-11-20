package org.streamagent.worker.execution;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ContextHistoryRetention;

@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ContextHistoryMaintenance {
    private final ContextHistoryRetention retention;
    private final MeterRegistry meters;

    public ContextHistoryMaintenance(ContextHistoryRetention retention, MeterRegistry meters) {
        this.retention = retention;
        this.meters = meters;
    }

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean preserveImportedHistory;

    @Scheduled(fixedDelayString = "${agent.api.context.cleanup-delay-ms:60000}")
    public void cleanup() {
        if(preserveImportedHistory)return;
        try {
            var result = retention.cleanup();
            meters.counter("agent.api.context.history.deleted").increment(result.deleted());
            meters.counter("agent.api.context.history.blocked").increment(result.blocked());
            meters.counter("agent.api.context.history.failed").increment(result.failed());
        } catch (RuntimeException failure) {
            meters.counter("agent.api.context.history.failed").increment();
        }
    }
}
