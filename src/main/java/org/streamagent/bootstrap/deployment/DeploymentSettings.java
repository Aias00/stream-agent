package org.streamagent.bootstrap.deployment;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Set;

@ConfigurationProperties("agent.deployment")
public record DeploymentSettings(@DefaultValue("all") String role) {
    public DeploymentSettings {
        if (!Set.of("all", "gateway", "runtime", "worker", "runtime-worker").contains(role))
            throw new IllegalArgumentException(
                    "agent.deployment.role must be all, gateway, runtime, worker or runtime-worker");
    }

    public boolean enabled(String component) {
        return role.equals("all") || role.equals(component)
                || role.equals("runtime-worker") && Set.of("runtime", "worker").contains(component);
    }
}
