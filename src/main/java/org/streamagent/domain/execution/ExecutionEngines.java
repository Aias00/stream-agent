package org.streamagent.domain.execution;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/** Opt-in, version-pinned deployment catalog. Registration is not application authorization. */
@Component
public final class ExecutionEngines {
    private final Map<String, ExecutionEngine> engines;
    private final boolean enabled;

    @org.springframework.beans.factory.annotation.Autowired
    public ExecutionEngines(
            ObjectProvider<ExecutionEngine> implementations,
            @Value("${agent.execution.engines.enabled:false}") boolean enabled,
            @Value("${agent.execution.engines.allowed:}") String allowed) {
        this(implementations.orderedStream().toList(), enabled, allowed);
    }

    public ExecutionEngines(
            Collection<ExecutionEngine> implementations, boolean enabled, String allowed) {
        this.enabled = enabled;
        var allow = new HashSet<String>();
        if (!allowed.isBlank())
            for (String key : allowed.split(",", -1)) {
                key = key.trim();
                if (!key.matches("[a-z][a-z0-9_.-]{0,63}@[A-Za-z0-9_.-]{1,32}") || !allow.add(key))
                    throw new IllegalArgumentException("invalid execution engine allowlist");
            }
        var values = new HashMap<String, ExecutionEngine>();
        for (var engine : implementations) {
            var d = Objects.requireNonNull(engine.descriptor());
            var ref = new ExecutionEngineSelection(d.id(), d.version(), null);
            if (!ref.external() || values.putIfAbsent(ref.key(), engine) != null)
                throw new IllegalArgumentException("duplicate or reserved execution engine");
        }
        values.keySet().retainAll(allow);
        engines = Map.copyOf(values);
    }

    public ExecutionEngine require(
            ExecutionEngineSelection selection, ProcessorPlan plan, boolean requiresTools) {
        if (!enabled || selection == null || !selection.external())
            throw new ExecutionCapabilities.Unavailable();
        var engine = engines.get(selection.key());
        if (engine == null) throw new ExecutionCapabilities.Unavailable();
        var capabilities = engine.descriptor().capabilities();
        if (!capabilities.streaming()
                || !capabilities.cancellation()
                || !capabilities.structuredResult()) throw new ExecutionCapabilities.Unavailable();
        // Descriptor capability is necessary; the Set overload also validates exact tool names.
        if (requiresTools && !capabilities.toolCalling())
            throw new ExecutionCapabilities.Unavailable();
        if (plan != null
                && plan.bindings().stream()
                        .anyMatch(
                                b ->
                                        b.kind() != ProcessorPlan.Kind.CONTEXT
                                                && b.kind() != ProcessorPlan.Kind.RESULT))
            throw new ExecutionCapabilities.Unavailable();
        engine.validate(selection.config());
        return engine;
    }

    public ExecutionEngine require(
            ExecutionEngineSelection selection, ProcessorPlan plan, java.util.Set<String> tools) {
        var engine = require(selection, plan, !tools.isEmpty());
        engine.validateTools(tools);
        return engine;
    }

    public boolean supports(
            ExecutionEngineSelection selection, ProcessorPlan plan, java.util.Set<String> tools) {
        try {
            require(selection, plan, tools);
            return true;
        } catch (IllegalArgumentException | ExecutionCapabilities.Unavailable failure) {
            return false;
        }
    }

    public boolean supports(
            ExecutionEngineSelection selection, ProcessorPlan plan, boolean requiresTools) {
        try {
            require(selection, plan, requiresTools);
            return true;
        } catch (IllegalArgumentException | ExecutionCapabilities.Unavailable unavailable) {
            return false;
        }
    }
}
