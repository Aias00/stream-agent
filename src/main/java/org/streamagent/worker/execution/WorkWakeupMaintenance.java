package org.streamagent.worker.execution;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.WorkWakeups;

@Component
@EnabledRole("worker")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.work-items-enabled"},
        havingValue = "true")
public final class WorkWakeupMaintenance {
    private final WorkWakeups wakeups;
    private final MeterRegistry meters;

    public WorkWakeupMaintenance(WorkWakeups wakeups, MeterRegistry meters) {
        this.wakeups = wakeups;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${agent.api.work-wakeup-scan-ms:1000}")
    public void scan() {
        try {
            var result = wakeups.sweep();
            meters.counter("agent.work.wakeup", "outcome", "fired").increment(result.fired());
            meters.counter("agent.work.wakeup", "outcome", "blocked").increment(result.blocked());
            meters.counter("agent.work.wakeup", "outcome", "failed").increment(result.failed());
        } catch (RuntimeException failure) {
            meters.counter("agent.work.wakeup", "outcome", "failed").increment();
        }
    }
}
