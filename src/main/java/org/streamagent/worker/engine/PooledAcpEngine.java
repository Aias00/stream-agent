package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.execution.ExecutionEngine;
import org.streamagent.domain.model.ModelSettings;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit Plan B adapter. The enabled, fenced host pool owns physical leases; the established ACP
 * engine owns each run's proxy grant, tools, protocol and four-layer settlement. No local
 * process/socket fallback or model-only replay is available through this adapter.
 *
 * <p>The generic pool interface does not certify engines. Its supported surface is currently
 * experimental Pi 1.5.2 only, pending independent native Linux qualification.
 */
public final class PooledAcpEngine implements ExecutionEngine {
    private final AcpContainerEngine delegate;

    public PooledAcpEngine(
            AcpEngineProfile profile,
            EngineHostPool pool,
            Path workingRoot,
            ObjectMapper json,
            RunModelProxy modelProxy,
            ModelSettings models,
            boolean localGateway,
            EngineToolPolicy toolPolicy,
            boolean toolsEnabled,
            Duration startupTimeout) {
        Objects.requireNonNull(pool, "pool").requireSupported(profile);
        delegate =
                AcpContainerEngine.withModelSettings(
                        profile,
                        pool,
                        workingRoot,
                        json,
                        modelProxy,
                        models,
                        localGateway,
                        toolPolicy,
                        toolsEnabled,
                        startupTimeout);
    }

    @Override
    public AgentRuntime.Descriptor descriptor() {
        return delegate.descriptor();
    }

    @Override
    public void validate(JsonNode config) {
        delegate.validate(config);
    }

    @Override
    public void validateTools(Set<String> names) {
        delegate.validateTools(names);
    }

    @Override
    public EngineRun start(StartSpec spec, ExecutionContext context) {
        return delegate.start(spec, context);
    }
}
