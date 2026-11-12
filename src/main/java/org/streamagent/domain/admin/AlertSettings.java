package org.streamagent.domain.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AlertSettings(
        @Value("${agent.alerts.webhook-token-file:}") String webhookTokenFile,
        @Value("${agent.alerts.allow-non-loopback:false}") boolean allowNonLoopback,
        @Value("${agent.alerts.max-body-bytes:262144}") int maxBodyBytes,
        @Value("${agent.alerts.max-alerts:100}") int maxAlerts,
        @Value("${agent.alerts.retention-days:30}") int retentionDays,
        @Value("${agent.alerts.cleanup-batch-size:256}") int cleanupBatchSize) {
    public AlertSettings {
        if (maxBodyBytes < 1024
                || maxBodyBytes > 262144
                || maxAlerts < 1
                || maxAlerts > 100
                || retentionDays < 1
                || retentionDays > 365
                || cleanupBatchSize < 1
                || cleanupBatchSize > 1000)
            throw new IllegalArgumentException("invalid alert limits");
    }
}
