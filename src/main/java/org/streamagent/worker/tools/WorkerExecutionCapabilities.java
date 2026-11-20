package org.streamagent.worker.tools;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.ExecutionCapabilities;
import org.streamagent.domain.model.ModelSettings;

/** Local compatibility is advisory availability, never application permission revocation. */
@Component
@EnabledRole("worker")
public class WorkerExecutionCapabilities implements ExecutionCapabilities {
    private final ToolRegistry tools;
    private final SandboxBackend sandbox;
    private final org.streamagent.domain.execution.ExecutionProcessors processors;
    private final AgentRuntime runtime;
    private final ModelSettings models;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.execution.ExecutionEngines engines;

    public WorkerExecutionCapabilities(ToolRegistry tools, SandboxBackend sandbox) {
        this(tools, sandbox, null);
    }

    /** Embedders must supply their actual runtime to admit published tasks. */
    public WorkerExecutionCapabilities(
            ToolRegistry tools,
            SandboxBackend sandbox,
            org.streamagent.domain.execution.ExecutionProcessors processors) {
        this(tools, sandbox, processors, null);
    }

    public WorkerExecutionCapabilities(
            ToolRegistry tools,
            SandboxBackend sandbox,
            org.streamagent.domain.execution.ExecutionProcessors processors,
            AgentRuntime runtime) {
        this(tools, sandbox, processors, runtime, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WorkerExecutionCapabilities(
            ToolRegistry tools,
            SandboxBackend sandbox,
            org.streamagent.domain.execution.ExecutionProcessors processors,
            AgentRuntime runtime,
            ModelSettings models) {
        this.tools = tools;
        this.sandbox = sandbox;
        this.processors = processors;
        this.runtime = runtime;
        this.models = models;
    }

    @Override
    public boolean supports(ApiAccess.Definition frozen) {
        if (frozen == null || !tools.supports(frozen)) return false;
        if (frozen.modelBinding() != null) {
            if (models == null) return false;
            try {
                models.forBinding(frozen.modelBinding());
            } catch (IllegalArgumentException | IllegalStateException unavailable) {
                return false;
            }
        }
        var plan = frozen.agent() == null ? null : frozen.agent().processors();
        if (plan != null && (processors == null || !processors.supports(plan))) return false;
        if (frozen.engine() != null && frozen.engine().external()) {
            var toolNames =
                    frozen.agentTaskPolicy() == null
                            ? java.util.Set.<String>of()
                            : java.util.Set.copyOf(frozen.agentTaskPolicy().toolNames());
            if (toolNames.stream().anyMatch(name -> !tools.isReadOnly(name))) return false;
            return engines != null && engines.supports(frozen.engine(), plan, toolNames);
        }
        if (!AgentRuntime.supportsProcessorPlan(runtime, plan)
                || !AgentRuntime.supportsNativeProtocol(
                        runtime,
                        frozen.agentTaskPolicy() != null
                                && !frozen.agentTaskPolicy().tools().isEmpty())) return false;
        return frozen.agentTaskPolicy() == null
                || frozen.agentTaskPolicy().tools().stream()
                        .noneMatch(tool -> tool.sandboxPolicy() != null)
                || sandbox.ready();
    }
}
