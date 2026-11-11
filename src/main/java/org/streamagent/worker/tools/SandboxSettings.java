package org.streamagent.worker.tools;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.sandbox")
public record SandboxSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("docker") String dockerBinary,
        @DefaultValue("python:3.12-alpine") String image,
        @DefaultValue("") String runtime,
        @DefaultValue("3000") long timeoutMs,
        @DefaultValue("8192") int maxOutputBytes,
        @DefaultValue("2") int maxConcurrent) {
    public SandboxSettings {
        if (!image.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]{1,200}")
                || !runtime.matches("[A-Za-z0-9_.-]{0,64}")
                || timeoutMs < 100
                || timeoutMs > 10000
                || maxOutputBytes < 256
                || maxOutputBytes > 65536
                || maxConcurrent < 1
                || maxConcurrent > 8)
            throw new IllegalArgumentException("invalid sandbox configuration");
    }
}
