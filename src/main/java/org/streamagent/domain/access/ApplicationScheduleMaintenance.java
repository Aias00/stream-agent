package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

/** Worker recovery continues even when the advisory timing wheel is disabled. */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationScheduleMaintenance {
    private final ApplicationSchedules schedules;

    public ApplicationScheduleMaintenance(ApplicationSchedules schedules) {
        this.schedules = schedules;
    }

    @Scheduled(fixedDelayString = "${agent.schedules.sweep-ms:5000}")
    public void sweep() {
        schedules.sweepExpired(256);
    }
}
