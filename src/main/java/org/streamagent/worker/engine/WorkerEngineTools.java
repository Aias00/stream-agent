package org.streamagent.worker.engine;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bridges external runtimes to the existing authorization, timeout and ledger path. */
@Component
@EnabledRole("worker")
public final class WorkerEngineTools {
    private final ToolRegistry registry;
    private final ToolEngine tools;
    private final DurableStore store;

    public WorkerEngineTools(ToolRegistry registry, ToolEngine tools) {
        this(registry, tools, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WorkerEngineTools(ToolRegistry registry, ToolEngine tools, DurableStore store) {
        this.registry = registry;
        this.tools = tools;
        this.store = store;
    }

    public EngineToolCalls open(DurableStore.Run run, Set<String> names, ExecutionContext context) {
        if (!run.id().equals(context.runId())
                || !run.sessionId().equals(context.sessionId())
                || run.epoch() != context.epoch())
            throw new java.util.concurrent.CancellationException("engine tool identity mismatch");
        if (!EngineToolCalls.RESOURCE_READS.containsAll(names))
            throw new ExecutionCapabilities.Unavailable();
        var registered = registry.snapshot(run.sessionId());
        var selected = new LinkedHashMap<String, ToolRegistry.Definition>();
        var descriptions = new LinkedHashMap<String, EngineToolCalls.Definition>();
        for (String name : names) {
            var definition = registered.get(name);
            if (definition == null || definition.writes())
                throw new ExecutionCapabilities.Unavailable();
            selected.put(name, definition);
            descriptions.put(
                    name,
                    new EngineToolCalls.Definition(
                            definition.description(), definition.parameters()));
        }
        var available = Map.copyOf(selected);
        Thread owner = Thread.currentThread();
        return new EngineToolCalls(
                descriptions,
                context,
                request -> {
                    if (Thread.currentThread() != owner)
                        throw new IllegalStateException(
                                "engine tools require owning Worker thread");
                    context.checkActive();
                    String id =
                            UUID.nameUUIDFromBytes(request.id().getBytes(StandardCharsets.UTF_8))
                                    .toString();
                    if (store != null) store.step(run, "TOOLS", "RUNNING");
                    String result =
                            tools.execute(
                                    run,
                                    new Models.ToolCall(
                                            id,
                                            "function",
                                            new Models.FunctionCall(
                                                    request.name(), request.arguments())),
                                    request.ordinal(),
                                    available,
                                    context.deadlineNanos(),
                                    context.traceParent());
                    if (store != null) store.step(run, "TOOLS", "COMPLETED");
                    context.checkActive();
                    return result;
                });
    }
}
