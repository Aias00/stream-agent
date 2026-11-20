package org.streamagent.worker.execution;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ApiTaskEvents;

/** Bounded public-journal retention; execution and native audit history are untouched. */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApiEventMaintenance {
    private final ApiTaskEvents events;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.access.ExecutionTaskEvents executionEvents;

    public ApiEventMaintenance(ApiTaskEvents events) {
        this.events = events;
    }

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean preserveImportedHistory;

    @Scheduled(fixedDelayString = "${agent.api.events.cleanup-delay-ms:60000}")
    public void cleanup() {
        if(preserveImportedHistory)return;
        events.cleanup();
        if (executionEvents != null) executionEvents.cleanup();
    }
}
