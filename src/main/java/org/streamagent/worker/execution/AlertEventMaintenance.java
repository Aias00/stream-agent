package org.streamagent.worker.execution;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AlertEvents;

/** Uses the worker's scheduled maintenance mechanism, independently of the public API switch. */
@Component
@EnabledRole("worker")
public final class AlertEventMaintenance {
    private final AlertEvents events;

    public AlertEventMaintenance(AlertEvents events) {
        this.events = events;
    }

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean preserveImportedHistory;

    @Scheduled(fixedDelayString = "${agent.alerts.cleanup-delay-ms:60000}")
    public void cleanup() {
        if(preserveImportedHistory)return;
        events.cleanup();
    }
}
