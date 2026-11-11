package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

@ConfigurationProperties("agent.output.projection-rate")
public record ProjectionRateSettings(
        @DefaultValue("2000") int eventsPerSecond, @DefaultValue("256") int burst) {
    public ProjectionRateSettings() {
        this(2000, 256);
    }

    @ConstructorBinding
    public ProjectionRateSettings {
        if (eventsPerSecond < 1 || eventsPerSecond > 1000000 || burst < 1 || burst > 100000)
            throw new IllegalArgumentException("invalid output projection rate");
    }
}
