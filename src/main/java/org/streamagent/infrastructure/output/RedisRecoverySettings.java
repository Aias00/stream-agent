package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

@ConfigurationProperties("agent.redis.recovery")
public record RedisRecoverySettings(
        @DefaultValue("100") long reconnectMinMs, @DefaultValue("1000") long reconnectMaxMs) {
    public RedisRecoverySettings() {
        this(100, 1000);
    }

    @ConstructorBinding
    public RedisRecoverySettings {
        if (reconnectMinMs < 25
                || reconnectMinMs > 10000
                || reconnectMaxMs < reconnectMinMs
                || reconnectMaxMs > 60000)
            throw new IllegalArgumentException("invalid Redis reconnect bounds");
    }
}
