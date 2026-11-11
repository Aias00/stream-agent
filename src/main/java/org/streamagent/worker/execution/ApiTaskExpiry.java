package org.streamagent.worker.execution;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ApiTasks;

@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiTaskExpiry {
    private final ApiTasks tasks;

    public ApiTaskExpiry(ApiTasks tasks) {
        this.tasks = tasks;
    }

    @Scheduled(fixedDelay = 1000)
    public void expire() {
        tasks.expire();
    }
}
