package org.streamagent.bootstrap.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.accounting.CostPolicy;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionEngine;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.model.ModelCapacity;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.execution.pi.enabled", havingValue = "true")
@EnableConfigurationProperties(PiEngineProperties.class)
public class PiEngineConfiguration {
    private final PiEngineProperties settings;
    private final Environment environment;

    public PiEngineConfiguration(PiEngineProperties settings, Environment environment) {
        this.settings = settings;
        this.environment = environment;
        if (environment.getProperty("agent.execution.pi.pool.enabled",Boolean.class,false)
            && !environment.getProperty("agent.execution.pi.container-execution-enabled",Boolean.class,false))
            throw new IllegalArgumentException("Pi pool requires managed container execution");
        settings.validate();
        if (!environment.getProperty("agent.execution.engines.enabled", Boolean.class, false)
                || !Arrays.stream(
                                environment
                                        .getProperty("agent.execution.engines.allowed", "")
                                        .split(","))
                        .map(String::trim)
                        .toList()
                        .contains("pi@1.5.2"))
            throw new IllegalArgumentException(
                    "Pi requires the version-pinned execution engine allowlist");
        if (environment.getProperty(
                "agent.execution.pi.container-execution-enabled", Boolean.class, false)) {
            EngineContainerIdentity.configured(environment).requirePlatform();
            long stopMs =
                    environment.getProperty(
                            "agent.execution.engines.stop-stage-ms", Long.class, 500L);
            if (stopMs < 3000 || stopMs > 5000)
                throw new IllegalArgumentException(
                        "Pi container stop stage must allow 3000-5000 ms for daemon cleanup");
            if (!environment.getProperty(
                    "agent.execution.pi.container-trials-enabled", Boolean.class, false))
                throw new IllegalArgumentException(
                        "Pi container execution requires managed container lifecycle");
        }
        verifyVersion(settings);
    }

    static void verifyVersion(PiEngineProperties settings) {
        Process process = null;
        Path home = null;
        Path output = null;
        try {
            Files.createDirectories(Path.of(settings.getWorkingRoot()));
            home = Files.createTempDirectory(Path.of(settings.getWorkingRoot()), "pi-probe-");
            output = home.resolve("version.txt");
            var builder =
                    new ProcessBuilder(settings.getNode(), settings.getCli(), "--version")
                            .directory(home.toFile())
                            .redirectOutput(output.toFile())
                            .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            builder.environment().put("HOME", home.toString());
            builder.environment().put("PI_CODING_AGENT_DIR", home.resolve("agent").toString());
            builder.environment().put("PI_OFFLINE", "1");
            process = builder.start();
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS))
                throw new IllegalArgumentException("Pi version probe timed out");
            if (Files.size(output) > 4096)
                throw new IllegalArgumentException("Pi runtime version output exceeds limit");
            String version;
            try (var stream = Files.newInputStream(output)) {
                byte[] bytes = stream.readNBytes(4097);
                if (bytes.length > 4096)
                    throw new IllegalArgumentException("Pi runtime version output exceeds limit");
                version = new String(bytes, StandardCharsets.UTF_8).strip();
            }
            if (process.exitValue() != 0 || !version.equals("1.5.2"))
                throw new IllegalArgumentException("Pi runtime version must equal 1.5.2");
        } catch (java.io.IOException failure) {
            throw new IllegalArgumentException("Pi runtime probe failed", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Pi runtime probe interrupted");
        } finally {
            if (process != null) {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
                try {
                    process.getInputStream().close();
                    process.getOutputStream().close();
                    process.getErrorStream().close();
                } catch (java.io.IOException ignored) {
                }
            }
            if (home != null)
                try {
                    if (output != null) Files.deleteIfExists(output);
                    Files.deleteIfExists(home);
                } catch (java.io.IOException ignored) {
                }
        }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name="agent.execution.pi.pool.enabled",havingValue="true")
    PiResidentPool piResidentPool(JdbcTemplate db,DurableStore store,ObjectMapper json) throws java.io.IOException {
        return new PiResidentPool(db,store,json,PiPoolSettings.configured(environment),EngineContainerIdentity.configured(environment));
    }

    @Bean(destroyMethod = "close")
    RunModelProxy piModelProxy(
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
    ExecutionEngine piExecutionEngine(
            @Qualifier("piModelProxy") RunModelProxy piModelProxy,
            ModelSettings models,
            ObjectMapper json,
            Environment environment,
            EngineToolPolicy toolPolicy,
            org.springframework.beans.factory.ObjectProvider<EngineContainerLifecycle> containers,
            DurableStore store,
            org.streamagent.domain.tools.SandboxExecutions journal,
            PiObservationStore observations,
            org.springframework.beans.factory.ObjectProvider<PiResidentPool> pool) {
        var engine =
                new PiProcessEngine(
                                List.of(settings.getNode(), settings.getCli()),
                                Path.of(settings.getWorkingRoot()),
                                Map.of(),
                                json,
                                settings.getMaxRecordBytes())
                        .withModelProxy(
                                piModelProxy,
                                models,
                                environment.getProperty(
                                                "agent.local-execution.enabled",
                                                Boolean.class,
                                                false)
                                        && environment.getProperty(
                                                "agent.local-execution.recovery.model-gateway",
                                                Boolean.class,
                                                false))
                        .withStartupTimeout(Duration.ofMillis(settings.getStartupTimeoutMs()));
        if (settings.isResourceToolsEnabled()) engine = engine.withToolPolicy(toolPolicy);
        if (environment.getProperty(
                "agent.execution.pi.container-execution-enabled", Boolean.class, false)) {
            var lifecycle = containers.getIfAvailable();
            if (lifecycle == null)
                throw new IllegalArgumentException("Pi managed container lifecycle unavailable");
            if (environment.getProperty("agent.execution.pi.pool.enabled",Boolean.class,false)) {
                engine=engine.withProcessTransport(new PiPoolRuntime(java.util.Objects.requireNonNull(pool.getIfAvailable(),"Pi pool lifecycle unavailable"),store,journal,json,EngineContainerIdentity.configured(environment),observations,Path.of(settings.getWorkingRoot())));
            } else engine =
                    engine.withProcessTransport(
                            new PiContainerRuntime(
                                            lifecycle,
                                            store,
                                            journal,
                                            json,
                                            EngineContainerIdentity.configured(environment))
                                    .withObservations(observations));
        }
        return engine;
    }
}
