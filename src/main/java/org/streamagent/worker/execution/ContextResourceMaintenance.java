package org.streamagent.worker.execution;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ContextResourceRetention;

/**
 * Worker-only bounded retention. Counters contain no application, tenant or resource identifiers.
 */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ContextResourceMaintenance {
    private final ContextResourceRetention retention;
    private final Counter scanned, eligible, purged, purgedBytes, skipped, failed;

    public ContextResourceMaintenance(ContextResourceRetention retention, MeterRegistry meters) {
        this.retention = retention;
        String mode = retention.dryRun() ? "dry_run" : "apply";
        scanned = meters.counter("agent.api.context.cleanup.scanned", "mode", mode);
        eligible = meters.counter("agent.api.context.cleanup.eligible", "mode", mode);
        purged = meters.counter("agent.api.context.cleanup.purged", "mode", mode);
        purgedBytes = meters.counter("agent.api.context.cleanup.purged.bytes", "mode", mode);
        skipped = meters.counter("agent.api.context.cleanup.skipped", "mode", mode);
        failed = meters.counter("agent.api.context.cleanup.failed", "mode", mode);
    }

    @Scheduled(fixedDelayString = "${agent.api.context.cleanup-delay-ms:60000}")
    public void cleanup() {
        if (!retention.enabled()) return;
        final ContextResourceRetention.Result result;
        try {
            result = retention.cleanup();
        } catch (RuntimeException unavailable) {
            // The next bounded scan retries. Do not log SQL values or resource contents.
            failed.increment();
            return;
        }
        scanned.increment(result.scanned());
        eligible.increment(result.eligible());
        purged.increment(result.purged());
        purgedBytes.increment(result.purgedBytes());
        skipped.increment(result.skipped());
        failed.increment(result.failed());
    }
}
