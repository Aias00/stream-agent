package org.streamagent.infrastructure.transport;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;

@ConfigurationProperties("agent.transport")
public record TransportSettings(
        @DefaultValue("256") int maxConnections,
        @DefaultValue("128") int queueEvents,
        @DefaultValue("4194304") int queueBytes,
        @DefaultValue("32768") int maxFrameBytes,
        @DefaultValue("20") int commandsPerSecond,
        @DefaultValue("40") int commandBurst,
        @DefaultValue("15000") long heartbeatIntervalMs,
        @DefaultValue("45000") long heartbeatTimeoutMs,
        @DefaultValue("10000") long connectTimeoutMs,
        @DefaultValue("30000") long ackTimeoutMs,
        @DefaultValue("2000") long readyTimeoutMs,
        @DefaultValue("30000") long grpcKeepaliveMs,
        @DefaultValue("10000") long grpcKeepaliveTimeoutMs) {
    public TransportSettings {
        if (maxConnections < 1
                || queueEvents < 1
                || queueBytes < 1024
                || maxFrameBytes < 1024
                || maxFrameBytes > 65536
                || commandsPerSecond < 1
                || commandBurst < 1
                || heartbeatIntervalMs < 100
                || heartbeatTimeoutMs < heartbeatIntervalMs * 2
                || connectTimeoutMs < 100
                || ackTimeoutMs < 100
                || readyTimeoutMs < 100
                || grpcKeepaliveMs < 10000
                || grpcKeepaliveTimeoutMs < 1000)
            throw new IllegalArgumentException("Invalid agent.transport limits or timeouts");
    }

    public Map<String, Object> clientConfig() {
        return Map.of(
                "heartbeat_interval_ms",
                heartbeatIntervalMs,
                "heartbeat_timeout_ms",
                heartbeatTimeoutMs,
                "connect_timeout_ms",
                connectTimeoutMs,
                "max_frame_bytes",
                maxFrameBytes,
                "queue_events",
                queueEvents,
                "queue_bytes",
                queueBytes);
    }
}
