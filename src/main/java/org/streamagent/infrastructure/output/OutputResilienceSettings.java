package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

@ConfigurationProperties("agent.output.resilience")
public record OutputResilienceSettings(
        @DefaultValue("3") int cacheFailureThreshold,
        @DefaultValue("16") int cacheMaxConcurrent,
        @DefaultValue("1000") long cacheOpenMs,
        @DefaultValue("30000") long cacheMaxOpenMs,
        @DefaultValue("8") int fallbackMaxConcurrent,
        @DefaultValue("500") int fallbackReadsPerSecond,
        @DefaultValue("64") int fallbackBurst,
        @DefaultValue("100") long retryDelayMs) {
    public OutputResilienceSettings() {
        this(3, 16, 1000, 30000, 8, 500, 64, 100);
    }

    @ConstructorBinding
    public OutputResilienceSettings {
        if (cacheFailureThreshold < 1
                || cacheFailureThreshold > 100
                || cacheMaxConcurrent < 1
                || cacheMaxConcurrent > 256
                || cacheOpenMs < 100
                || cacheOpenMs > 60000
                || cacheMaxOpenMs < cacheOpenMs
                || cacheMaxOpenMs > 300000
                || fallbackMaxConcurrent < 1
                || fallbackMaxConcurrent > 256
                || fallbackReadsPerSecond < 1
                || fallbackReadsPerSecond > 100000
                || fallbackBurst < 1
                || fallbackBurst > 10000
                || retryDelayMs < 25
                || retryDelayMs > 5000)
            throw new IllegalArgumentException("invalid output resilience limits");
    }
}
