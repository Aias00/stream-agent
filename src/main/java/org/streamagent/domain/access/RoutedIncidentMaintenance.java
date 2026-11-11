package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

@Component
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
public final class RoutedIncidentMaintenance {
    private final RoutedIncidents incidents;

    public RoutedIncidentMaintenance(RoutedIncidents incidents) {
        this.incidents = incidents;
    }

    @Scheduled(
            initialDelayString = "${agent.routing.incident-initial-delay-ms:60000}",
            fixedDelayString = "${agent.routing.incident-scan-ms:5000}")
    public void scan() {
        incidents.collectFailures();
        incidents.scan();
    }
}
