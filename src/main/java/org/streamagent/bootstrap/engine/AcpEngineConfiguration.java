package org.streamagent.bootstrap.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.accounting.CostPolicy;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionEngine;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ModelUsageRetries;
import org.streamagent.worker.engine.AcpContainerEngine;
import org.streamagent.worker.engine.AcpEngineProfile;
import org.streamagent.worker.engine.EngineHostPool;
import org.streamagent.worker.engine.EngineHostPoolSettings;
import org.streamagent.worker.engine.PooledAcpEngine;
import org.streamagent.worker.engine.ProxyModelAccounting;
import org.streamagent.worker.engine.RunModelProxy;
import org.streamagent.worker.model.ModelCapacity;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * Opt-in Spring wiring for the generic {@link AcpContainerEngine} powered by {@code Aias00/acpx}.
 *
 * <p>Requires explicit version-pinned allowlist admission in {@code
 * agent.execution.engines.allowed} and keeps existing {@link PiEngineConfiguration} unaffected when
 * disabled.
 */
@Configuration(proxyBeanMethods = false)
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.execution.acp.enabled", havingValue = "true")
@EnableConfigurationProperties(AcpEngineProperties.class)
public class AcpEngineConfiguration {
    private final AcpEngineProperties settings;
    private final AcpEngineProfile profile;

    public AcpEngineConfiguration(AcpEngineProperties settings, Environment environment) {
        this.settings = settings;
        settings.validate(
                environment.getProperty("agent.execution.host-pool.enabled", Boolean.class, false));
        var baseProfile = AcpEngineProfile.builtin(settings.getProfile());
        var resolved =
                settings.getVersion() != null && !settings.getVersion().isBlank()
                        ? baseProfile.withVersion(settings.getVersion().trim())
                        : baseProfile;
        this.profile = resolved.withPoolRevision(settings.getPoolRevision());

        if (environment.getProperty("agent.execution.host-pool.enabled", Boolean.class, false))
            EngineHostPoolSettings.configured(environment).requireSupported(profile);

        if (!environment.getProperty("agent.execution.engines.enabled", Boolean.class, false)
                || !Arrays.stream(
                                environment
                                        .getProperty("agent.execution.engines.allowed", "")
                                        .split(","))
                        .map(String::trim)
                        .toList()
                        .contains(profile.key())) {
            throw new IllegalArgumentException(
                    "ACP engine requires version-pinned allowlist entry: " + profile.key());
        }
    }

    @Bean(destroyMethod = "close")
    RunModelProxy acpModelProxy(
            ObjectMapper json,
            JdbcTemplate db,
            DurableStore store,
            ModelCapacity capacity,
            TokenBudgetPolicy tokens,
            ModelUsageRetries retries,
            CostPolicy costs,
            EngineToolPolicy toolPolicy) {
        return new RunModelProxy(
                json,
                new ProxyModelAccounting(db, store, capacity, tokens, retries, costs),
                toolPolicy);
    }

    @Bean
    ExecutionEngine acpExecutionEngine(
            @Qualifier("acpModelProxy") RunModelProxy acpModelProxy,
            ModelSettings models,
            ObjectMapper json,
            Environment environment,
            EngineToolPolicy toolPolicy,
            org.springframework.beans.factory.ObjectProvider<EngineHostPool> pool) {
        boolean pooled =
                environment.getProperty("agent.execution.host-pool.enabled", Boolean.class, false);
        boolean localGateway =
                environment.getProperty("agent.local-execution.enabled", Boolean.class, false)
                        && environment.getProperty(
                                "agent.local-execution.recovery.model-gateway",
                                Boolean.class,
                                false);
        if (pooled)
            return new PooledAcpEngine(
                    profile,
                    java.util.Objects.requireNonNull(
                            pool.getIfAvailable(), "engine host pool unavailable"),
                    Path.of(settings.getWorkingRoot()),
                    json,
                    acpModelProxy,
                    models,
                    localGateway,
                    toolPolicy,
                    settings.isToolsEnabled(),
                    Duration.ofMillis(settings.getStartupTimeoutMs()));
        AcpContainerEngine.BridgeTransport transport =
                settings.getSocketPath() != null && !settings.getSocketPath().isBlank()
                        ? AcpContainerEngine.BridgeTransport.unixSocket(
                                Path.of(settings.getSocketPath()))
                        : AcpContainerEngine.BridgeTransport.localNodeBridge(
                                Path.of(settings.getNode()),
                                Path.of(settings.getBridgeScript()),
                                settings.getRuntimeModule() != null
                                                && !settings.getRuntimeModule().isBlank()
                                        ? Path.of(settings.getRuntimeModule())
                                        : null,
                                List.of());
        return AcpContainerEngine.withModelSettings(
                profile,
                transport,
                Path.of(settings.getWorkingRoot()),
                json,
                acpModelProxy,
                models,
                localGateway,
                toolPolicy,
                settings.isToolsEnabled(),
                Duration.ofMillis(settings.getStartupTimeoutMs()));
    }
}
