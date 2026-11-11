package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

@ConfigurationProperties("agent.output.active")
public record ActiveProjectionSettings(@DefaultValue("10") int repairEvery) {
    public ActiveProjectionSettings() {
        this(10);
    }

    @ConstructorBinding
    public ActiveProjectionSettings {
        if (repairEvery < 1 || repairEvery > 1000)
            throw new IllegalArgumentException("invalid output repair cadence");
    }
}
