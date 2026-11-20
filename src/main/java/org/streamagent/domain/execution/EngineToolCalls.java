package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Run-scoped handoff: transport threads propose calls; only the owning Worker executes them. */
public final class EngineToolCalls implements AutoCloseable {
    public static final Set<String> RESOURCE_READS =
            Set.of("resource_list", "resource_read", "resource_search", "resource_diff");

    public static String canonicalName(String name) {
        String prefix = "mcp__streamagent__";
        return name.startsWith(prefix) ? name.substring(prefix.length()) : name;
    }

    public record Definition(String description, JsonNode parameters) {
        public Definition {
            parameters = parameters.deepCopy();
        }

        @Override
        public JsonNode parameters() {
            return parameters.deepCopy();
        }
    }

    private final Map<String, Definition> definitions;
    private final Map<String, EngineEvent.ToolRequested> calls = new LinkedHashMap<>();
    private final Sinks.Many<EngineEvent> events =
            Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(32));
    private final Function<EngineEvent.ToolRequested, String> executor;
    private final ExecutionContext context;
    private boolean closed;
    private final List<org.streamagent.domain.model.Models.Message> resultMessages =
            new ArrayList<>();
    private int resultCharacters;
    private boolean completeResultContext = true;

    public EngineToolCalls(
            Map<String, Definition> definitions,
            ExecutionContext context,
            Function<EngineEvent.ToolRequested, String> executor) {
        this(definitions, context, executor, EngineToolPolicy.resourceOnly());
    }

    public EngineToolCalls(
            Map<String, Definition> definitions,
            ExecutionContext context,
            Function<EngineEvent.ToolRequested, String> executor,
            EngineToolPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (!policy.allowsAllNames(definitions.keySet()))
            throw new IllegalArgumentException("unsupported external engine tools");
        this.definitions = Map.copyOf(definitions);
        this.context = context;
        this.executor = executor;
    }

    public Map<String, Definition> definitions() {
        return definitions;
    }

    public Flux<EngineEvent> events() {
        return events.asFlux();
    }

    public synchronized CompletableFuture<String> request(
            String id, String name, String arguments) {
        context.checkActive();
        if (closed
                || !definitions.containsKey(name)
                || id == null
                || id.isBlank()
                || id.length() > 256
                || arguments == null
                || arguments.length() > 65536)
            throw new IllegalArgumentException("tool call unavailable");
        var old = calls.get(id);
        if (old != null) {
            if (!old.name().equals(name) || !old.arguments().equals(arguments))
                throw new IllegalArgumentException("tool call identity conflict");
            return old.reply();
        }
        if (calls.size() >= 256) throw new IllegalStateException("engine tool call limit");
        var request =
                new EngineEvent.ToolRequested(
                        id, name, arguments, calls.size() + 1, new CompletableFuture<>());
        calls.put(id, request);
        if (events.tryEmitNext(request).isFailure()) {
            calls.remove(id);
            request.reply()
                    .completeExceptionally(new IllegalStateException("engine tool queue full"));
        }
        return request.reply();
    }

    public void execute(EngineEvent.ToolRequested request) {
        synchronized (this) {
            if (closed || calls.get(request.id()) != request)
                throw new CancellationException("tool bridge fenced");
        }
        context.checkActive();
        if (request.reply().isDone()) return;
        try {
            String result = executor.apply(request);
            context.checkActive();
            synchronized (this) {
                // Retain only actual Worker-executed read receipts, never transport proposals.
                // Overflow disables prose finalization instead of silently omitting evidence.
                long size =
                        (long) resultCharacters
                                + request.arguments().length()
                                + (result == null ? 0 : result.length());
                if (result == null || size > 65536) {
                    completeResultContext = false;
                    resultMessages.clear();
                } else if (completeResultContext) {
                    resultCharacters = (int) size;
                    var call =
                            new org.streamagent.domain.model.Models.ToolCall(
                                    request.id(),
                                    "function",
                                    new org.streamagent.domain.model.Models.FunctionCall(
                                            request.name(), request.arguments()));
                    resultMessages.add(
                            new org.streamagent.domain.model.Models.Message(
                                    "assistant", "", List.of(call), null));
                    resultMessages.add(
                            new org.streamagent.domain.model.Models.Message(
                                    "tool", result, null, request.id()));
                }
            }
            request.reply().complete(result);
        } catch (RuntimeException failure) {
            request.reply().completeExceptionally(failure);
            throw failure;
        }
    }

    /** Existing context plus complete verified receipts, for result-only formatting. */
    public synchronized List<org.streamagent.domain.model.Models.Message> resultContext(
            List<org.streamagent.domain.model.Models.Message> initial) {
        context.checkActive();
        if (!completeResultContext
                || calls.values().stream()
                        .anyMatch(
                                call ->
                                        !call.reply().isDone()
                                                || call.reply().isCompletedExceptionally()))
            return List.of();
        var result = new ArrayList<>(initial);
        result.addAll(resultMessages);
        return List.copyOf(result);
    }

    /** Authoritative count of Worker-admitted tool calls for this run. */
    public synchronized int callCount() {
        return calls.size();
    }

    /** True if any admitted tool call is still pending or failed exceptionally. */
    public synchronized boolean hasDanglingCalls() {
        return calls.values().stream()
                .anyMatch(
                        call -> !call.reply().isDone() || call.reply().isCompletedExceptionally());
    }

    /** Immutable set of canonical tool names admitted by the Worker for this run. */
    public synchronized Set<String> calledToolNames() {
        var names = new LinkedHashSet<String>();
        for (var call : calls.values()) names.add(canonicalName(call.name()));
        return Set.copyOf(names);
    }

    @Override
    public synchronized void close() {
        closed = true;
        calls.values().forEach(c -> c.reply().cancel(false));
        events.tryEmitComplete();
    }
}
