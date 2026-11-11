package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.domain.tools.SandboxPolicy;
import org.streamagent.domain.tools.SandboxPolicyCatalog;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import java.util.Map;
import java.util.concurrent.CancellationException;

@Component
@EnabledRole("worker")
public class SandboxTools {
    public SandboxTools(
            SandboxSettings settings,
            ToolRegistry registry,
            ObjectMapper json,
            ExecutionTelemetry telemetry) {
        this(settings, registry, json, telemetry, null);
    }

    public SandboxTools(
            SandboxSettings settings,
            ToolRegistry registry,
            ObjectMapper json,
            ExecutionTelemetry telemetry,
            SandboxPolicyCatalog catalog) {
        this(settings, registry, json, telemetry, catalog, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SandboxTools(
            SandboxSettings settings,
            ToolRegistry registry,
            ObjectMapper json,
            ExecutionTelemetry telemetry,
            SandboxPolicyCatalog catalog,
            SandboxExecutions executions,
            SandboxBackend backend) {
        if (!settings.enabled()) return;
        SandboxPolicy policy =
                catalog == null ? null : catalog.policies().stream().findFirst().orElse(null);
        var sandbox =
                executions == null
                        ? new DockerSandbox(
                                settings,
                                outcome -> telemetry.event("agent.sandbox.cleanup", outcome))
                        : new DockerSandbox(
                                settings,
                                outcome -> telemetry.event("agent.sandbox.cleanup", outcome),
                                executions,
                                backend::requireBackendId,
                                backend::requireCleanupBackendId);
        ToolRegistry.Invoker invoke =
                (context, args) -> {
                    var attributes =
                            new java.util.HashMap<>(
                                    Map.of(
                                            "run.id",
                                            context.run().id(),
                                            "session.id",
                                            context.run().sessionId()));
                    if (policy != null) {
                        attributes.put("sandbox.policy.id", policy.id());
                        attributes.put("sandbox.policy.version", policy.version());
                    }
                    try (var span =
                            telemetry.detached(
                                    "agent.sandbox.run", context.traceParent(), attributes)) {
                        try {
                            var guarded =
                                    policy == null
                                            ? context
                                            : new ToolRegistry.Invocation(
                                                    context.run(),
                                                    context.callId(),
                                                    context.deadlineNanos(),
                                                    context.traceParent(),
                                                    context.tenantId(),
                                                    context.userId(),
                                                    () -> {
                                                        catalog.require(policy);
                                                        context.checkActive();
                                                    });
                            return sandbox.execute(args.path("code").asText(), guarded, policy);
                        } catch (CancellationException ex) {
                            span.cancelled();
                            throw ex;
                        } catch (Exception ex) {
                            span.error(
                                    ex instanceof ToolFailure failure
                                            ? failure.code()
                                            : "sandbox_failed");
                            throw ex;
                        }
                    }
                };
        if (policy == null)
            registry.register(
                    "sandbox_execute",
                    "Execute bounded Python code in an isolated, read-only container without"
                            + " network or host access. No packages can be installed.",
                    SandboxPolicy.inputSchema(),
                    true,
                    invoke);
        else registry.registerSandbox(policy, invoke);
    }
}
