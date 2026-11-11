package org.streamagent.runtime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Application delivery limits; isReady and application ACKs do not prove socket delivery. */
@ConfigurationProperties("agent.grpc.flow-control")
public record GrpcFlowControlSettings(
        @DefaultValue("30000") long writeStallMs, @DefaultValue("4194304") int maxUnackedBytes) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public GrpcFlowControlSettings {
        if (writeStallMs < 100
                || writeStallMs > 300000
                || maxUnackedBytes < 16384
                || maxUnackedBytes > 67108864)
            throw new IllegalArgumentException("invalid agent.grpc.flow-control limits");
    }

    public GrpcFlowControlSettings() {
        this(30000, 4194304);
    }
}
