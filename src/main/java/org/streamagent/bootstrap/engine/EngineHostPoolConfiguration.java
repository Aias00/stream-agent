package org.streamagent.bootstrap.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore;
import org.streamagent.worker.engine.AcpEngineProfile;
import org.streamagent.worker.engine.EngineHostPool;
import org.streamagent.worker.engine.EngineHostPoolDockerRuntime;
import org.streamagent.worker.engine.EngineHostPoolSettings;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;

/** No bean, filesystem, database, daemon or process activity with the default disabled switch. */
@Configuration(proxyBeanMethods = false)
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.execution.host-pool.enabled", havingValue = "true")
public class EngineHostPoolConfiguration {
    private final EngineHostPoolSettings settings;

    public EngineHostPoolConfiguration(Environment environment) {
        settings = EngineHostPoolSettings.configured(environment);
        if (!environment.getProperty("agent.execution.acp.enabled", Boolean.class, false)
                || !environment.getProperty("agent.execution.engines.enabled", Boolean.class, false)
                || !Arrays.stream(
                                environment
                                        .getProperty("agent.execution.engines.allowed", "")
                                        .split(","))
                        .map(String::trim)
                        .toList()
                        .contains("pi@1.5.2"))
            throw new IllegalArgumentException(
                    "host pool requires explicit ACP and pi@1.5.2 allowlist opt-in");
        if (environment.getProperty("agent.execution.pi.enabled", Boolean.class, false)
                || environment.getProperty("agent.execution.pi.pool.enabled", Boolean.class, false))
            throw new IllegalArgumentException(
                    "host pool cannot be combined with the legacy Pi engine/pool");
        var profile =
                AcpEngineProfile.builtin(
                        environment.getProperty("agent.execution.acp.profile", "pi"));
        String version = environment.getProperty("agent.execution.acp.version", "").trim();
        settings.requireSupported(version.isEmpty() ? profile : profile.withVersion(version));
        if (!environment.getProperty("agent.execution.acp.socket-path", "").isBlank())
            throw new IllegalArgumentException(
                    "host pool owns private per-run channels; external ACP sockets cannot be"
                            + " combined");
    }

    @Bean(destroyMethod = "close")
    EngineHostPool engineHostPool(JdbcTemplate db, DurableStore store, ObjectMapper json)
            throws IOException {
        var runtime = new EngineHostPoolDockerRuntime(settings, json);
        var c =
                new EngineHostPoolStore.Configuration(
                        settings.poolId(),
                        runtime.fingerprint(),
                        runtime.daemon(),
                        UUID.randomUUID().toString(),
                        settings.maxHosts(),
                        settings.maxSlots(),
                        settings.leaseMs(),
                        settings.idleMs(),
                        settings.maxAgeMs(),
                        settings.maxTasks());
        var ledger = new EngineHostPoolStore(db, store, json, c);
        return new EngineHostPool(settings, ledger, store, json, runtime);
    }
}
