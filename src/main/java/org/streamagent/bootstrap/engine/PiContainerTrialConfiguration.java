package org.streamagent.bootstrap.engine;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.engine.EngineContainerIdentity;
import org.streamagent.worker.engine.EngineContainerLifecycle;

/** Offline container lifecycle trials only; this does not register a model execution backend. */
@Configuration(proxyBeanMethods = false)
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.execution.pi.container-trials-enabled", havingValue = "true")
public class PiContainerTrialConfiguration {
    private final Environment environment;

    public PiContainerTrialConfiguration(Environment environment) {
        this.environment = environment;
        if (!environment.getProperty(
                "agent.execution.pi.local-trials-enabled", Boolean.class, false))
            throw new IllegalArgumentException("Pi containers require explicit local trial opt-in");
        long delay =
                environment.getProperty(
                        "agent.execution.pi.container-recovery-delay-ms", Long.class, 2000L);
        if (delay < 100 || delay > 60000)
            throw new IllegalArgumentException("invalid engine recovery delay");
    }

    @Bean(destroyMethod = "close")
    EngineContainerLifecycle piContainerLifecycle(DurableStore store, SandboxExecutions journal)
            throws Exception {
        var lifecycle =
                new EngineContainerLifecycle(
                        environment.getProperty("agent.execution.pi.docker-binary", "docker"),
                        environment.getRequiredProperty("agent.execution.pi.container-image"),
                        store,
                        journal,
                        EngineContainerIdentity.configured(environment));
        String workingRoot = environment.getProperty("agent.execution.pi.working-root", "");
        if (!workingRoot.isBlank())
            lifecycle.withDiagnosticsRoot(java.nio.file.Path.of(workingRoot));
        return lifecycle;
    }
}
